package spoonbill.server.internal.services

import avocet.Id
import avocet.dsl.*
import avocet.dsl.html.*
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.concurrent.{Await, Future, Promise}
import scala.concurrent.duration.*
import spoonbill.{Extension, Qsid}
import spoonbill.core.security.{DeviceId, SessionId}
import spoonbill.effect.{Effect, Queue, Reporter, Scheduler}
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import scala.jdk.CollectionConverters.*
import spoonbill.core.security.Identifiers.ConnectionId
import spoonbill.server.{
  ApplicationStateInitialization,
  SessionAccessControl,
  SessionAccessDenied,
  SessionGuard,
  SessionMode,
  SpoonbillServiceConfig,
  StateLoader
}
import spoonbill.state.{StateDeserializer, StateManager, StateSerializer, StateStorage}
import spoonbill.state.javaSerialization.*
import spoonbill.testExecution.defaultExecutor
import spoonbill.web.{PathAndQuery, Request}

class SessionLifetimeSpec extends AnyFlatSpec with Matchers {
  private given Effect[Future] = Effect.futureEffect
  private def await[A](value: Future[A]): A = Await.result(value, 3.seconds)

  private final class DrainTiming extends SessionsService.RequiredTiming[Future] {
    val scheduled = Promise[Unit]()
    val cancelled = new AtomicBoolean()
    private var callback = () => Future.unit
    def fire(): Future[Unit] = callback()
    def scheduleOnce(delay: FiniteDuration)(job: => Future[Unit]): Future[Scheduler.JobHandler[Future, Unit]] = {
      delay shouldBe 10.seconds
      callback = () => job
      scheduled.trySuccess(())
      Future.successful(new Scheduler.JobHandler[Future, Unit] {
        def result: Future[Unit] = Future.unit
        def unsafeCancel(): Unit = cancelled.set(true)
        def cancel(): Future[Unit] = { unsafeCancel(); Future.unit }
      })
    }
  }
  private final class RecordingReporter extends Reporter {
    val warnings = new ConcurrentLinkedQueue[String]()
    def warning(message: String): Unit = { warnings.add(message); () }
    def warning(message: String, cause: Throwable): Unit = warning(message)
    def error(message: String): Unit = ()
    def error(message: String, cause: Throwable): Unit = ()
    def info(message: String): Unit = ()
    def debug(message: String): Unit = ()
    def debug(message: String, a: Any): Unit = ()
    def debug(message: String, a: Any, b: Any): Unit = ()
    def debug(message: String, a: Any, b: Any, c: Any): Unit = ()
  }

