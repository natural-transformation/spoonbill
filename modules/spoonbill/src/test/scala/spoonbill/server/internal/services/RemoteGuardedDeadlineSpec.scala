package spoonbill.server.internal.services

import avocet.Id
import avocet.dsl.*
import avocet.dsl.html.{Html, body, div}
import java.util.UUID
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.concurrent.{Await, Future, Promise}
import scala.concurrent.duration.*
import spoonbill.{Component, Context, Qsid}
import spoonbill.core.security.Identifiers.ConnectionId
import spoonbill.core.security.Versions.ViewOwnershipEpoch
import spoonbill.core.security.ViewKey
import spoonbill.effect.{Effect, Queue, Scheduler, Stream}
import spoonbill.server.{ApplicationStateInitialization, SessionAccessControl, SessionAccessDenied, SessionGuard, SessionMode}
import spoonbill.state.{StateDeserializer, StateManager, StateSerializer}
import spoonbill.state.javaSerialization.*
import spoonbill.state.ownership.{GuardedPage, GuardedPageStore, PageStore, StateRepository}
import spoonbill.state.ownership.StorageProtocol.*
import spoonbill.web.{PathAndQuery, Request}

/** Hold the storage reply independently of the session deadlines. The
  * worker never runs a queued callback until the test drains it.
  */
final class RemoteGuardedDeadlineSpec extends AnyFlatSpec with Matchers {
  private def await[A](future: Future[A]): A = Await.result(future, 5.seconds)

  private final class Host(block: String, failCancel: Boolean = false) {
    val fixture = new GuardedPageFixture(None)
    val worker = fixture.worker
    val time = new LongPollingFixture.ManualTime(worker)
    val qsid = Qsid.of("guarded", "page")
    val ref = PageRef(StoreId(UUID.randomUUID()), qsid.viewKey, 1)
    val input = Queue[Future, String]()
    val entered = Promise[Unit]()
    val resume = Promise[Unit]()
    val claimReply = Promise[Either[Rejection, StateManager[Future]]]()
    val snapshotReply = Promise[StateManager.Snapshot]()
    var onRelease: () => Unit = () => ()
    var closes = 0
    var opens = 0
    var released = false
    var checkOwner: () => Future[Boolean] = () => Future.successful(!released)
    var deny = false
    val deletion = Promise[() => Future[Unit]]()
    var loss: () => Unit = () => fail("Missing loss callback")
    private var timers = Vector.empty[() => Future[Unit]]
    private val deadlines = new SessionsService.RequiredTiming[Future] {
      def scheduleOnce(delay: FiniteDuration)(job: => Future[Unit]): Future[Scheduler.JobHandler[Future, Unit]] = {
        val timer = time.poll.scheduleOnce(delay)(job)
        timers :+= (() => { await(timer).unsafeCancel(); job })
        timer
      }
    }

    private def gate[A](stage: String)(reply: => Future[A]): Future[A] =
      if (stage != block) reply
      else {
        entered.trySuccess(())
        resume.future.flatMap(_ => reply)(worker)
      }

    // Completing a promise inside release runs Future continuations inline.
    // Dispatching through the manual worker here would hide that ordering.
    private def hold[A](reply: Promise[A]): Future[A] = {
      entered.trySuccess(())
      reply.future
    }

