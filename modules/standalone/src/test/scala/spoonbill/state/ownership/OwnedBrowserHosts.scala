package spoonbill.state.ownership

import avocet.Id
import java.util.concurrent.atomic.{AtomicLong, AtomicReference}
import scala.concurrent.{ExecutionContext, Future, Promise}
import scala.concurrent.duration.FiniteDuration
import spoonbill.{Extension, Qsid}
import spoonbill.core.security.SessionId
import spoonbill.effect.{Effect, Scheduler}
import spoonbill.server.*
import spoonbill.server.internal.Cookies
import spoonbill.server.internal.services.{RenderReference, SessionsService}
import spoonbill.state.javaSerialization.*
import StorageProtocol.*

/** A loopback proxy renders on one host and connects the browser to the
  * other. Hold the first attach until the test has inspected the document.
  * Store time and the idle callback advance only under fixture control.
  */
private[spoonbill] final class OwnedBrowserHosts(config: SpoonbillServiceConfig[Future, Int, Any])(
  using Effect[Future], ExecutionContext
) extends SpoonbillService[Future] with AutoCloseable {
  private val now = new AtomicLong()
  private val lifetime = Millis(config.sessionIdleTimeout.toMillis)
  private val store = new InMemoryStateRepository(
    Limits(Millis(60000), Millis(30000), Millis(5000), Millis(5000), 2, 16, 16, 256, 32, 65536), () => now.get()
  )
  private val timer = new InMemoryLease.Timer {
    def every(period: Millis)(run: () => Unit): () => Unit = () => ()
  }
  private def open() = InMemoryPageStore.open[Future](
    store, InMemoryLease.Settings(Millis(5000), 8), timer, reporter = config.reporter
  ).toOption.get

  private val armed = new AtomicReference(Option.empty[() => Future[Unit]])
  private val idle = new SessionsService.IdleTiming[Future] {
    def unsafeScheduleOnce(delay: FiniteDuration)(job: => Future[Unit]): Scheduler.JobHandler[Future, Unit] =
      throw new AssertionError("Unexpected synchronous timer")
    def scheduleOnce(delay: FiniteDuration)(job: => Future[Unit]): Future[Scheduler.JobHandler[Future, Unit]] = {
      require(delay == config.sessionIdleTimeout)
      val current = Some(() => job)
      armed.set(current)
      Future.successful(new Scheduler.JobHandler[Future, Unit] {
        def unsafeCancel(): Unit = { armed.compareAndSet(current, None); () }
        def cancel(): Future[Unit] = { unsafeCancel(); Future.unit }
        def result: Future[Unit] = Future.never
      })
    }
  }

  private val source = open()
  private val target = open()
  private val retired = Promise[Unit]()
  private val teardown = Extension.pure[Future, Int, Any]("retirement") { _ =>
    Extension.Handlers[Future, Int, Any](onDestroy = _ => { retired.trySuccess(()); Future.unit })
  }
  private val renderer = buildSpoonbillService(config, Some(source))
  private val receiver = buildSpoonbillService(config.copy(extensions = List(teardown)), Some(target), Some(idle))
  private val bridge = new AtomicReference(receiver)
  private val gate = Promise[Unit]()

  def http(request: HttpRequest[Future]): Future[HttpResponse[Future]] =
    if (request.pq.startsWith("bridge")) gate.future.flatMap(_ => bridge.get().http(request))
    else renderer.http(request)

  def ws(request: WebSocketRequest[Future]): Future[WebSocketResponse[Future]] =
    gate.future.flatMap(_ => bridge.get().ws(request))

  def control(action: String, request: HttpRequest[Future]): Future[HttpResponse[Future]] = {
    val id = Qsid(Cookies.deviceId(request).get, request.param("sid").flatMap(SessionId.fromString).get)
    val page = RenderReference.read(id, request.pq) match {
      case RenderReference.Bound(ref) => ref
      case _ => throw new IllegalArgumentException("Expected a render reference")
    }
    def check(reason: Rejection): Future[Unit] =
      source.claim(page, Retention.Discard)(_ => Future.unit).map { result =>
        require(result == Left(reason), s"$action expected Left($reason), got $result")
      }
    def admit(reply: String): Future[HttpResponse[Future]] = {
      gate.success(())
      HttpResponse.ok[Future](reply)
    }
    action match {
      case "attach" => admit("attached")
      case "expire" | "replace" =>
        now.set(lifetime.value)
        store.client[Future].expiredCandidates(1).flatMap { candidates =>
          require(candidates == List(ExpiryCandidate.Fresh(page, lifetime.value)))
          if (action == "expire") admit("expired") // Leave the expired row in place.
          else store.sweep[Future](1).flatMap { count =>
            require(count == 1)
            source.render(page.key, 99, lifetime)(Future.successful).flatMap { result =>
              admit(RenderReference.encode(id, result.toOption.get))
            }
          }
        }
      case "check-replacement" =>
        source.claim(page, Retention.Discard)(_.manager.read[Int](Id.TopLevel)).flatMap { result =>
          require(result == Right(Some(99)))
          HttpResponse.ok[Future]("intact")
        }
      case "peer" =>
        check(Rejection.AlreadyOwned).flatMap { _ =>
          bridge.set(renderer)
          HttpResponse.ok[Future]("switched")
        }
      case "check-owner" =>
        check(Rejection.AlreadyOwned).flatMap(_ => HttpResponse.ok[Future]("owned"))
      case "idle" =>
        check(Rejection.AlreadyOwned).flatMap { _ =>
          armed.getAndSet(None) match {
            case None => HttpResponse.ok[Future]("arming")
            case Some(fire) =>
              fire().flatMap(_ => retired.future).flatMap(_ => check(Rejection.Missing))
                .flatMap(_ => HttpResponse.ok[Future]("released"))
          }
        }
      case _ => HttpResponse.badRequest[Future]("Unknown ownership control")
    }
  }

  def close(): Unit = {
    gate.tryFailure(new IllegalStateException("Fixture closed before first attach"))
    try target.close() finally source.close()
  }
}
