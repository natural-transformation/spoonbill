package spoonbill.effect

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.concurrent.{Await, Future, Promise}
import scala.concurrent.duration.*

final class StreamReadySpec extends AnyFlatSpec with Matchers {
  private def await[A](future: Future[A]): A = Await.result(future, 10.seconds)
  private val values = 1 to 65536
  private val total  = values.foldLeft(0L)(_ + _)

  private def addInOrder(sum: Long, value: Int): Long = {
    require(sum == value.toLong * (value - 1) / 2, s"Unexpected value $value after sum $sum")
    sum + value
  }

  for ((name, effect) <- List("built-in" -> Effect.futureEffect, "composed" -> new ReaderFiberFutureEffect())) {
    given Effect[Future] = effect
    def ready = await(Stream.emits(values).mat[Future]())

    s"Stream with the $name Future instance" should "visit every ready value in order with foreach" in {
      var sum = 0L
      await(ready.foreach { value =>
        sum = addInOrder(sum, value)
        Future.unit
      })
      sum shouldBe total
    }

    it should "fold every ready value from left to right" in {
      await(ready.fold(0L)(addInOrder)) shouldBe total
    }

    it should "foldAsync every ready value from left to right" in {
      await(ready.foldAsync(0L)((sum, value) => Future.successful(addInOrder(sum, value)))) shouldBe total
    }
  }

  "Stream.foreach" should "drain a queued burst in order when the first handler resumes" in {
    val queue   = Queue[Future, Int]()
    val release = Promise[Unit]()
    val seen    = Vector.newBuilder[Int]
    val burst   = 1 to 10000
    val done = queue.stream.foreach { value =>
      seen += value
      if (value == 1) release.future else Future.unit
    }
    burst.foreach(queue.offerUnsafe)
    queue.unsafeStop()
    await(queue.size()) shouldBe (burst.size - 1)
    done.isCompleted shouldBe false
    release.success(())
    await(done)
    seen.result() shouldBe burst
  }

  it should "propagate a late failed pull after a long run of ready values" in {
    val last  = Promise[Option[Int]]()
    val error = new IllegalStateException("source failed")
    val tail = new Stream[Future, Int] {
      def pull(): Future[Option[Int]] = last.future
      def cancel(): Future[Unit]      = Future.unit
    }
    val input = await(Stream.emits(values).mat[Future]()) ++ tail
    var sum   = 0L
    val done = input.foreach { value =>
      sum = addInOrder(sum, value)
      Future.unit
    }
    sum shouldBe total
    done.isCompleted shouldBe false
    last.failure(error)
    await(done.failed) should be theSameInstanceAs error
  }

  "Stream.foldAsync" should "leave a reentrant offer queued when the pending step fails" in {
    val queue = Queue[Future, Int]()
    val step  = Promise[Int]()
    val error = new IllegalStateException("failed step")
    val result = queue.stream.foldAsync(0) { (_, value) =>
      require(value == 1 && queue.offerUnsafe(2))
      step.future
    }
    queue.offerUnsafe(1) shouldBe true
    result.isCompleted shouldBe false
    step.failure(error)
    await(result.failed) should be theSameInstanceAs error
    await(queue.dequeueAll()) shouldBe Seq(2)
  }

  it should "use the supplied flatMap even when the step is already complete" in {
    val step  = Future.successful(2)
    val error = new IllegalStateException("rejected by custom effect")
    given Effect[Future] = new ReaderFiberFutureEffect {
      override def flatMap[A, B](value: Future[A])(f: A => Future[B]): Future[B] =
        if (value eq step) Future.failed(error) else super.flatMap(value)(f)
    }
    val stream = await(Stream(1, 2).mat[Future]())
    val result = stream.foldAsync(0)((_, value) => if (value == 1) Future.successful(1) else step)
    await(result.failed) should be theSameInstanceAs error
  }
}