  for ((holdWrite, failWrite) <- List((true, false), (true, true), (false, false))) {
    "Guarded cleanup" should s"retain the local attachment while ${if (holdWrite) "an admitted write drains" else "guard close is pending"}, without joining repeated cleanup (failed write=$failWrite)" in {
      val entered = Promise[Unit]()
      val held = Promise[Unit]()
      val writeFailure = new IllegalStateException("Synthetic admitted write failure")
      var blockWrites = false
      var opens = 0
      var order = Vector.empty[String]
      val underlying = StateManager.cached[Future](Map(Id.TopLevel -> 0))
      val manager = new StateManager[Future] {
        def read[T: StateDeserializer](id: Id): Future[Option[T]] = underlying.read[T](id)
        def write[T: StateSerializer](id: Id, value: T): Future[Unit] = {
          val ready = if (blockWrites) { entered.trySuccess(()); held.future } else Future.unit
          ready.flatMap(_ => underlying.write(id, value))
        }
        def delete(id: Id): Future[Unit] = underlying.delete(id)
        def snapshot: Future[StateManager.Snapshot] = underlying.snapshot
      }
      val storage = new StateStorage[Future, Int] {
        def exists(device: DeviceId, session: SessionId): Future[Boolean] = Future.successful(true)
        def create(device: DeviceId, session: SessionId, value: Int): Future[StateManager[Future]] = Future.successful(manager)
        def get(device: DeviceId, session: SessionId): Future[StateManager[Future]] = Future.successful(manager)
        def remove(device: DeviceId, session: SessionId): Unit = { order :+= "storage" }
      }
      val control = new SessionAccessControl[Future, Int] {
        def authorizeHttp(request: Request.Head, state: Int): Future[Unit] = Future.unit
        def open(qsid: Qsid, request: Request.Head, connection: ConnectionId): Future[SessionGuard[Future, Int]] = {
          opens += 1
          Future.successful(new SessionGuard[Future, Int] {
            val applicationStateInitialization: ApplicationStateInitialization[Future] = ApplicationStateInitialization.Retained[Future]()
            def authorize(state: Int): Future[Unit] = Future.unit
            def connected(state: Int): Future[Int] = Future.successful(state)
            def close(): Future[Unit] = {
              order :+= "guard"
              if (holdWrite) Future.unit else { entered.trySuccess(()); held.future }
            }
          })
        }
      }
      val drainTiming = new DrainTiming
      val reporter = new RecordingReporter
      val config = SpoonbillServiceConfig[Future, Int, Unit](
        stateLoader = StateLoader.default(0),
        reporter = reporter,
        document = state => Html(body(div(state.toString))),
        sessionMode = SessionMode.CustomGuard(control, bootstrapStorage = Some(storage)),
        extensions = List(Extension.pure[Future, Int, Unit]("record")(_ =>
          Extension.Handlers[Future, Int, Unit](onDestroy = _ => { order :+= "extension"; Future.unit })))
      )
      val service = new SessionsService(config, new PageService(config), drainTiming = Some(drainTiming))
      val qsid = Qsid.of("lifetime", if (holdWrite) "write" else "guard")
      val request = Request(Request.Method.Get, PathAndQuery.Root, Nil, None, ())
      val incoming = Queue[Future, String]()
      val attached = await(service.createAppIfNeeded(qsid, request, incoming.stream)).asInstanceOf[SessionStart.Attached[Future]]
      val app = await(service.getApp(qsid)).get
      blockWrites = holdWrite
      val write = if (holdWrite) app.topLevelComponentInstance.browserAccess.transitionForce(_ + 1) else Future.unit
      if (holdWrite) await(entered.future)
      val retiring = attached.release()
      try {
        await(entered.future)
        retiring.isCompleted shouldBe false
        await(drainTiming.scheduled.future)
        await(drainTiming.fire())
        await(drainTiming.fire())
        reporter.warnings.asScala.toVector shouldBe (if (holdWrite)
          Vector("event=guarded_cleanup_stalled stage=DrainWrites threshold_ms=10000 attachment_fenced=true") else Vector.empty)
        // A fired diagnostic never advances teardown, frees the id or joins repeated cleanup.
        await(attached.release())
        retiring.isCompleted shouldBe false
        intercept[SessionAccessDenied](await(service.createAppIfNeeded(qsid, request, Queue[Future, String]().stream)))
        opens shouldBe 1
        order shouldBe (if (holdWrite) Vector.empty else Vector("guard"))
        if (failWrite) held.failure(writeFailure) else held.success(())
        await(retiring)
        drainTiming.cancelled.get() shouldBe true
        val warnings = reporter.warnings.size()
        await(drainTiming.fire()) // Even a timer callback already dispatched before cancellation is harmless.
        reporter.warnings.size() shouldBe warnings
        // The already-admitted write can finish even though later presentation is denied.
        await(write.recover {
          case _: SessionAccessDenied => ()
          case error if failWrite && (error eq writeFailure) => ()
        })
        order shouldBe Vector("guard", "extension", "storage")
        await(service.getApp(qsid)) shouldBe None
      } finally {
        held.trySuccess(())
        await(attached.release())
      }
    }
  }
}
