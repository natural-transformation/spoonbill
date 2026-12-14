package spoonbill.server.internal.services

import avocet.dsl.*
import avocet.dsl.html.*
import cats.effect.IO
import cats.effect.unsafe.implicits.global
import java.util.UUID
import java.util.concurrent.{CountDownLatch, TimeUnit}
import java.util.concurrent.atomic.{AtomicInteger, AtomicReference}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.concurrent.{Await, ExecutionContext, Promise}
import scala.concurrent.duration.*
import spoonbill.Qsid
import spoonbill.cats.IO3Effect
import spoonbill.core.security.Identifiers.ConnectionId
import spoonbill.core.security.Versions.ViewOwnershipEpoch
import spoonbill.data.Bytes
import spoonbill.effect.{Effect, Queue, Reporter, Scheduler, Stream}
import spoonbill.server.{
  ApplicationStateInitialization,
  SessionAccessControl,
  SessionAccessDenied,
  SessionGuard,
  SessionMode,
  SpoonbillServiceConfig,
  StateLoader
}
import spoonbill.snapshot.ViewSnapshotSession
import spoonbill.state.StateSerializer
import spoonbill.state.javaSerialization.*
import spoonbill.state.ownership.{InMemoryLease, InMemoryPageStore, InMemoryStateRepository}
import spoonbill.state.ownership.StorageProtocol.{Limits, Millis, Rejection, Retention}
import spoonbill.web.{PathAndQuery, Request}

class GuardedOpenCancellationSpec extends AnyFlatSpec with Matchers {
  private given Effect[IO]       = new IO3Effect(global)
  private given ExecutionContext = ExecutionContext.global
  private val limits = Limits(Millis(120000), Millis(30000), Millis(1000), Millis(5000), 2, 1, 1, 16, 8, 4096)
  private val settings = InMemoryLease.Settings(Millis(5000), 4)
  private val timer = new InMemoryLease.Timer {
    def every(period: Millis)(tick: () => Unit): () => Unit = () => ()
  }

  "A projected guarded repository" should "render HTTP without serializing the application root" in {
    given StateSerializer[String] = _ => fail("Serialized the projected HTTP state")
    val control = new SessionAccessControl[IO, String] {
      def authorizeHttp(request: Request.Head, state: String): IO[Unit] = IO.unit
      def open(qsid: Qsid, request: Request.Head, connection: ConnectionId): IO[SessionGuard[IO, String]] =
        fail("Opened a socket guard during HTTP rendering")
    }
    val config = SpoonbillServiceConfig[IO, String, Unit](
      stateLoader = StateLoader.default("rendered locally"),
      document = state => Html(body(div(state))),
      sessionMode = SessionMode.CustomGuard(control)
    )
    val repository = new ManagedPageService.GuardedRepository(limits.copy(bytesPerPage = 1), Retention.Discard,
      projected = true)
    val host = repository.open(config, settings, timer)
    try {
      val request = Request(Request.Method.Get, PathAndQuery.Root, Nil, None, Stream.empty[IO, Bytes])
      val response = host.service.http(request).timeout(5.seconds).unsafeRunSync()
      response.status.code shouldBe 200
      val html = response.body.fold(Bytes.empty)(_ ++ _).timeout(5.seconds).unsafeRunSync().asUtf8String
      html should include("rendered locally")
      html should include("render:'")
    } finally host.close()
  }

  "A canceled guarded attach" should "release a guard returned after its caller and teardown have completed" in {
    lateGuard(resume = false, timeout = false)
  }

  it should "release a resumed guard returned after canceled attachment cleanup" in {
    lateGuard(resume = true, timeout = false)
  }

  it should "leave a fresh page for a peer and close a guard that opens after cancellation" in {
    cancelPageAttach(Pause.Open)
  }

  it should "release the page for recovery when canceled during authorization before manager installation" in {
    cancelPageAttach(Pause.Authorize)
  }

  it should "discard the provisional page when canceled during reconstruction acknowledgement" in {
    cancelPageAttach(Pause.Acknowledge)
  }

  it should "discard the projected marker when canceled during snapshot initialization" in {
    cancelPageAttach(Pause.Initialize)
  }

  "An expired guarded attach" should "release its late guard exactly once after timeout cleanup" in {
    lateGuard(resume = false, timeout = true)
  }

  it should "discard the projected marker before a late snapshot initialization returns" in {
    cancelPageAttach(Pause.Initialize, expireSetup = true)
  }

