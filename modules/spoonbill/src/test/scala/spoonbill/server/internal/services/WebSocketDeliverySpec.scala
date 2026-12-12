package spoonbill.server.internal.services

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.concurrent.{Await, Future, Promise}
import scala.concurrent.duration.*
import spoonbill.effect.{Effect, Reporter, Stream}
import spoonbill.internal.Frontend

class WebSocketDeliverySpec extends AnyFlatSpec with Matchers {
  private given Effect[Future] = Effect.futureEffect
  private def await[A](value: Future[A]): A = Await.result(value, 5.seconds)
  private def frame(message: String, kind: Frontend.FrameKind = Frontend.FrameKind.Other,
    awaited: () => Boolean = () => true): Frontend.OutgoingFrame = Frontend.OutgoingFrame(message, kind, awaited)

  /** Pull completion is controlled by the test. No worker, timer, or sleep is needed. */
  private final class Source extends Stream[Future, Frontend.OutgoingFrame] {
    var pulls = 0
    var cancellations = 0
    var outstanding = Option.empty[Promise[Option[Frontend.OutgoingFrame]]]
    var onCancel: () => Future[Unit] = () => Future.unit
    def pull(): Future[Option[Frontend.OutgoingFrame]] = {
      outstanding shouldBe None
      pulls += 1
      val next = Promise[Option[Frontend.OutgoingFrame]]()
      outstanding = Some(next)
      next.future
    }
    def cancel(): Future[Unit] = { cancellations += 1; onCancel() }
    def emit(value: Frontend.OutgoingFrame): Unit = {
      val answer = outstanding.getOrElse(fail("No upstream pull"))
      outstanding = None
      answer.success(Some(value))
    }
    def end(): Unit = {
      val answer = outstanding.getOrElse(fail("No upstream pull"))
      outstanding = None
      answer.success(None)
    }
    def failWith(error: Throwable): Unit = {
      val answer = outstanding.getOrElse(fail("No upstream pull"))
      outstanding = None
      answer.failure(error)
    }
  }

  private final class Fixture(limits: WebSocketDelivery.Limits = WebSocketDelivery.Limits(), reporter: Reporter = Reporter.PrintReporter) {
    val source = new Source
    var releases = 0
    var releaseResult: Future[Unit] = Future.unit
    val delivery = new WebSocketDelivery[Future](reporter, limits)
    await(delivery.own(source, () => {
      releases += 1
      source.cancel().flatMap(_ => releaseResult)(scala.concurrent.ExecutionContext.parasitic)
    }))
    def attach(attempt: Long, seen: Long): Stream[Future, String] =
      await(delivery.attach(attempt, seen)).getOrElse(fail(s"Rejected $attempt/$seen"))
    def fresh(attempt: Long = 1L, seen: Long = 0L): Stream[Future, String] = {
      val output = attach(attempt, seen)
      await(output.pull()) shouldBe Some(s"@$seen")
      output
    }
  }

  "WebSocket delivery" should "send its sync first, then ordered frame and DOM numbers on demand" in {
    val f = new Fixture
    val output = f.fresh()
    f.source.pulls shouldBe 0
    val first = output.pull()
    first.isCompleted shouldBe false
    f.source.pulls shouldBe 1
    f.source.emit(frame("[4,1]", Frontend.FrameKind.Dom))
    await(first) shouldBe Some("1:1:[4,1]")
    val second = output.pull()
    f.source.emit(frame("[9]"))
    await(second) shouldBe Some("2:1:[9]")
    val third = output.pull()
    f.source.emit(frame("[4,2]", Frontend.FrameKind.Dom))
    await(third) shouldBe Some("3:2:[4,2]")
    f.source.pulls shouldBe 3
  }

  it should "retain every unacknowledged frame and replay only the missing suffix" in {
    val f = new Fixture
    val first = f.fresh()
    for (n <- 1 to 3) {
      val answer = first.pull()
      f.source.emit(frame(s"[$n]", Frontend.FrameKind.Dom))
      await(answer) shouldBe Some(s"$n:$n:[$n]")
    }
    await(f.delivery.acknowledge(1L, 1L)) shouldBe true
    await(first.cancel())
    f.releases shouldBe 0
    f.source.cancellations shouldBe 0
    val replacement = f.fresh(2L, 1L)
    await(replacement.pull()) shouldBe Some("2:2:[2]")
    await(replacement.pull()) shouldBe Some("3:3:[3]")
    f.source.pulls shouldBe 3
    await(f.delivery.attach(3L, 0L)) shouldBe None
    f.delivery.isCurrent(2L) shouldBe true
  }

