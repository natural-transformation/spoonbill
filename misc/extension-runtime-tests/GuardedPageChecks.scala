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
import spoonbill.state.{StateManager, StateStorage}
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
  private final class Server[F[_]: Effect](opening: () => F[Unit], storage: Option[StateStorage[F, String]] = None)(
    implicit ec: ExecutionContext
  ) {
    private val F     = Effect[F]
    private val clock = new AtomicLong()
    val opened        = new AtomicInteger()
    private val control = new SessionAccessControl[F, String] {
      def authorizeHttp(request: Request.Head, state: String): F[Unit] = F.unit
      def open(qsid: Qsid, request: Request.Head, connection: ConnectionId): F[SessionGuard[F, String]] =
        F.map(F.flatMap(F.delay(opened.incrementAndGet()))(_ => opening())) { _ =>
          new SessionGuard[F, String] {
            val applicationStateInitialization: ApplicationStateInitialization[F] =
              ApplicationStateInitialization.Retained[F]()
            def authorize(state: String): F[Unit]   = F.unit
            def connected(state: String): F[String] = F.pure(state)
            def close(): F[Unit]                    = F.unit
          }
        }
    }
    private val config = SpoonbillServiceConfig[F, String, String](
      stateLoader = StateLoader.default("initial"),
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
   * The page takes the id and the state in one step that no cancel splits: the
   * new state is there with its record, and it expires as any other. A render
   * stopped half way would leave a state without a record, which no expiry
   * finds, or no state at all.
   */
  def cancelledReplacement[F[_]: Effect](start: F[Unit] => () => Unit)(implicit ec: ExecutionContext): Unit = {
    val F       = Effect[F]
    val gate    = AsyncTable.unsafeCreateEmpty[F, Unit, Unit]
    val entered = new CountDownLatch(1)
    @volatile var holding = false
    val storage = new StateStorage[F, String] {
      private val underlying                                            = StateStorage.ephemeral[F, String]()
      override private[spoonbill] def localToProcess: Boolean           = true
      override private[spoonbill] def drop(device: DeviceId, session: SessionId): Unit = underlying.drop(device, session)
      def exists(device: DeviceId, session: SessionId): F[Boolean]      = underlying.exists(device, session)
      def get(device: DeviceId, session: SessionId): F[StateManager[F]] = underlying.get(device, session)
      def remove(device: DeviceId, session: SessionId): Unit            = underlying.remove(device, session)
      def create(device: DeviceId, session: SessionId, state: String): F[StateManager[F]] =
        if (!holding) underlying.create(device, session, state)
        else F.flatMap(F.delay(entered.countDown()))(_ => F.flatMap(gate.get(()))(_ => underlying.create(device, session, state)))
    }
    val server = new Server[F](() => F.unit, Some(storage))
    def stored(page: Qsid): Boolean = run(storage.exists(page.deviceId, page.sessionId))
    try {
      val page = server.render()
      holding = true
      val cancel = start(F.map(server.rendering(page))(_ => ()))
      assert(entered.await(10, TimeUnit.SECONDS), "The render never wrote")
      val cancelling = Future(cancel())
      run(gate.putEither((), Right(()), silent = true))
      Await.result(cancelling, 10.seconds)
      holding = false
      assert(stored(page) && server.sessions.freshPageRecords == 1,
        s"After the cancelled render: stored=${stored(page)}, records=${server.sessions.freshPageRecords}")
      server.advance(61.seconds)
      server.render()
      assert(!stored(page), "The state of the page stayed after its lifetime")
    } finally {
      Try(run(gate.putEither((), Right(()), silent = true)))
      ()
    }
  }

  /**
   * A page whose state has expired is told to reload, also under an effect
   * whose error type wraps every error: the answer is a value, not an error
   * that the attach would know by its class.
   */
  def expiredPage[F[_]: Effect](implicit ec: ExecutionContext): Unit = {
    val server = new Server[F](() => Effect[F].unit)
    val page   = server.render()
    server.advance(61.seconds)
    server.render()
    run(server.attach(page)) match {
      case SessionStart.Reload() => ()
      case other                 => throw new AssertionError(s"An attach after the expiry got $other")
    }
    assert(server.opened.get() == 0, "The guard of an expired page was opened")
  }
}