  private final class Deadlines extends SessionsService.RequiredTiming[IO] {
    val first   = new AtomicReference[() => IO[Unit]]()
    val fire    = new AtomicReference[() => IO[Unit]]()
    val settled = new AtomicReference[Promise[Unit]]()
    def scheduleOnce(delay: FiniteDuration)(job: => IO[Unit]): IO[Scheduler.JobHandler[IO, Unit]] = IO {
      val canceled = Promise[Unit]()
      first.compareAndSet(null, () => job)
      fire.set(() => job)
      settled.set(canceled)
      new Scheduler.JobHandler[IO, Unit] {
        def unsafeCancel(): Unit = { canceled.trySuccess(()); () }
        def cancel(): IO[Unit]   = IO(unsafeCancel())
        def result: IO[Unit]     = IO.unit
      }
    }
  }

  private enum Pause { case Open, Authorize, Acknowledge, Initialize }

  private def cancelPageAttach(pause: Pause, expireSetup: Boolean = false): Unit = {
    val afterClaim  = pause != Pause.Open
    val projected   = pause == Pause.Initialize
    val reconstruct = pause == Pause.Acknowledge || projected
    val store = InMemoryStateRepository(limits)
    def openPages() = InMemoryPageStore.open[IO](store, settings, timer,
      reporter = Reporter.PrintReporter).toOption.get
    val entered = Promise[String]()
    val resume  = Promise[Unit]()
    val closed  = Promise[Unit]()
    val closes  = new AtomicInteger()
    val acknowledgements = new AtomicInteger()
    def suspend(at: String): IO[Unit] = IO(entered.success(at)) *> IO.fromFuture(IO.pure(resume.future))
    val guard = new SessionGuard[IO, String] {
      val applicationStateInitialization: ApplicationStateInitialization[IO] =
        if (reconstruct) ApplicationStateInitialization.Reconstructed[IO](() =>
          IO(acknowledgements.incrementAndGet()) *> (if (projected) IO.unit else suspend("acknowledge")))
        else ApplicationStateInitialization.Retained[IO]()
      override val ownershipEpoch = Option.when(reconstruct)(ViewOwnershipEpoch.initial)
      override val viewSnapshots = Option.when(projected)(new ViewSnapshotSession[IO, String] {
        val ownerEpoch = ViewOwnershipEpoch.initial
        def initialize(fresh: String): IO[String] = suspend("initialize").as("restored")
        def commit(candidate: String): IO[Unit]   = IO.raiseError(new AssertionError("Unexpected snapshot write"))
      })
      def authorize(state: String): IO[Unit]   = if (reconstruct) IO.unit else suspend(state)
      def connected(state: String): IO[String] = IO.pure(state)
      def close(): IO[Unit]                    = IO { closes.incrementAndGet(); closed.trySuccess(()); () }
    }
    val control = new SessionAccessControl[IO, String] {
      def authorizeHttp(request: Request.Head, state: String): IO[Unit] = IO.unit
      def open(qsid: Qsid, request: Request.Head, connection: ConnectionId): IO[SessionGuard[IO, String]] =
        (if (afterClaim) IO.unit else suspend("open")).as(guard)
    }
    val config = SpoonbillServiceConfig[IO, String, String](
      stateLoader = StateLoader.default("unused"),
      document = state => Html(body(div(state))),
      sessionMode = SessionMode.CustomGuard(control)
    )
    val timing   = new Deadlines
    val qsid     = Qsid.of("guarded-page", UUID.randomUUID().toString)
    val request  = Request(Request.Method.Get, PathAndQuery.Root, Nil, None, ())
    val incoming = Queue[IO, String]()
    val pages    = openPages()
    val peer     = openPages()
    try {
      val store = new ManagedPageService.GuardedPages(pages, Retention.KeepFor(Millis(30000)), projected = projected)
      val service = new SessionsService(config, new PageService(config), Some(timing), guardedPages = Some(store))
      val ref =
        if (projected) service.renderPage(qsid, request)((_, ref) => IO.pure(ref.get)).unsafeRunSync()
        else pages.render(qsid.viewKey, "rendered", Millis(30000))(page => IO.pure(page)).unsafeRunSync().toOption.get
      // The first timer after HTTP rendering bounds setup, including all of its guard calls.
      timing.first.set(null)
      val attach = service.createAppIfNeeded(qsid, request, incoming.stream, reference = Some(ref))
      val (result, cancel) = attach.attempt.unsafeToFutureCancelable()
      val expected = pause match {
        case Pause.Open        => "open"
        case Pause.Authorize   => "rendered"
        case Pause.Acknowledge => "acknowledge"
        case Pause.Initialize  => "initialize"
      }
      Await.result(entered.future, 5.seconds) shouldBe expected
      val pending = timing.settled.get().future
      if (afterClaim)
        peer.claim(ref, Retention.Discard)(_ => IO.unit).unsafeRunSync() shouldBe Left(Rejection.AlreadyOwned)
      if (expireSetup) {
        timing.first.get()().unsafeRunSync()
        peer.recover(ref, Retention.Discard)(_ => IO.unit).unsafeRunSync() shouldBe Left(Rejection.Missing)
        resume.success(())
        Await.result(result, 5.seconds).left.toOption.get shouldBe a[SessionAccessDenied]
      } else Await.result(cancel(), 5.seconds)
      Await.result(incoming.cancelSignal.unsafeToFuture(), 2.seconds)
      closes.get() shouldBe (if (afterClaim) 1 else 0)
      service.getApp(qsid).unsafeRunSync() shouldBe None

      // Teardown releases both the local attachment and the stored page.
      val next = ConnectionId.fromUuid(UUID.randomUUID())
      service.claimAttachment(qsid, next) shouldBe true
      service.releaseAttachment(qsid, next)
      val read =
        if (afterClaim) peer.recover(ref, Retention.Discard)(_.manager.read[String](avocet.Id.TopLevel))
        else peer.claim(ref, Retention.Discard)(_.manager.read[String](avocet.Id.TopLevel))
      if (reconstruct) read.unsafeRunSync() shouldBe Left(Rejection.Missing)
      else read.unsafeRunSync() shouldBe Right(Some("rendered"))
      resume.trySuccess(())
      Await.result(pending, 2.seconds)
      Await.result(closed.future, 2.seconds)
      closes.get() shouldBe 1
      acknowledgements.get() shouldBe (if (pause == Pause.Acknowledge) 1 else 0)
      service.getApp(qsid).unsafeRunSync() shouldBe None
      if (reconstruct) peer.guarded(ref, Retention.Discard).unsafeRunSync() shouldBe None
    } finally {
      resume.trySuccess(())
      incoming.close().unsafeRunSync()
      peer.close()
      pages.close()
    }
  }

