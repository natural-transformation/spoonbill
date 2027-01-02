package spoonbill.effect.io

import java.io.IOException
import java.util.concurrent.CancellationException
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.concurrent.{Await, Future, Promise}
import scala.concurrent.duration.*
import spoonbill.effect.{Effect, Stream}

final class ExactLengthSpec extends AnyFlatSpec with Matchers {
  private def await[A](future: Future[A]): A = Await.result(future, 10.seconds)
  private val one = Array(1.toByte)

  "An exact length" should "retain a stable final piece through arbitrary empty reads and send it exactly once" in {
    val shared = one.clone()
    var pulls = 0
    var cancels = 0
    val source = new Stream[Future, Array[Byte]] {
      def pull(): Future[Option[Array[Byte]]] = {
        pulls += 1
        shared(0) = if (pulls == 50001) 1 else 2
        Future.successful {
          if (pulls == 50001) Some(shared)
          else if (pulls <= 100001) Some(Array.emptyByteArray)
          else None
        }
      }
      def cancel(): Future[Unit] = { cancels += 1; Future.unit }
    }
    val checked = ExactLength(source, 1)
    await(checked.pull()).get.toList shouldBe one.toList
    await(checked.pull()) shouldBe None
    await(checked.cancel())
    pulls shouldBe 100002
    cancels shouldBe 0
  }

  it should "replay an early EOF failure without pulling or canceling the exhausted source again" in {
    var pulls = 0
    var cancels = 0
    val source = new Stream[Future, Array[Byte]] {
      def pull(): Future[Option[Array[Byte]]] = {
        pulls += 1
        Future.successful(Option.when(pulls == 1)(one))
      }
      def cancel(): Future[Unit] = { cancels += 1; Future.unit }
    }
    val checked = ExactLength(source, 2)
    await(checked.pull()).get.toList shouldBe one.toList
    val failure = await(checked.pull().failed)
    failure shouldBe a[IOException]
    await(checked.pull().failed) should be theSameInstanceAs failure
    await(checked.cancel())
    await(checked.cancel())
    await(checked.pull().failed) should be theSameInstanceAs failure
    pulls shouldBe 2
    cancels shouldBe 0
  }

  it should "keep the release claim when a Future hook refuses all further continuations" in {
    given Effect[Future] = Effect.future(Effect.FutureInstrumentation(
      continuation = Some(() => throw new IllegalStateException("refused"))))
    var cancels = 0
    val source = new Stream[Future, Array[Byte]] {
      def pull(): Future[Option[Array[Byte]]] = Future.never
      def cancel(): Future[Unit] = { cancels += 1; Future.unit }
    }
    val checked = ExactLength(source, 1)
    await(checked.cancel())
    await(checked.cancel())
    cancels shouldBe 1
  }

  for (at <- List("first piece", "confirmation"); result <- List("piece", "EOF", "failure")) {
    it should s"keep cancellation distinct from a late $result during $at" in {
      val pending = Promise[Option[Array[Byte]]]()
      var cancels = 0
      var pulls = 0
      val source = new Stream[Future, Array[Byte]] {
        def pull(): Future[Option[Array[Byte]]] = {
          pulls += 1
          if (pulls == 1 && at == "confirmation") Future.successful(Some(one)) else pending.future
        }
        def cancel(): Future[Unit] = { cancels += 1; Future.unit }
      }
      val checked = ExactLength(source, 1)
      val waiting = checked.pull()
      waiting.isCompleted shouldBe false
      await(checked.cancel())
      result match {
        case "piece" => pending.success(Some(one))
        case "EOF" => pending.success(None)
        case "failure" => pending.failure(new IOException("closed"))
      }
      await(waiting.failed) shouldBe a[CancellationException]
      await(checked.pull().failed) shouldBe a[CancellationException]
      await(checked.cancel())
      cancels shouldBe 1
    }
  }
}
