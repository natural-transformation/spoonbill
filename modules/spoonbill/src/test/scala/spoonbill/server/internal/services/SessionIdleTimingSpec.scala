package spoonbill.server.internal.services

import avocet.dsl.*
import avocet.dsl.html.*
import java.util.UUID
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.collection.mutable
import scala.concurrent.{Await, Future, Promise}
import scala.concurrent.duration.*
import spoonbill.{Extension, Qsid}
import spoonbill.effect.{Effect, Queue, Reporter, Scheduler}
import spoonbill.internal.TimerTestSupport.Reports
import spoonbill.core.security.Identifiers.ConnectionId
import spoonbill.server.{
  ApplicationStateInitialization,
  SessionAccessControl,
  SessionGuard,
  SessionMode,
  SpoonbillServiceConfig,
  StateLoader
}
import spoonbill.state.StateStorage
import spoonbill.state.javaSerialization.*
import spoonbill.testExecution.defaultExecutor
import spoonbill.web.{PathAndQuery, Request}

private[services] object SessionIdleTestSupport {
  given Effect[Future]              = Effect.futureEffect
  def await[A](value: Future[A]): A = Await.result(value, 3.seconds)

  final class Timing extends SessionsService.IdleTiming[Future] {
    val jobs                     = mutable.ArrayBuffer.empty[Job]
    var events                   = Vector.empty[String]
    var onCreated: Job => Unit   = _ => ()
    var onCancelled: Job => Unit = _ => ()
    final class Job(val id: Int, val delay: FiniteDuration, body: () => Future[Unit])
        extends Scheduler.JobHandler[Future, Unit] {
      var cancellations          = 0
      private val outcome        = Promise[Unit]()
      def unsafeCancel(): Unit   = { cancellations += 1; events :+= s"cancel:$id"; onCancelled(this) }
      def cancel(): Future[Unit] = Effect[Future].delay(unsafeCancel())
      def result: Future[Unit]   = outcome.future
      // This also models a callback already dispatched when cancellation arrives.
      def fire(): Future[Unit] = {
        events :+= s"fire:$id"
        val fired = Effect[Future].delayAsync(body())
        fired.onComplete(outcome.tryComplete)
        fired
      }
    }
    def unsafeScheduleOnce(delay: FiniteDuration)(job: => Future[Unit]): Job = {
      val next = new Job(jobs.size, delay, () => job)
      events :+= s"schedule:${next.id}"
      jobs += next
      onCreated(next)
      next
    }
    def scheduleOnce(delay: FiniteDuration)(job: => Future[Unit]): Future[Scheduler.JobHandler[Future, Unit]] =
      Effect[Future].delay(unsafeScheduleOnce(delay)(job))
  }

  final class Fixture(val guarded: Boolean, reporter: Reporter = new Reports) {
    val timing       = new Timing
    var destroyed    = 0
    var guardsClosed = 0
    val control = new SessionAccessControl[Future, Int] {
      def authorizeHttp(request: Request.Head, state: Int): Future[Unit] = Future.unit
      def open(qsid: Qsid, request: Request.Head, connection: ConnectionId): Future[SessionGuard[Future, Int]] =
        Future.successful(new SessionGuard[Future, Int] {
          val applicationStateInitialization: ApplicationStateInitialization[Future] =
            ApplicationStateInitialization.Retained[Future]()
          def authorize(state: Int): Future[Unit] = Future.unit
          def connected(state: Int): Future[Int]  = Future.successful(state)
          def close(): Future[Unit]               = { guardsClosed += 1; Future.unit }
        })
    }
    val config = SpoonbillServiceConfig[Future, Int, Unit](
      stateLoader = StateLoader.default(0),
      document = value => Html(body(div(value.toString))),
      reporter = reporter,
      sessionIdleTimeout = 5.seconds,
      sessionMode = if (guarded) SessionMode.CustomGuard(control)
                    else SessionMode.Legacy(),
      extensions = List(
        Extension.pure[Future, Int, Unit]("lifetime")(_ =>
          Extension.Handlers[Future, Int, Unit](onDestroy = _ => { destroyed += 1; Future.unit })
        )
      )
    )
    val service = new SessionsService(config, new PageService(config), idleTiming = Some(timing),
      suppliedStorage = Option.unless(guarded)(StateStorage.ephemeral[Future, Int]()))
    val qsid    = Qsid.of("idle-timing", if (guarded) "guarded" else "legacy")
    val request = Request(Request.Method.Get, PathAndQuery.Root, Nil, None, ())
    def attach(incoming: Queue[Future, String]): SessionStart.Attached[Future] = {
      await(service.initAppState(qsid, request))
      await(service.createAppIfNeeded(qsid, request, incoming.stream)).asInstanceOf[SessionStart.Attached[Future]]
    }
  }
}

class SessionIdleTimingSpec extends AnyFlatSpec with Matchers {
  import SessionIdleTestSupport.*
  import SessionIdleTestSupport.given