  private def lateGuard(resume: Boolean, timeout: Boolean): Unit = {
    val opening   = new CountDownLatch(1)
    val delivered = Promise[SessionGuard[IO, String]]()
    val closed    = Promise[Unit]()
    val closes    = new AtomicInteger()
    val timing    = new Deadlines
    val guard = new SessionGuard[IO, String] {
      val applicationStateInitialization: ApplicationStateInitialization[IO] =
        ApplicationStateInitialization.Retained[IO]()
      def authorize(state: String): IO[Unit]   = IO.unit
      def connected(state: String): IO[String] = IO.pure(state)
      def close(): IO[Unit]                    = IO { closes.incrementAndGet(); closed.trySuccess(()); () }
    }
    val control = new SessionAccessControl[IO, String] {
      def authorizeHttp(request: Request.Head, state: String): IO[Unit] = IO.unit
      def open(qsid: Qsid, request: Request.Head, connection: ConnectionId): IO[SessionGuard[IO, String]] =
        IO(opening.countDown()) *> IO.fromFuture(IO.pure(delivered.future))
      override def resume(
        qsid: Qsid,
        request: Request.Head,
        connection: ConnectionId
      ): Option[IO[SessionGuard[IO, String]]] =
        Some(open(qsid, request, connection))
    }
    val config = SpoonbillServiceConfig[IO, String, String](
      stateLoader = StateLoader.default("initial"),
      document = state => Html(body(div(state))),
      sessionMode = SessionMode.CustomGuard(control)
    )
    val service  = new SessionsService(config, new PageService(config), Some(timing))
    val qsid     = Qsid.of("late-guard", UUID.randomUUID().toString)
    val request  = Request(Request.Method.Get, PathAndQuery.Root, Nil, None, ())
    val incoming = Queue[IO, String]()
    if (!resume) service.initAppState(qsid, request).unsafeRunSync()
    val attach = service.createAppIfNeeded(qsid, request, incoming.stream).void
    try {
      if (timeout) {
        val result = attach.attempt.unsafeToFuture()
        opening.await(5, TimeUnit.SECONDS) shouldBe true
        timing.fire.get()().unsafeRunSync()
        Await.result(result, 5.seconds).left.toOption.get shouldBe a[SessionAccessDenied]
      } else {
        val cancel = attach.unsafeRunCancelable()
        opening.await(5, TimeUnit.SECONDS) shouldBe true
        Await.result(cancel(), 5.seconds)
      }
      closes.get() shouldBe 0
      delivered.success(guard)
      Await.result(closed.future, 2.seconds)
      closes.get() shouldBe 1
      service.getApp(qsid).unsafeRunSync() shouldBe None
    } finally {
      delivered.trySuccess(guard)
      if (closes.get() == 0) guard.close().unsafeRunSync()
      incoming.close().unsafeRunSync()
    }
  }
}
