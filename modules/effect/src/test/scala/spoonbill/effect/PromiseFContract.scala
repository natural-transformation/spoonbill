package spoonbill.effect

import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger}
import scala.concurrent.{ExecutionContext, Future, Promise}
import spoonbill.effect.scoped.{StreamBackend, TaskExit}

/** Use the native worker harness for its two separate signals. The controller
  * requests interruption and the worker announces actual exit after finalizers.
  */
abstract class PromiseFContract[F[_]](native: StreamBackend[F]) extends RegistrationContract[F](native.effect) {
  private given f: Effect[F] = native.effect
  // Leave the compute worker available to receive the deadline even on
  // a runtime configured with one processor.
  protected final def blockingCheck(body: => Unit): F[Unit] = f.blocking(body)(ExecutionContext.global)
  private def run[A](task: F[A]): A = await(f.toFuture(task))
  private def until(gate: Promise[Unit]): F[Unit] =
    f.promise(cb => gate.future.onComplete(t => cb(t.toEither))(ExecutionContext.parasitic))

  private def interrupt[A](task: F[A], entered: Promise[Unit]): Future[TaskExit] = {
    val exited = Promise[TaskExit]()
    val controller = native.run(f.map(task)(_ => ()), until(entered))(e => { exited.success(e); () })
    run(controller)
    exited.future
  }

  "promiseF" - {
    "allocates a fresh answer on each execution and keeps the first reply" in {
      val runs = new AtomicInteger
      val task = f.promiseF[Int] { resume =>
        val n = runs.incrementAndGet()
        resume(Right(n))
        f.delay(resume(Right(-1)))
      }
      assert(runs.get() == 0)
      assert(run(task) == 1)
      assert(run(task) == 2)
    }

    "finishes registration before continuing with an early answer" in {
      val replied, gate = Promise[Unit]()
      val finished = new AtomicBoolean
      val task = f.promiseF[Int] { resume =>
        resume(Right(7))
        replied.success(())
        f.map(until(gate))(_ => finished.set(true))
      }
      val result = f.toFuture(f.map(task)(value => (value, finished.get())))
      try {
        await(replied.future)
        assert(!result.isCompleted)
      } finally gate.success(())
      assert(await(result) == (7, true))
    }

    "returns a registration failure even after a reply" in {
      val failure = new IllegalStateException("registration")
      val task = f.promiseF[Int] { resume =>
        resume(Right(7))
        f.fail(failure)
      }
      assert(await(f.toFuture(task).failed) eq failure)
    }

    "defers interruption through registration and permits it while waiting" in {
      val entered, gate = Promise[Unit]()
      val late = Promise[Effect.Promise[Int]]()
      val finished = new AtomicBoolean
      val observed = Promise[Boolean]()
      val task = f.promiseF[Int] { resume =>
        late.success(resume)
        entered.success(())
        f.map(until(gate))(_ => finished.set(true))
      }
      val caller = f.guarantee(task)(f.delay { observed.success(finished.get()); () })
      val exit = try interrupt(caller, entered) finally gate.success(())
      assert(await(exit) == TaskExit.Canceled)
      assert(await(observed.future))
      await(late.future)(Right(1))
    }

    "completes one table fill for waiting and later readers when the owner is interrupted" in {
      val table = run(AsyncTable.empty[F, String, Int])
      val fills = new AtomicInteger
      val entered, gate = Promise[Unit]()
      def get = table.getFill("key") {
        fills.incrementAndGet()
        entered.trySuccess(())
        f.map(until(gate))(_ => 7)
      }
      // Even if publication beats delivery of the interrupt, keep the
      // owner alive until that interrupt is observed.
      val (exit, other) = try {
        val exit = interrupt(f.flatMap(get)(_ => f.never[Unit]), entered)
        (exit, f.toFuture(get))
      } finally gate.success(())
      assert(await(exit) == TaskExit.Canceled)
      assert(await(other) == 7)
      assert(run(get) == 7)
      assert(fills.get() == 1)
    }
  }
}
