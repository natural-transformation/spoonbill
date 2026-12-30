package spoonbill.effect

import java.util.concurrent.{CountDownLatch, TimeUnit}
import org.scalatest.freespec.AnyFreeSpec
import scala.concurrent.{Await, ExecutionContext, Future, Promise}
import scala.concurrent.duration.*

/** The effect owns registration. The application supplies the answer. */
abstract class RegistrationContract[F[_]](effect: Effect[F]) extends AnyFreeSpec {
  protected final def await[A](value: Future[A]): A = Await.result(value, 5.seconds)
  protected def blockingCheck(body: => Unit): F[Unit]

  "Effectful callback registration" - {
    for (throws <- List(false, true)) {
      s"returns the original failure before a reply (throws=$throws)" in {
        val failure = new IllegalStateException("registration")
        val task = effect.promiseF[Int] { _ =>
          if (throws) throw failure else effect.fail(failure)
        }
        assert(await(effect.toFuture(task).failed) eq failure)
        val recovered = effect.recover(task) { case error if error eq failure => 7 }
        assert(await(effect.toFuture(recovered)) == 7)
      }
    }

    "lets the sender answer after registration has failed" in {
      val failure = new IllegalStateException("registration")
      val late = Promise[Effect.Promise[Int]]()
      val task = effect.promiseF[Int] { resume =>
        late.success(resume)
        effect.fail(failure)
      }
      val result = effect.toFuture(task)
      assert(await(result.failed) eq failure)
      await(late.future)(Right(7))
      assert(await(result.failed) eq failure)
    }

    "allows a deadline to answer while the check started by runAsync is blocked" in {
      val checking = Promise[Effect.Promise[Int]]()
      val release = new CountDownLatch(1)
      val answer = Promise[Int]()
      val done = Promise[Unit]()
      // SessionsService.required starts the check during registration. CE2
      // and Monix can run it inline, so keep the deadline on its own thread.
      val task = effect.promiseF[Int] { resume =>
        val check = blockingCheck {
          checking.success(resume)
          assert(release.await(10, TimeUnit.SECONDS))
        }
        effect.delay(effect.runAsync(check)(exit => { done.complete(exit.toTry); () }))
      }
      val caller = new Thread(() => effect.runAsync(task)(exit => { answer.complete(exit.toTry); () }))
      caller.start()
      try {
        await(checking.future)(Right(7))
        assert(await(answer.future) == 7)
      } finally {
        release.countDown()
        caller.join(5000)
      }
      await(done.future)
      assert(!caller.isAlive)
    }
  }
}

/** CE2 and Monix let a wait end independently of registration. */
abstract class EarlyReplyContract[F[_]](effect: Effect[F]) extends RegistrationContract[F](effect) {
  protected def launch(task: F[Int]): () => Unit
  // Exercise an inline check on the dedicated caller thread.
  protected final def blockingCheck(body: => Unit): F[Unit] = effect.delay(body)
  private given Effect[F] = effect

  "A registration that outlives its caller" - {
    "finishes filling the key for waiting and later readers after cancellation" in {
      val table = AsyncTable.unsafeCreateEmpty[F, String, Int]
      val entered, gate = Promise[Unit]()
      val fill = table.getFill("key") {
        effect.promise[Int] { resume =>
          gate.future.foreach(_ => resume(Right(7)))(ExecutionContext.parasitic)
          entered.success(())
          ()
        }
      }
      val cancel = launch(fill)
      val other = try {
        await(entered.future)
        cancel()
        effect.toFuture(table.getFill("key")(effect.pure(0)))
      } finally gate.success(())
      assert(await(other) == 7)
      assert(await(effect.toFuture(table.get("key"))) == 7)
    }

    "can return an early reply and still finish the remaining work" in {
      val gate, finished = Promise[Unit]()
      val task = effect.promiseF[Int] { resume =>
        resume(Right(7))
        val wait = effect.promise[Unit] { ready =>
          gate.future.foreach(_ => ready(Right(())))(ExecutionContext.parasitic)
        }
        effect.map(wait)(_ => { finished.success(()); () })
      }
      try assert(await(effect.toFuture(task)) == 7)
      finally gate.success(())
      await(finished.future)
    }
  }
}
