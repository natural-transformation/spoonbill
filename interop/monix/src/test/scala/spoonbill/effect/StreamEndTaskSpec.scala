package spoonbill.effect

import monix.eval.Task
import monix.execution.Scheduler
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.concurrent.Await
import scala.concurrent.duration.*
import spoonbill.monix.MonixTaskEffect

final class StreamEndTaskSpec extends AnyFlatSpec with Matchers {
  private given Scheduler    = Scheduler.global
  private given Effect[Task] = new MonixTaskEffect
  private def run[A](task: Task[A]): A = Await.result(task.runToFuture, 5.seconds)

  "A lazy concatenation" should "select a live side at execution and replay EOF without another pull" in {
    var pulls = 0
    def one(n: Int) = new Stream[Task, Int] {
      private val replies = Iterator(Some(n), None)
      def pull(): Task[Option[Int]] = {
        pulls += 1
        Task.eval(replies.next())
      }
      def cancel(): Task[Unit] = Task.unit
    }
    val read = (one(1) ++ one(2)).pull()
    pulls shouldBe 0
    Vector.fill(4)(run(read)) shouldBe Vector(Some(1), Some(2), None, None)
    pulls shouldBe 4
  }

  it should "cancel in input order only when the cancellation task runs" in {
    var canceled = Vector.empty[Int]
    def input(n: Int) = new Stream[Task, Int] {
      def pull(): Task[Option[Int]] = Task.now(Option.when(n == 2)(n))
      def cancel(): Task[Unit]      = Task.eval { canceled :+= n }
    }
    val joined = input(1) ++ (input(2) ++ input(3))
    run(joined.pull()) shouldBe Some(2)
    val cancel = joined.cancel()
    canceled shouldBe empty
    run(cancel)
    canceled shouldBe Vector(1, 2, 3)
  }

  "A lazy flatMap" should "create each child once when successive pulls run" in {
    var opened = Vector.empty[Int]
    val source = run(Stream(1, 2).mat[Task]())
    val read = source.flatMap { n =>
      opened :+= n
      Stream.unfold[Task, Int, Int](0)(i => Task.now((i + 1, Option.when(i < 2)(n + i))))
    }.pull()
    opened shouldBe empty
    Vector.fill(6)(run(read)) shouldBe Vector(Some(1), Some(2), Some(2), Some(3), None, None)
    opened shouldBe Vector(1, 2)
  }
}