  it should "keep one outstanding upstream pull across replacement and release" in {
    val f = new Fixture
    val old = f.fresh()
    val pendingOld = old.pull()
    val next = f.fresh(2L)
    await(pendingOld) shouldBe None
    val pendingNext = next.pull()
    await(f.delivery.detach(1L))
    await(old.cancel())
    f.delivery.isCurrent(2L) shouldBe true
    f.source.pulls shouldBe 1
    await(next.cancel())
    await(pendingNext) shouldBe None
    f.source.emit(frame("[4]", Frontend.FrameKind.Dom))
    f.source.pulls shouldBe 1
    val third = f.fresh(3L)
    await(third.pull()) shouldBe Some("1:1:[4]")
    await(old.pull()) shouldBe None
    await(next.pull()) shouldBe None
    f.source.cancellations shouldBe 0
    f.releases shouldBe 0
  }

  it should "reject stale attempts, stale cursors, and acknowledgements beyond that socket's sent prefix" in {
    val f = new Fixture
    await(f.delivery.attach(0L, 0L)) shouldBe None
    await(f.delivery.attach(-1L, 0L)) shouldBe None
    await(f.delivery.attach(WebSocketDelivery.MaxSafeNumber + 1L, 0L)) shouldBe None
    val first = f.fresh(4L)
    await(f.delivery.attach(3L, 0L)) shouldBe None
    await(f.delivery.attach(4L, 0L)) shouldBe None
    await(f.delivery.attach(5L, -1L)) shouldBe None
    await(f.delivery.attach(5L, 1L)) shouldBe None
    for (n <- 1 to 2) {
      val pending = first.pull()
      f.source.emit(frame("[9]"))
      await(pending) shouldBe Some(s"$n:0:[9]")
    }
    val next = f.fresh(5L)
    await(f.delivery.acknowledge(4L, 1L)) shouldBe false
    await(f.delivery.acknowledge(5L, 2L)) shouldBe false
    await(next.pull()) shouldBe Some("1:0:[9]")
    await(f.delivery.acknowledge(5L, 1L)) shouldBe true
    await(f.delivery.acknowledge(5L, 1L)) shouldBe true
    await(f.delivery.acknowledge(5L, 0L)) shouldBe false
    await(f.delivery.attach(6L, 0L)) shouldBe None
    await(f.delivery.attach(6L, 3L)) shouldBe None
    f.delivery.isCurrent(5L) shouldBe true
  }

  it should "stop at 32 retained frames and resume a waiting demand only after an acknowledgement" in {
    val f = new Fixture
    val output = f.fresh()
    for (n <- 1 to 32) {
      val pending = output.pull()
      f.source.emit(frame("x"))
      await(pending) shouldBe Some(s"$n:0:x")
    }
    val blocked = output.pull()
    blocked.isCompleted shouldBe false
    f.source.pulls shouldBe 32
    await(f.delivery.acknowledge(1L, 0L)) shouldBe true
    f.source.pulls shouldBe 32
    await(f.delivery.acknowledge(1L, 1L)) shouldBe true
    f.source.pulls shouldBe 33
    f.source.emit(frame("y"))
    await(blocked) shouldBe Some("33:0:y")
  }

  it should "stop at the character budget, while allowing one frame larger than the budget" in {
    val f = new Fixture(WebSocketDelivery.Limits(maxCharacters = 4L))
    val output = f.fresh()
    val first = output.pull()
    f.source.emit(frame("1234"))
    await(first) shouldBe Some("1:0:1234")
    val blocked = output.pull()
    f.source.pulls shouldBe 1
    await(f.delivery.acknowledge(1L, 1L)) shouldBe true
    f.source.emit(frame("a much larger frame"))
    await(blocked) shouldBe Some("2:0:a much larger frame")
    val blockedAgain = output.pull()
    blockedAgain.isCompleted shouldBe false
    f.source.pulls shouldBe 2
    await(f.delivery.acknowledge(1L, 2L)) shouldBe true
    f.source.pulls shouldBe 3
  }

