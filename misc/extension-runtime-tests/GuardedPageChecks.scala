package spoonbill.server.internal.services

import avocet.dsl.*
import avocet.dsl.html.*
import java.util.UUID
import java.util.concurrent.{CountDownLatch, TimeUnit}
import java.util.concurrent.atomic.{AtomicInteger, AtomicLong}
import scala.concurrent.{Await, ExecutionContext, Future}
import scala.concurrent.duration.*
import scala.util.Try
import spoonbill.Qsid
import spoonbill.core.security.Identifiers.ConnectionId
import spoonbill.effect.{AsyncTable, Effect, Queue, Reporter}
import spoonbill.core.security.{DeviceId, SessionId}
import spoonbill.server.*
import spoonbill.state.StateStorage
import spoonbill.state.javaSerialization.*
import spoonbill.web.{PathAndQuery, Request}

/**
 * Cases of a page of a custom guard that only the lazy-effect modules run. One
 * needs an effect that can be cancelled, which a `Future` cannot, and one an
 * effect with an error type of its own.
 */
object GuardedPageChecks {

  private def run[F[_]: Effect, A](effect: F[A]): A = Await.result(Effect[F].toFuture(effect), 10.seconds)

  private val quiet: Reporter = new Reporter {
    def error(message: String, error: Throwable): Unit                = ()
    def error(message: String): Unit                                  = ()
    def warning(message: String, error: Throwable): Unit              = ()
    def warning(message: String): Unit                                = ()
    def info(message: String): Unit                                   = ()
    def debug(message: String): Unit                                  = ()
    def debug(message: String, arg1: Any): Unit                       = ()
    def debug(message: String, arg1: Any, arg2: Any): Unit            = ()
    def debug(message: String, arg1: Any, arg2: Any, arg3: Any): Unit = ()
  }

  /**
   * One server, whose guard waits for `opening` before it opens a page. The
   * lifetime of a page is 60 s.
   *
   * @param storage
   *   the storage that the service makes for the guard, when a check holds it
   */
  private final class Server[F[_]: Effect](
    opening: () => F[Unit],
    storage: Option[StateStorage.DefaultStateStorage[F, String]] = None,
    reconstruct: Boolean = false
  )(implicit ec: ExecutionContext) {
    private val F     = Effect[F]
    private val clock = new AtomicLong()
    @volatile var initialState = "initial"
    val opened        = new AtomicInteger()
    val closed        = new AtomicInteger()
    private val control = new SessionAccessControl[F, String] {
      def authorizeHttp(request: Request.Head, state: String): F[Unit] = F.unit
      def open(qsid: Qsid, request: Request.Head, connection: ConnectionId): F[SessionGuard[F, String]] =
        F.map(F.flatMap(F.delay(opened.incrementAndGet()))(_ => opening())) { _ =>
          new SessionGuard[F, String] {
            val applicationStateInitialization: ApplicationStateInitialization[F] =
              if (reconstruct) ApplicationStateInitialization.Reconstructed[F](() => F.unit)
              else ApplicationStateInitialization.Retained[F]()
            def authorize(state: String): F[Unit]   = F.unit
            def connected(state: String): F[String] = F.pure(state)
            def close(): F[Unit]                    = F.delay { closed.incrementAndGet(); () }
          }
        }
    }
    private val config = SpoonbillServiceConfig[F, String, String](
      stateLoader = StateLoader.forDeviceId(_ => F.delay(initialState)),
      document = state => Html(body(div(state))),
      reporter = quiet,
      sessionMode = SessionMode.CustomGuard(control)
    )
    val sessions        = new SessionsService(config, new PageService(config), nanoTime = () => clock.get(), ownStorage = storage)
    private val request = Request(Request.Method.Get, PathAndQuery.Root, Nil, None, ())

    def render(page: Qsid = Qsid.of("guarded-page-checks", UUID.randomUUID().toString)): Qsid = {
      run(rendering(page))
      page
    }
    def rendering(page: Qsid): F[String] = sessions.initAppState(page, request)
    def attach(page: Qsid): F[SessionStart[F]] =
      sessions.createAppIfNeeded(page, request, Queue[F, String]().stream)
    def advance(by: FiniteDuration): Unit = { clock.addAndGet(by.toNanos); () }
  }

