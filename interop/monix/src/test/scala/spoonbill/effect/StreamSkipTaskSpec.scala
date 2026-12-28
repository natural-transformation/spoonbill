package spoonbill.effect

import monix.eval.Task
import monix.execution.Scheduler
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.concurrent.{Await, ExecutionContext}
import scala.concurrent.duration.*
import spoonbill.monix.MonixTaskEffect

final class StreamSkipTaskSpec extends AnyFlatSpec with Matchers {
  "Skipping in a Task" should "select a slot on each execution of the pull and keep the native run loop" in {
    given Scheduler = Scheduler.global
    given Effect[Task] = new MonixTaskEffect {
      override def fork[A](task: => Task[A])(implicit ec: ExecutionContext): Task[A] =
        Task.raiseError(new IllegalStateException("unexpected scheduling boundary"))
    }
    val source = Await.result(Stream.emits(1 to 65536).mat[Task]().runToFuture, 5.seconds)
    val merged = source.collect { case n if n > 65533 => n }.flatMapMergeAsync(2) {
      case 65534 => Stream.emits(Seq.empty[Int]).mat[Task]()
      case n     => Stream(n, -n).mat[Task]()
    }
    val pull = merged.pull()
    def next = Await.result(pull.runToFuture, 10.seconds)
    Vector.fill(6)(next) shouldBe Vector(Some(65535), Some(65536), Some(-65535), Some(-65536), None, None)
  }
}
