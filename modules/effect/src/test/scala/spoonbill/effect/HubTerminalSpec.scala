package spoonbill.effect

import java.io.{ByteArrayOutputStream, PrintStream}
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicInteger
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.concurrent.{Await, Future, Promise}
import scala.concurrent.duration.*

class HubTerminalSpec extends AnyFlatSpec with Matchers {
  private given Effect[Future]              = Effect.futureEffect
  private def await[A](value: Future[A]): A = Await.result(value, 3.seconds)
  private final class Input extends Stream[Future, Int] {
    val read                        = Promise[Option[Int]]()
    val cancellation                = new CancellationException("upstream canceled")
    var pulls                       = 0
    var cancellations               = 0
    def pull(): Future[Option[Int]] = { pulls += 1; read.future }
    def cancel(): Future[Unit]      = { cancellations += 1; read.tryFailure(cancellation); Future.unit }
  }

  // Count this particular error at the public background reporter without
  // replacing System.out or changing the reporter shared by other tests.
  private final class SourceFailure extends Exception("source failed") {
    val reports = new AtomicInteger
    override def printStackTrace(out: PrintStream): Unit = { reports.incrementAndGet(); () }
  }

  for ((reader, effect) <- List("callback pump" -> Effect.futureEffect, "reader fiber" -> new ReaderFiberFutureEffect)) {
    s"A public hub on the $reader" should "report a failed read once after the last subscriber leaves" in {
      val input   = new Input
      val hub     = Hub(input, 2)(using effect)
      val first   = hub.newStreamUnsafe()
      val pending = first.pull()
      input.pulls shouldBe 1
      await(first.cancel())
      await(pending) shouldBe None

      val error = new SourceFailure
      Console.withOut(new ByteArrayOutputStream) { input.read.failure(error) }
      error.reports.get() shouldBe 1
      intercept[IllegalStateException](hub.newStreamUnsafe()).getMessage shouldBe "Hub is closed"
      await(hub.newStream().failed).getMessage shouldBe "Hub is closed"
      await(first.cancel())
      await(first.pull()) shouldBe None
      error.reports.get() shouldBe 1
      input.cancellations shouldBe 0
    }

    it should "leave the original error with a subscriber that joins during the read, even before its first pull" in {
      val input   = new Input
      val hub     = Hub(input, 2)(using effect)
      val first   = hub.newStreamUnsafe()
      val pending = first.pull()
      await(first.cancel())
      await(pending) shouldBe None
      val replacement = hub.newStreamUnsafe()
      val error       = new SourceFailure
      input.read.failure(error)
      await(replacement.pull().failed) should be theSameInstanceAs error
      await(replacement.cancel())
      input.pulls shouldBe 1
      error.reports.get() shouldBe 0
    }

    it should "deliver the same failure to all waiting subscribers without a background report" in {
      val input   = new Input
      val hub     = Hub(input, 2)(using effect)
      val first   = hub.newStreamUnsafe().pull()
      val second  = hub.newStreamUnsafe().pull()
      val error   = new SourceFailure
      input.read.failure(error)
      await(first.failed) should be theSameInstanceAs error
      await(second.failed) should be theSameInstanceAs error
      input.pulls shouldBe 1
      error.reports.get() shouldBe 0
    }

    "A fanout router with its own owner" should s"leave reporting to that owner on the $reader" in {
      val input   = new Input
      val router  = StreamRoutingRuntime(input, StreamRoutingMachine.Mode.Fanout, 2)(using effect)
      val lane    = router.stream(router.newLane())
      val pending = lane.pull()
      await(lane.cancel())
      await(pending) shouldBe None
      val error = new SourceFailure
      input.read.failure(error)
      intercept[IllegalStateException](router.newLane())
      error.reports.get() shouldBe 0
    }
  }

  "A hub failure callback" should "let another thread check admission while it runs" in {
    val input  = new Input
    val during = Promise[Throwable]()
    lazy val router: StreamRoutingRuntime[Future, Int] = StreamRoutingRuntime(
      input,
      StreamRoutingMachine.Mode.Fanout,
      2,
      onUnclaimedFailure = Some { _ =>
        val join = Future(router.newLane())(scala.concurrent.ExecutionContext.global)
        during.complete(scala.util.Try(await(join.failed)))
        ()
      }
    )
    val lane    = router.stream(router.newLane())
    val pending = lane.pull()
    await(lane.cancel())
    await(pending) shouldBe None
    input.read.failure(new SourceFailure)
    await(during.future).getMessage shouldBe "Hub is closed"
  }

  for (cancelUpstream <- List(false, true)) {
    "A terminal upstream failure" should s"settle every hub subscriber (cancel-induced: $cancelUpstream)" in {
      val input   = new Input
      val hub     = Hub(input, 2)
      val first   = hub.newStreamUnsafe()
      val second  = hub.newStreamUnsafe()
      val driving = first.pull()
      val waiting = second.pull()
      val failure = if (cancelUpstream) input.cancellation else new IllegalStateException("upstream failed")
      try {
        if (cancelUpstream) await(input.cancel()) else input.read.failure(failure)
        await(driving.failed) should be theSameInstanceAs failure
        waiting.isCompleted shouldBe true
        await(waiting.failed) should be theSameInstanceAs failure
        await(first.pull().failed) should be theSameInstanceAs failure
        input.pulls shouldBe 1
        input.cancellations shouldBe (if (cancelUpstream) 1 else 0)
        intercept[IllegalStateException](hub.newStreamUnsafe())
      } finally { await(first.cancel()); await(second.cancel()) }
    }
  }

  "A completed hub" should "end later pulls without evaluating upstream again" in {
    val input      = new Input
    val hub        = Hub(input, 2)
    val subscriber = hub.newStreamUnsafe()
    val pending    = subscriber.pull()
    input.read.success(None)
    await(pending) shouldBe None
    await(subscriber.pull()) shouldBe None
    input.pulls shouldBe 1
    intercept[IllegalStateException](hub.newStreamUnsafe())
  }

  "A synchronously thrown upstream failure" should "close the hub with the original error" in {
    val error = new IllegalStateException("constructing pull")
    var pulls = 0
    val input = new Stream[Future, Int] {
      def pull(): Future[Option[Int]] = { pulls += 1; throw error }
      def cancel(): Future[Unit]      = Future.unit
    }
    val hub    = Hub(input)
    val first  = hub.newStreamUnsafe()
    val second = hub.newStreamUnsafe()
    await(first.pull().failed) should be theSameInstanceAs error
    await(second.pull().failed) should be theSameInstanceAs error
    pulls shouldBe 1
  }
}