  private def checkRearming(f: Fixture, activity: => Future[Unit]): Unit = {
    await(activity)
    await(activity)
    f.timing.jobs.map(_.cancellations).toList shouldBe List(1, 1, 0)
    await(f.service.getApp(f.qsid)) shouldBe defined
    f.destroyed shouldBe 0
    await(f.timing.jobs.last.fire())
    await(f.service.getApp(f.qsid)) shouldBe None
    f.destroyed shouldBe 1
  }

  for (message <- List("Create idle timeout", "Reset idle timeout")) {
    s"Legacy idle rearming when logging '$message' throws" should "keep watching WebSocket heartbeats" in {
      val reporter = new StoredStateFixture.Recording(_.startsWith(message))
      val f        = new Fixture(guarded = false, reporter = reporter)
      val incoming = Queue[Future, String]()
      val attached = f.attach(incoming)
      try {
        checkRearming(f, incoming.enqueue("[6]"))
        reporter.debugs.exists(_.startsWith(message)) shouldBe true
      } finally await(attached.release())
    }

    it should "keep watching delivery progress for long polling and resumable WebSockets" in {
      val reporter = new StoredStateFixture.Recording(_.startsWith(message))
      val f        = new Fixture(guarded = false, reporter = reporter)
      val incoming = Queue[Future, String]()
      val progress = Queue[Future, Unit]()
      await(f.service.initAppState(f.qsid, f.request))
      val start = f.service.createAppIfNeeded(
        f.qsid,
        f.request,
        incoming.stream,
        PollAdmissionMachine.Transport.Poll,
        Some(UUID.randomUUID()),
        Some(progress.stream)
      )
      val owned = await(start).asInstanceOf[SessionStart.Owned[Future]]
      try {
        await(incoming.enqueue("[6]"))
        f.timing.jobs.size shouldBe 1
        checkRearming(f, progress.enqueue(()))
        reporter.debugs.exists(_.startsWith(message)) shouldBe true
      } finally await(owned.release())
    }
  }

  "Legacy session logging" should "allow a view to start, stay active and retire when every report throws" in {
    val reporter = new StoredStateFixture.Recording(_ => true)
    val f        = new Fixture(guarded = false, reporter = reporter)
    val incoming = Queue[Future, String]()
    val attached = f.attach(incoming)
    try {
      checkRearming(f, incoming.enqueue("[6]"))
      reporter.creates shouldBe 1
      reporter.debugs.count(_.startsWith("Reset idle timeout")) shouldBe 2
      reporter.debugs.count(_.contains("closed due")) shouldBe 1
    } finally await(attached.release())
  }

  it should "propagate fatal reporter failures" in {
    val failure  = new LinkageError("broken reporter")
    val reporter = new StoredStateFixture.Recording(_ => throw failure)
    val f        = new Fixture(guarded = false, reporter = reporter)
    intercept[LinkageError](f.service.reporter.debug("test")) should be theSameInstanceAs failure
  }

  for (guarded <- List(true, false)) {
    val mode = if (guarded) "Guarded" else "Legacy"

    s"$mode idle rearming" should "preserve its schedule-versus-cancel order on observed activity" in {
      val f        = new Fixture(guarded)
      val incoming = Queue[Future, String]()
      val attached = f.attach(incoming)
      try {
        f.timing.jobs.size shouldBe 1
        f.timing.jobs.head.delay shouldBe 5.seconds
        f.timing.events = Vector.empty
        await(incoming.enqueue("[6]"))
        f.timing.jobs.size shouldBe 2
        f.timing.events shouldBe (if (guarded) Vector("schedule:1", "cancel:0") else Vector("cancel:0", "schedule:1"))
        f.timing.jobs.head.cancellations shouldBe 1
        f.timing.jobs(1).cancellations shouldBe 0
      } finally await(attached.release())
    }

    it should "allow an already-dispatched canceled job to win closure once after rearming" in {
      val f        = new Fixture(guarded)
      val incoming = Queue[Future, String]()
      val attached = f.attach(incoming)
      try {
        await(incoming.enqueue("[6]"))
        await(f.timing.jobs.head.fire())
        await(f.service.getApp(f.qsid)) shouldBe None
        f.destroyed shouldBe 1
        f.timing.jobs(1).cancellations shouldBe (if (guarded) 1 else 0)
        await(f.timing.jobs(1).fire())
        await(attached.release())
        f.destroyed shouldBe 1
        f.guardsClosed shouldBe (if (guarded) 1 else 0)
      } finally await(attached.release())
    }

    it should "keep a later attachment alive when the old terminal job is delivered again" in {
      val f     = new Fixture(guarded)
      val first = f.attach(Queue[Future, String]())
      val old   = f.timing.jobs.head
      await(first.release())
      old.cancellations shouldBe (if (guarded) 1 else 0)
      val second = f.attach(Queue[Future, String]())
      try {
        val current = await(f.service.getApp(f.qsid)).get
        await(old.fire())
        await(f.service.getApp(f.qsid)).get should be theSameInstanceAs current
        f.destroyed shouldBe 1
      } finally await(second.release())
      f.destroyed shouldBe 2
    }
  }
}
