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
import spoonbill.state.ownership.{GuardedPage, InMemoryLease, InMemoryPageStore, InMemoryStateRepository, PageStoreClock}
import spoonbill.state.ownership.StorageProtocol.{Limits, Millis, PageRef, Rejection, Retention}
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

  private final class Pause {
    val entered = Promise[Unit]()
    private val permit = Promise[Unit]()
    def hold(): Future[Unit] = {
      entered.success(())
      permit.future
    }
    def resume(): Unit = { permit.trySuccess(()); () }
  }

  for (afterCommit <- List(false, true)) {
    val phase = if (afterCommit) "after" else "before"
    "Guarded page retirement" should s"release storage while a write waits $phase commit and keep the attachment until teardown" in {
      val reporter = new RecordingReporter
      val clock = new PageStoreClock(
        Limits(Millis(10000), Millis(30000), Millis(1000), Millis(5000), 2, 4, 4, 64, 8, 4096)
      )
      val localTimer = new clock.Timer
      val peerTimer  = new clock.Timer
      def open(timer: clock.Timer) = InMemoryPageStore.open[Future](
        clock.store, InMemoryLease.Settings(Millis(5000), 4), timer, reporter = reporter
      ).toOption.get
      val pages = open(localTimer)
      val peer  = open(peerTimer)
      val keep  = Retention.KeepFor(Millis(30000))
      val qsid  = Qsid.of("lifetime", phase)
      def render(id: Qsid) = await(pages.render(id.viewKey, 7, Millis(30000))(Future.successful)).toOption.get
      val writePause = new Pause
      val closePause = new Pause
      val destroyPause = new Pause
      val armed = new AtomicBoolean()
      val committed = Promise[Unit]()

      def delayed(manager: StateManager[Future]): StateManager[Future] = new StateManager[Future] {
        def read[T: StateDeserializer](id: Id): Future[Option[T]] = manager.read[T](id)
        def delete(id: Id): Future[Unit] = manager.delete(id)
        def snapshot: Future[StateManager.Snapshot] = manager.snapshot
        def write[T: StateSerializer](id: Id, value: T): Future[Unit] = {
          def commit = manager.write(id, value)
          if (id != Id.TopLevel || !armed.compareAndSet(true, false)) commit
          else {
            val result = if (afterCommit) commit else writePause.hold().flatMap(_ => commit)
            committed.completeWith(result)
            if (afterCommit) result.flatMap(_ => writePause.hold()) else result
          }
        }
      }

      val control = new SessionAccessControl[Future, Int] {
        def authorizeHttp(request: Request.Head, state: Int): Future[Unit] = Future.unit
        def open(qsid: Qsid, request: Request.Head, connection: ConnectionId): Future[SessionGuard[Future, Int]] =
          Future.successful(new SessionGuard[Future, Int] {
            val applicationStateInitialization = ApplicationStateInitialization.Retained[Future]()
            def authorize(state: Int): Future[Unit] = Future.unit
            def connected(state: Int): Future[Int] = Future.successful(state)
            def close(): Future[Unit] = closePause.hold()
          })
      }
      val config = SpoonbillServiceConfig[Future, Int, Unit](
        stateLoader = (_, _) => fail("A fresh page already has a baseline"),
        reporter = reporter,
        document = state => Html(body(div(state.toString))),
        sessionMode = SessionMode.CustomGuard(control),
        extensions = List(Extension.pure[Future, Int, Unit]("record")(_ =>
          Extension.Handlers[Future, Int, Unit](onDestroy = _ => destroyPause.hold())))
      )
      val drain = new DrainTiming
      val service = new SessionsService(config, new PageService(config), drainTiming = Some(drain))
      val request = Request(Request.Method.Get, PathAndQuery.Root, Nil, None, ())
      val incoming = Queue[Future, String]()
      val contender = ConnectionId.fromUuid(new java.util.UUID(0, 1))
      try {
        val ref = render(qsid)
        val original = await(pages.guarded(ref, keep)).get
        val page = new GuardedPage[Future] {
          def page: PageRef = original.page
          def recovering: Boolean = original.recovering
          def acquire(reconstruct: Boolean): Future[Either[Rejection, StateManager[Future]]] =
            original.acquire(reconstruct).map(_.map(delayed))
          def confirmReconstruction(): Future[Boolean] = original.confirmReconstruction()
          def live: Future[Boolean] = original.live
          def release(): Future[Unit] = original.release()
        }
        val other = await(pages.guarded(render(Qsid.of("lifetime", "other")), keep)).get
        val sibling = await(other.acquire()).toOption.get
        val attached = await(new GuardedSessionLifecycle(service, qsid, request, incoming.stream, control,
          Right(page), None, None).start()).asInstanceOf[SessionStart.Attached[Future]]
        val app = await(service.getApp(qsid)).get
        armed.set(true)
        val pending = app.topLevelComponentInstance.browserAccess.transitionForce(_ + 1)
        await(writePause.entered.future)
        await(page.live) shouldBe true
        val retiring = attached.release()
        await(drain.scheduled.future)
        await(page.live) shouldBe false
        // Inspect the retained state on the peer before the diagnostic fires.
        // Storage recovery alone grants neither guard authority nor a local attachment.
        val recovery = await(peer.guarded(ref, keep)).get
        recovery.recovering shouldBe true
        val recovered = await(recovery.acquire()).toOption.get
        await(recovered.read[Int](Id.TopLevel)) shouldBe Some(if (afterCommit) 8 else 7)
        await(recovered.write(Id.TopLevel, 99))
        await(drain.fire())
        await(drain.fire())
        reporter.warnings.asScala.toVector shouldBe
          Vector("event=guarded_cleanup_stalled stage=DrainWrites threshold_ms=10000 attachment_fenced=true")
        await(attached.release())
        retiring.isCompleted shouldBe false
        closePause.entered.isCompleted shouldBe false
        service.claimAttachment(qsid, contender) shouldBe false

        clock.now = 9000
        localTimer.fire()
        peerTimer.fire()
        clock.now = 10000
        await(sibling.write(Id.TopLevel, 42))
        await(sibling.read[Int](Id.TopLevel)) shouldBe Some(42)
        writePause.resume()
        if (afterCommit) await(committed.future)
        else intercept[InMemoryStateRepository.Rejected](await(committed.future)).reason shouldBe Rejection.Lost
        await(closePause.entered.future)
        drain.cancelled.get() shouldBe true
        destroyPause.entered.isCompleted shouldBe false
        service.claimAttachment(qsid, contender) shouldBe false
        closePause.resume()
        await(destroyPause.entered.future)
        retiring.isCompleted shouldBe false
        service.claimAttachment(qsid, contender) shouldBe false
        destroyPause.resume()
        await(retiring)
        await(pending.recover {
          case _: SessionAccessDenied => ()
          case error: InMemoryStateRepository.Rejected if error.reason == Rejection.Lost => ()
        })
        await(service.getApp(qsid)) shouldBe None
        service.claimAttachment(qsid, contender) shouldBe true
        service.releaseAttachment(qsid, contender)
        await(recovered.read[Int](Id.TopLevel)) shouldBe Some(99)
        await(recovery.release())
        await(other.release())
      } finally {
        writePause.resume()
        closePause.resume()
        destroyPause.resume()
        await(incoming.close())
        pages.close()
        peer.close()
      }
    }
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