    private val manager: StateManager[Future] = new StateManager[Future] {
      private val cached = StateManager.cached[Future](Map(Id.TopLevel -> 7))
      override private[spoonbill] def componentEdits = Option.when(block == "delete") {
        new StateManager.ComponentEdits[Future] {
          def observe(refresh: () => Unit, failed: Throwable => Unit): Unit = ()
          def enqueue(op: => Future[Unit], deleting: Boolean)(complete: Effect.Promise[Unit]): Unit = {
            deleting shouldBe true
            deletion.success(() => op.andThen { case result => complete(result.toEither) }(worker))
          }
        }
      }
      def read[T: StateDeserializer](node: Id): Future[Option[T]] = {
        // The ready frame captures its producer after local publication.
        if (block != "ready") gate("read")(cached.read[T](node))
        else sessions.getApp(qsid).flatMap {
          case Some(_) => gate("ready")(cached.read[T](node))
          case None    => cached.read[T](node)
        }(worker)
      }
      def write[T: StateSerializer](node: Id, value: T) =
        gate(if (block == "transition") "transition" else "write")(cached.write(node, value))
      def delete(node: Id) = cached.delete(node)
      def snapshot = if (block == "snapshot reply") hold(snapshotReply) else gate("snapshot")(cached.snapshot)
    }
    private val owner = new GuardedPage[Future] {
      val page = ref
      val recovering = false
      override def onLoss(stop: () => Unit): Unit = loss = stop
      def acquire(reconstruct: Boolean): Future[Either[Rejection, StateManager[Future]]] =
        if (block == "claim reply") hold(claimReply) else gate("claim")(Future.successful(Right(manager)))
      def acquireProjected() = fail("Unexpected projected acquisition")
      def confirmReconstruction() = gate("confirm")(Future.successful(true))
      def live = checkOwner()
      def release() = {
        if (!released) { released = true; onRelease() }
        gate("release")(Future.unit)
      }
    }
    private val pages = new GuardedPageStore[Future] {
      def remote = true
      def isStopped = false
      def guarded(page: PageRef, retention: Retention): Future[Option[GuardedPage[Future]]] =
        gate("observe")(Future.successful(Some(owner)))
      def onShutdown(stop: () => Unit) = true
      def removeShutdownListener(stop: () => Unit): Unit = ()
      def close(): Unit = ()
      def renderLoaded[S: StateSerializer, A](key: ViewKey, lifetime: Millis)(load: => Future[S])(
        build: (PageRef, S) => Future[A]
      ) = fail("Unexpected render")
      def attach(page: PageRef, setup: PageStore.Setup[Future])(use: PageStore.View[Future] => Future[Unit]) =
        fail("Unexpected unguarded attachment")
    }
    private val guard = new SessionGuard[Future, Int] {
      val applicationStateInitialization =
        if (block == "write" || block == "confirm")
          ApplicationStateInitialization.Reconstructed[Future](() => Future.unit)
        else ApplicationStateInitialization.Retained[Future]()
      override def ownershipEpoch = ViewOwnershipEpoch.fromLong(1).toOption
      def authorize(state: Int) = if (deny) Future.failed(new SessionAccessDenied) else gate("authorize")(Future.unit)
      def connected(state: Int) = Future.successful(state)
      def close() = { closes += 1; Future.unit }
    }
    private val access = new SessionAccessControl[Future, Int] {
      def authorizeHttp(request: Request.Head, state: Int) = Future.unit
      def open(id: Qsid, request: Request.Head, connection: ConnectionId) = {
        opens += 1
        gate("open")(Future.successful(guard))
      }
    }
    private val config = {
      val base = fixture.sessions.config.copy(sessionMode = SessionMode.CustomGuard(access))(worker)
      if (block != "delete") base
      else {
        val ctx = Context[Future, Int, Unit]
        import ctx.*
        val child = Component[Future, Int, Unit, Unit](0, "child") { (_, _, _) => div("child") }
        base.copy(document = state => Html(body(if (state == 7) div(child(())) else div("empty"))))(worker)
      }
    }
    val sessions = new SessionsService(config, new PageService(config), Some(deadlines), Some(time.idle),
      drainTiming = Some(deadlines),
      guardedPages = Some(new ManagedPageService.GuardedPages(pages, Retention.Discard)))
    private val request = Request(Request.Method.Get, PathAndQuery.Root, Nil, None, ())
    private val incoming = if (!failCancel) input.stream else new Stream[Future, String] {
      def pull() = input.stream.pull()
      def cancel(): Future[Unit] = {
        input.stream.cancel()
        throw new IllegalStateException("input cancellation failed")
      }
    }
    val pending = sessions.createAppIfNeeded(qsid, request, incoming, reference = Some(ref))
    worker.drain()

    def expire(): Unit = {
      await(entered.future)
      pending.isCompleted shouldBe false
      // The first timer bounds observation. The next bounds all of setup.
      await(timers(if (block == "observe") 0 else 1)())
      worker.drain()
    }

    def finish(): Unit = {
      resume.trySuccess(())
      worker.drain()
      await(input.cancelSignal)
      released shouldBe true
      closes shouldBe opens
      await(sessions.getApp(qsid)) shouldBe None
      time.activeTimers shouldBe 0
    }
  }

  "A late source observation" should "never enter the guard after its request reloaded" in {
    val host = new Host("observe")
    host.expire()
    await(host.pending) shouldBe SessionStart.Reload[Future]()
    host.finish()
    host.opens shouldBe 0
  }

  for (failCancel <- List(false, true)) {
    "A failed observation" should s"cancel input and preserve its original error (failCancel=$failCancel)" in {
      val host = new Host("observe", failCancel)
      val error = new java.io.IOException("observation failed")
      host.resume.failure(error)
      host.worker.drain()
      await(host.pending.failed) should be theSameInstanceAs error
      host.input.cancelSignal.isCompleted shouldBe true
      host.opens shouldBe 0
      host.time.activeTimers shouldBe 0
    }
  }

  "An authorization failure" should "survive the guard's own close signal" in {
    val host = new Host("authorize")
    val error = new IllegalStateException("guard refused setup")
    host.resume.failure(error)
    host.worker.drain()
    await(host.pending.failed) should be theSameInstanceAs error
    host.finish()
  }

