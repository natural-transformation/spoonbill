package spoonbill.zio

import _root_.zio.{Cause, FiberRef, Runtime}
import java.util.concurrent.ConcurrentLinkedQueue
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.concurrent.{Await, Future, Promise}
import scala.concurrent.duration.*
import spoonbill.effect.Effect

final class ZioPromiseSpec extends AnyFlatSpec with Matchers {
  private val runtime = Runtime.default
  private final case class Problem(cause: Throwable)
  private val effect = zioEffectInstance[Any, Problem](runtime)(Problem.apply)(_.cause)
  private def await[A](future: Future[A]): A = Await.result(future, 5.seconds)

  "A ZIO 1 promise" should "register afresh on each run and take only the first callback" in {
    var runs = 0
    val task = effect.promise[Int] { resume =>
      runs += 1
      resume(Right(runs))
      resume(Left(new IllegalStateException("late")))
    }
    runs shouldBe 0
    runtime.unsafeRun(task.either) shouldBe Right(1)
    runtime.unsafeRun(task.either) shouldBe Right(2)
  }

  it should "keep the calling fiber's context and lift the exact callback error" in {
    val ready = Promise[Effect.Promise[Int]]()
    val task = for {
      local <- FiberRef.make("default")
      _ <- local.set("caller")
      result <- effect.promise[Int](resume => { ready.success(resume); () }).either
      context <- local.get
    } yield (result, context)
    val result = runtime.unsafeRunToFuture(task)
    val resume = await(ready.future)
    val error = new InterruptedException("callback error")
    resume(Left(error))
    resume(Right(2))
    await(result) shouldBe (Left(Problem(error)), "caller")
  }

  it should "keep a registration throw before the first answer as a defect" in {
    val error = new IllegalStateException("registration")
    val rejected = effect.promise[Int](_ => throw error)
    runtime.unsafeRun(rejected.sandbox.either).left.map(_.defects) shouldBe Left(List(error))
  }

  for (throws <- List(false, true)) {
    it should s"keep the first answer and report a late defect once (reporter throws $throws)" in {
      val reports = new ConcurrentLinkedQueue[Cause[Any]]
      val selected = runtime.withReportFailure { cause =>
        reports.add(cause)
        if (throws) throw new IllegalStateException("reporter")
      }
      val adapter = zioEffectInstance[Any, Problem](selected)(Problem.apply)(_.cause)
      val error = new IllegalStateException("after completion")
      val answered = adapter.promise[Int] { resume => resume(Right(42)); throw error }
      runtime.unsafeRun(answered.either) shouldBe Right(42)
      reports.size() shouldBe 1
      reports.peek().defects shouldBe List(error)
    }
  }

  it should "allow interruption after registration and ignore a late answer" in {
    val registered = Promise[Effect.Promise[Int]]()
    val task = effect.promise[Int](resume => { registered.success(resume); () })
    val fiber = runtime.unsafeRun(task.forkDaemon)
    val resume = await(registered.future)
    val exit = await(runtime.unsafeRunToFuture(fiber.interrupt))
    exit.interrupted shouldBe true
    resume(Right(1))
    runtime.unsafeRun(fiber.await) shouldBe exit
  }
}