  /**
   * A guarded attach is cancelled while its guard opens. Its page waits again
   * for an attach: it can connect, and if it does not, its state expires. An
   * attach that did not give the record back would leave the state for good.
   *
   * @param start
   *   starts an effect and returns the function that cancels it
   */
  def cancelledOpening[F[_]: Effect](start: F[Unit] => () => Unit)(implicit ec: ExecutionContext): Unit = {
    val F       = Effect[F]
    val gate    = AsyncTable.unsafeCreateEmpty[F, Unit, Unit]
    val entered = new CountDownLatch(2)
    val server = new Server[F](() => F.flatMap(F.delay(entered.countDown()))(_ => gate.get(())))
    try {
      val (comes, stays) = (server.render(), server.render())
      val cancels        = List(comes, stays).map(page => start(F.map(server.attach(page))(_ => ())))
      assert(entered.await(10, TimeUnit.SECONDS), "The guards never opened")
      assert(server.sessions.freshPageRecords == 0, s"Records while the guards open: ${server.sessions.freshPageRecords}")
      // From another thread: a cancellation may wait for the cleanup.
      cancels.map(cancel => Future(cancel())).foreach(Await.result(_, 10.seconds))
      assert(server.sessions.freshPageRecords == 2, s"Records after the cancellation: ${server.sessions.freshPageRecords}")
      run(gate.putEither((), Right(()), silent = true))
      run(server.attach(comes)) match {
        case SessionStart.Attached(_, _) => ()
        case other                       => throw new AssertionError(s"An attach after the cancelled one got $other")
      }
      server.advance(61.seconds)
      server.render()
      assert(server.sessions.freshPageRecords == 1, s"Records after the expiry: ${server.sessions.freshPageRecords}")
      run(server.attach(stays)) match {
        case SessionStart.Reload() => ()
        case other                 => throw new AssertionError(s"An attach after the expiry got $other")
      }
    } finally {
      Try(run(gate.putEither((), Right(()), silent = true)))
      ()
    }
  }

  /**
   * A render under the id of a page is cancelled while it writes its state.
   * The page takes the id, the state and the record in one step that no cancel
   * splits: the new state is there with its record, and it expires as any
   * other. A render stopped half way would leave a state without a record,
   * which no expiry finds, or no state at all.
   *
   * @param start
   *   starts the render and returns a function that requests cancellation
   *   before it returns a future of whether the fiber actually got cancelled
   */
  def cancelledReplacement[F[_]: Effect](start: F[Unit] => () => Future[Boolean])(implicit ec: ExecutionContext): Unit = {
    val F       = Effect[F]
    val release = new CountDownLatch(1)
    val entered = new CountDownLatch(1)
    val storage = new StateStorage.DefaultStateStorage[F, String](5000, allowDevMode = false) {
      override private[spoonbill] def putAtOnce(device: DeviceId, session: SessionId, state: String): Unit = {
        if (state == "replacement") {
          entered.countDown()
          assert(release.await(10, TimeUnit.SECONDS), "The write was never released")
        }
        super.putAtOnce(device, session, state)
      }
    }
    val server = new Server[F](() => F.unit, Some(storage))
    val page   = server.render()
    def stored: Option[String] = run(F.flatMap(storage.get(page.deviceId, page.sessionId))(_.read[String](avocet.Id.TopLevel)))
    assert(stored.contains("initial"))
    server.advance(30.seconds)
    server.initialState = "replacement"
    try {
      val cancel = start(F.map(server.rendering(page))(_ => ()))
      assert(entered.await(10, TimeUnit.SECONDS), "The render never wrote")
      val cancelled = cancel()
      assert(!cancelled.isCompleted, "Cancellation finished while the write was held")
      release.countDown()
      assert(Await.result(cancelled, 10.seconds), "The replacement render was never cancelled")
    } finally release.countDown()
    assert(server.sessions.freshPageRecords == 1)
    server.initialState = "initial"
    server.advance(31.seconds) // The original record would have expired by now.
    server.render()
    assert(stored.contains("replacement"), "The replacement lost its state or kept the old expiry")
    server.advance(30.seconds)
    server.render()
    assert(!run(storage.exists(page.deviceId, page.sessionId)), "The replacement stayed after its lifetime")
  }

  /** Both missing baselines are discovered after the guard has opened. */
  def missingLocalView[F[_]: Effect](reconstruct: Boolean)(implicit ec: ExecutionContext): Unit = {
    val storage = new StateStorage.DefaultStateStorage[F, String](5000, allowDevMode = false)
    val page    = Qsid.of("guarded-page-checks", "missing-view")
    // A restarted service has state but no remembered location. For a retained
    // view, lose the state between the first lookup and restoration instead.
    run(storage.create(page.deviceId, page.sessionId, "initial"))
    val server = new Server[F](
      () => Effect[F].delay { if (!reconstruct) storage.drop(page.deviceId, page.sessionId) },
      Some(storage),
      reconstruct
    )
    val bridge = Request(Request.Method.Get, PathAndQuery.fromString("/bridge/web-socket/x"), Nil, None, ())
    val result = run(server.sessions.createAppIfNeeded(page, bridge, Queue[F, String]().stream))
    assert(result == SessionStart.Reload[F](), s"Expected a reload, got $result")
    assert(server.opened.get() == 1 && server.closed.get() == 1, "Expected the guard to open and close once")
  }

  /** A guard without resume must reload both remembered and forgotten pages. */
  def expiredPage[F[_]: Effect](implicit ec: ExecutionContext): Unit = {
    val server = new Server[F](() => Effect[F].unit)
    val page   = server.render()
    server.advance(61.seconds)
    server.render()
    // After eviction the server has neither a record nor a state for the id.
    for (id <- List(page, Qsid.of("guarded-page-checks", "forgotten"))) {
      run(server.attach(id)) match {
        case SessionStart.Reload() => ()
        case other                 => throw new AssertionError(s"An attach after the expiry got $other")
      }
    }
    assert(server.opened.get() == 0, "The guard of an expired page was opened")
  }
}