  for (reason <- List(Rejection.Cancelled, Rejection.Lost, Rejection.Stale, Rejection.Capacity)) {
    "A claim reply" should s"distinguish cancellation and owner loss from live refusal ($reason)" in {
      val host = new Host("claim reply")
      host.claimReply.success(Left(reason))
      host.worker.drain()
      if (reason == Rejection.Cancelled || reason == Rejection.Lost)
        intercept[SessionAccessDenied](await(host.pending))
      else await(host.pending) shouldBe SessionStart.Reload[Future]()
      host.finish()
    }
  }

  for (stage <- List("snapshot", "transition")) {
    "Store-side loss" should s"deny a failed initial $stage before the shutdown notification" in {
      val host = new Host(stage)
      await(host.entered.future)
      host.resume.failure(new StateRepository.Rejected(Rejection.Lost))
      host.worker.drain()
      intercept[SessionAccessDenied](await(host.pending))
      host.finish()
    }
  }

  for (stage <- List("claim", "snapshot", "backend failure")) {
    "The setup deadline" should s"win when release completes a pending $stage inline" in {
      val host = new Host(if (stage == "claim") "claim reply" else "snapshot reply")
      host.onRelease = () => {
        stage match {
          case "claim" => host.claimReply.success(Left(Rejection.Cancelled))
          case "snapshot" => host.snapshotReply.failure(new StateRepository.Rejected(Rejection.Lost))
          case _ => host.snapshotReply.failure(new java.io.IOException("late failure"))
        }
        ()
      }
      host.expire()
      intercept[SessionAccessDenied](await(host.pending))
      host.closes shouldBe 1
      host.finish()
    }
  }

  for (stage <- List("open", "claim", "read", "write", "confirm", "snapshot", "ready")) {
    "The setup deadline" should s"deny and release without waiting for the $stage reply" in {
      val host = new Host(stage)
      host.expire()
      host.pending.isCompleted shouldBe true
      intercept[SessionAccessDenied](await(host.pending))
      host.released shouldBe true
      host.closes shouldBe (if (stage == "open") 0 else 1)
      host.finish()
    }
  }

  "Owner loss" should "wake bootstrap even before the setup deadline runs" in {
    val host = new Host("read")
    await(host.entered.future)
    host.loss()
    host.worker.drain()
    intercept[SessionAccessDenied](await(host.pending))
    host.released shouldBe true
    host.finish()
  }

  "Input closure" should "end setup while the initial snapshot is still pending" in {
    val host = new Host("snapshot")
    await(host.entered.future)
    await(host.input.close())
    host.worker.drain()
    host.pending.isCompleted shouldBe true
    intercept[SessionAccessDenied](await(host.pending))
    host.released shouldBe true
    host.closes shouldBe 1
    host.finish()
  }

  "A stopped view" should "drop input before the pending release revokes its owner" in {
    val host = new Host("release")
    val attached = await(host.pending).asInstanceOf[SessionStart.Attached[Future]]
    host.loss()
    host.worker.drain()
    await(host.entered.future)
    // The local view has denied admission. The store can still report
    // a live owner until release completes. A malformed frame makes
    // accidental delivery to the frontend observable in the reporter.
    var checks = 0
    host.checkOwner = () => { checks += 1; Future.successful(true) }
    try {
      await(host.input.enqueue("not a frame"))
      host.worker.drain()
      checks should be > 0
    } finally host.finish()
    await(attached.release())
    host.fixture.reports.errors shouldBe empty
  }

  "A failed input owner check" should "report the failure even if its type is a denial" in {
    val host = new Host("input")
    val attached = await(host.pending).asInstanceOf[SessionStart.Attached[Future]]
    val failure = new SessionAccessDenied
    host.checkOwner = () => Future.failed(failure)
    await(host.input.enqueue("""[6,"0:x"]"""))
    host.finish()
    await(attached.release())
    host.fixture.reports.errors shouldBe Vector("Unhandled error" -> failure)
  }

  "A denied child deletion" should "let the supervisor discard before ordinary guard retirement" in {
    val host = new Host("delete")
    val attached = await(host.pending).asInstanceOf[SessionStart.Attached[Future]]
    val access = await(host.sessions.getApp(host.qsid)).get.topLevelComponentInstance.browserAccess
    val removed = access.transitionForce(_ => 8)
    host.worker.drain()
    await(removed)
    host.deny = true
    val rejected = await(host.deletion.future)()
    host.worker.drain()
    intercept[SessionAccessDenied](await(rejected))
    // The real drain chooses Discard on this refusal, then signals loss.
    host.released shouldBe false
    host.loss()
    host.worker.drain()
    await(attached.release())
    host.finish()
  }
}