  it should "replace an expired replayed command with a keep-alive under its original number" in {
    val f = new Fixture
    var awaited = true
    val first = f.fresh()
    val pending = first.pull()
    f.source.emit(frame("command", Frontend.FrameKind.Command, () => awaited))
    await(pending) shouldBe Some("1:0:command")
    awaited = false
    val next = f.fresh(2L)
    await(next.pull()) shouldBe Some(s"1:0:${Frontend.KeepAliveMessage}")
    f.source.pulls shouldBe 1
  }

  it should "drop a command that expires while its first delivery waits without a socket" in {
    val f = new Fixture
    val output = f.fresh()
    val pending = output.pull()
    await(output.cancel())
    await(pending) shouldBe None
    f.source.emit(frame("expired", Frontend.FrameKind.Command, () => false))
    val next = f.fresh(2L)
    await(next.pull()) shouldBe Some(s"1:0:${Frontend.KeepAliveMessage}")
    f.source.pulls shouldBe 1
  }

  it should "settle a pull and retire if command liveness throws" in {
    val f = new Fixture
    val output = f.fresh()
    val pending = output.pull()
    f.source.emit(frame("command", Frontend.FrameKind.Command, () => throw new IllegalStateException("liveness")))
    intercept[IllegalStateException](await(pending)).getMessage shouldBe "liveness"
    f.releases shouldBe 1
    f.delivery.isCurrent(1L) shouldBe false
    await(output.pull()) shouldBe None
  }

  it should "reserve a selected frame until its callback runs, so a reentrant pull cannot overtake it" in {
    val f = new Fixture
    val output = f.fresh()
    var competing = Option.empty[Future[Option[String]]]
    val pending = output.pull()
    f.source.emit(frame("command", Frontend.FrameKind.Command, () => { competing = Some(output.pull()); true }))
    await(pending) shouldBe Some("1:0:command")
    intercept[IllegalStateException](await(competing.get))
    f.source.pulls shouldBe 1
  }

  it should "fence a replay when its liveness callback replaces the socket" in {
    val f = new Fixture
    val first = f.fresh()
    var replaced = false
    var reenter = false
    val pending = first.pull()
    f.source.emit(frame("command", Frontend.FrameKind.Command, () => {
      if (reenter) replaced = await(f.delivery.attach(3L, 0L)).nonEmpty
      true
    }))
    await(pending) shouldBe Some("1:0:command")
    val next = f.fresh(2L)
    reenter = true
    await(next.pull()) shouldBe None
    replaced shouldBe true
    f.delivery.isCurrent(3L) shouldBe true
  }

  it should "refuse to confirm a new command while its delivery is still reserved" in {
    val f = new Fixture
    val first = f.fresh()
    val pending = first.pull()
    var acknowledged = false
    var replaced = false
    f.source.emit(frame("command", Frontend.FrameKind.Command, () => {
      acknowledged = await(f.delivery.acknowledge(1L, 1L))
      replaced = await(f.delivery.attach(2L, 1L)).nonEmpty
      true
    }))
    acknowledged shouldBe false
    replaced shouldBe false
    await(pending) shouldBe Some("1:0:command")
    await(f.delivery.acknowledge(1L, 1L)) shouldBe true
    f.fresh(2L, 1L)
  }

  it should "reject concurrent pulls without starting another upstream pull" in {
    val f = new Fixture
    val output = f.fresh()
    val pending = output.pull()
    intercept[IllegalStateException](await(output.pull()))
    f.source.pulls shouldBe 1
    f.source.emit(frame("x"))
    await(pending) shouldBe Some("1:0:x")
  }

