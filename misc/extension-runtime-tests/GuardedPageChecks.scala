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
import spoonbill.server.*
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

  /** One server, whose guard waits for `opening` before it opens a page. The lifetime of a page is 60 s. */
  private final class Server[F[_]: Effect](opening: () => F[Unit])(implicit ec: ExecutionContext) {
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
    val sessions        = new SessionsService(config, new PageService(config), nanoTime = () => clock.get())
    private val request = Request(Request.Method.Get, PathAndQuery.Root, Nil, None, ())

    def render(): Qsid = {
      val page = Qsid.of("guarded-page-checks", UUID.randomUUID().toString)
      run(sessions.initAppState(page, request))
      page
    }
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
