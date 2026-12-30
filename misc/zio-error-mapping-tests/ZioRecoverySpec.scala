package spoonbill.zio

import _root_.zio.{Cause, Exit, Runtime, Task, ZIO}
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicInteger
import org.scalatest.flatspec.AnyFlatSpec
import scala.concurrent.{Await, Promise}
import scala.concurrent.duration.*
import spoonbill.effect.{AsyncTable, Effect}

/** The same recovery contract runs against both ZIO versions. */
final class ZioRecoverySpec extends AnyFlatSpec {
  private given effect: Effect[Task] = taskEffectInstance(Runtime.default)
  private val thrown = new IllegalStateException("thrown") with scala.util.control.NoStackTrace
  private val other  = new IllegalArgumentException("other") with scala.util.control.NoStackTrace

  private def failureOf(task: Task[Int]): Cause[Throwable] =
    effect.run(task.sandbox.either) match {
      case Right(Left(cause)) => cause
      case result             => fail(s"Expected the native cause, got $result")
    }

  private def tasks: List[(String, Task[Int])] = List(
    "fail"    -> effect.fail(thrown),
    "map"     -> effect.map(effect.unit)(_ => throw thrown),
    "flatMap" -> effect.flatMap(effect.unit)(_ => throw thrown)
  )

  "recover and recoverF" should "see an exception that is thrown inside map or flatMap" in {
    for ((name, task) <- tasks) withClue(s"$name: ") {
      assert(effect.run(effect.recover(task) { case error if error eq thrown => 7 }) == Right(7))
      assert(effect.run(effect.recoverF(task) { case error if error eq thrown => effect.pure(7) }) == Right(7))
    }
  }

  it should "leave an exception alone that the handler does not name" in {
    for ((name, task) <- tasks) withClue(s"$name: ") {
      assert(effect.run(effect.recover(task) { case _: IllegalArgumentException => 7 }) == Left(thrown))
    }
  }

  it should "offer the typed failure first and preserve the whole cause if unmatched" in {
    val task = effect.fail[Int](thrown).ensuring(ZIO.die(other))
    assert(effect.run(effect.recover(task) { case error if error eq thrown => 7 }) == Right(7))
    val unmatched = effect.recoverF(task) { case error if error eq other => effect.pure(7) }
    val cause = failureOf(unmatched)
    assert(cause.failureOption.contains(thrown))
    assert(cause.dieOption.contains(other))
  }

  it should "preserve an empty cause without inventing an interruption" in {
    val task = effect.fail[Int](thrown).mapErrorCause(_ => Cause.empty)
    val result = effect.recover(task) { case _ => 7 }
    assert(failureOf(result).isEmpty)
  }

  it should "call a handler once if it fails itself" in {
    for {
      (name, task)   <- tasks
      (how, handler) <- List[(String, () => Task[Int])](
                          "throws"        -> (() => throw other),
                          "fails"         -> (() => effect.fail(other)),
                          "throws in map" -> (() => effect.map(effect.unit)(_ => throw other))
                        )
    } withClue(s"$name, the handler $how: ") {
      val calls = new AtomicInteger
      val result = effect.run(effect.recoverF(task) { case _ => calls.incrementAndGet(); handler() })
      assert(result == Left(other))
      assert(calls.get() == 1)
    }
  }

  it should "recover self-interruption and joining an interrupted fiber" in {
    val joined: Task[Int] = ZIO.never.forkDaemon.flatMap(fiber => fiber.interrupt *> fiber.join)
    for (task <- List(joined, ZIO.interrupt)) {
      assert(effect.run(effect.recover(task) { case _: CancellationException => 7 }) == Right(7))
      assert(effect.run(effect.recoverF(task) { case _: CancellationException => effect.pure(7) }) == Right(7))
      val unmatched = effect.recover(task) { case _: IllegalArgumentException => 7 }
      assert(failureOf(unmatched).interruptors.nonEmpty)
    }
  }

  it should "propagate external interruption even if a finalizer dies under a mask" in {
    val calls = new AtomicInteger
    def handled(task: Task[Unit]): Task[Unit] =
      effect.recover[Unit, Unit](task) { case _ => calls.incrementAndGet(); () }
    def interrupt(build: Task[Unit] => Task[Unit]): Cause[Throwable] = {
      val waiting = Promise[Unit]()
      val task    = build(effect.flatMap(effect.delay(waiting.success(())))(_ => ZIO.never))
      val fiber   = effect.run(task.forkDaemon).fold(throw _, identity)
      Await.result(waiting.future, 5.seconds)
      Await.result(effect.toFuture(fiber.interrupt), 5.seconds) match {
        case Exit.Failure(cause) =>
          assert(cause.interruptors.nonEmpty)
          assert(calls.get() == 0)
          cause
        case Exit.Success(_) => fail("The interrupted caller succeeded")
      }
    }
    assert(interrupt(handled).dieOption.isEmpty)
    assert(interrupt(task => ZIO.uninterruptibleMask(restore => handled(restore(task)))).dieOption.isEmpty)
    val mixed = interrupt(task => ZIO.uninterruptibleMask { restore =>
      handled(restore(task).ensuring(ZIO.die(other)))
    })
    assert(mixed.dieOption.contains(other))
  }

  "run and runAsync" should "give the original error" in {
    for ((name, task) <- tasks) withClue(s"$name: ") {
      val answer = Promise[Either[Throwable, Int]]()
      effect.runAsync(task)(result => { answer.success(result); () })
      assert(Await.result(answer.future, 5.seconds) == Left(thrown))
      assert(effect.run(task) == Left(thrown))
    }
  }

  "AsyncTable.getFill" should "publish a factory defect or self-interruption to later readers" in {
    for (factory <- List[Task[Int]](effect.map(effect.unit)(_ => throw thrown), ZIO.interrupt)) {
      val table = AsyncTable.unsafeCreateEmpty[Task, String, Int]
      def read(fill: Task[Int]) = Await.result(effect.toFuture(table.getFill("key")(fill)).failed, 5.seconds)
      val first = read(factory)
      assert((first eq thrown) || first.isInstanceOf[CancellationException])
      assert(read(effect.pure(7)) eq first)
    }
  }
}