  it should "retire once on output end or failure, and ignore late completions after close" in {
    for (failed <- Seq(false, true)) {
      val f = new Fixture
      val output = f.fresh()
      val pending = output.pull()
      if (failed) f.source.failWith(new IllegalStateException("source failed")) else f.source.end()
      await(pending) shouldBe None
      f.releases shouldBe 1
      f.source.cancellations shouldBe 1
      await(f.delivery.close())
      await(output.cancel())
      await(f.delivery.attach(2L, 0L)) shouldBe None
      f.releases shouldBe 1
    }
    val f = new Fixture
    val output = f.fresh()
    val pending = output.pull()
    await(f.delivery.close())
    await(pending) shouldBe None
    f.source.emit(frame("late"))
    await(f.delivery.attach(2L, 0L)) shouldBe None
    await(output.pull()) shouldBe None
    f.releases shouldBe 1
  }

  it should "close without awaiting a reentrant or unfinished release" in {
    val f = new Fixture
    f.source.onCancel = () => f.delivery.close()
    f.releaseResult = Future.never
    await(f.delivery.close())
    f.releases shouldBe 1
    f.source.cancellations shouldBe 1
  }

  it should "complete retirement even when error reporting throws" in {
    val reporter = new Reporter {
      private def broken(): Unit = throw new IllegalStateException("reporter failed")
      def error(message: String, cause: Throwable): Unit = broken()
      def error(message: String): Unit = broken()
      def warning(message: String, cause: Throwable): Unit = broken()
      def warning(message: String): Unit = broken()
      def info(message: String): Unit = broken()
      def debug(message: String): Unit = broken()
      def debug(message: String, a: Any): Unit = broken()
      def debug(message: String, a: Any, b: Any): Unit = broken()
      def debug(message: String, a: Any, b: Any, c: Any): Unit = broken()
    }
    val f = new Fixture(reporter = reporter)
    val output = f.fresh()
    val pending = output.pull()
    f.releaseResult = Future.failed(new IllegalStateException("release failed"))
    f.source.failWith(new IllegalStateException("source failed"))
    await(pending) shouldBe None
    await(f.delivery.close())
    f.releases shouldBe 1
    f.source.cancellations shouldBe 1
  }

  it should "trampoline synchronous upstream completions and reentrant socket demand" in {
    val first = Promise[Option[Frontend.OutgoingFrame]]()
    var pulls = 0
    var released = 0
    val source = new Stream[Future, Frontend.OutgoingFrame] {
      def pull(): Future[Option[Frontend.OutgoingFrame]] = {
        pulls += 1
        if (pulls == 1) first.future
        else Future.successful(Option.when(pulls <= 2000)(frame("x")))
      }
      def cancel(): Future[Unit] = Future.unit
    }
    val delivery = new WebSocketDelivery[Future](Reporter.PrintReporter)
    await(delivery.own(source, () => { released += 1; source.cancel() }))
    val output = await(delivery.attach(1L, 0L)).get
    await(output.pull()) shouldBe Some("@0")
    var received = 0L
    val done = Promise[Unit]()
    def consume(): Unit = Effect[Future].runAsync(output.pull()) {
      case Right(Some(message)) =>
        received += 1L
        message shouldBe s"$received:0:x"
        await(delivery.acknowledge(1L, received)) shouldBe true
        consume()
      case Right(None) => done.success(())
      case Left(error) => done.failure(error)
    }
    consume()
    first.success(Some(frame("x")))
    await(done.future)
    received shouldBe 2000L
    released shouldBe 1
  }

  it should "cancel ownership supplied after close" in {
    val source = new Source
    var releases = 0
    val delivery = new WebSocketDelivery[Future](Reporter.PrintReporter)
    await(delivery.close())
    await(delivery.own(source, () => { releases += 1; source.cancel() }))
    source.cancellations shouldBe 1
    releases shouldBe 1
    await(delivery.attach(1L, 0L)) shouldBe None
  }

  it should "retire before emitting a number outside its safe range" in {
    val f = new Fixture(WebSocketDelivery.Limits(maxNumber = 2L))
    val output = f.fresh()
    for (n <- 1 to 2) {
      val pending = output.pull()
      f.source.emit(frame("x", Frontend.FrameKind.Dom))
      await(pending) shouldBe Some(s"$n:$n:x")
      await(f.delivery.acknowledge(1L, n.toLong)) shouldBe true
    }
    await(output.pull()) shouldBe None
    f.source.pulls shouldBe 2
    f.releases shouldBe 1
  }
}
