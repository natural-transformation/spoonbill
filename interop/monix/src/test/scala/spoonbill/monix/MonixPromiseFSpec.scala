package spoonbill.monix

import _root_.monix.eval.Task
import _root_.monix.execution.Scheduler.Implicits.global
import scala.concurrent.Promise
import spoonbill.effect.{AsyncTable, EarlyReplyContract, Effect}

final class MonixPromiseFSpec extends EarlyReplyContract[Task](monixTaskEffect) {
  protected def launch(task: Task[Int]): () => Unit = {
    val running = task.executeAsync.runToFuture
    () => running.cancel()
  }

  for (remove <- List(false, true)) {
    val operation = if (remove) "remove" else "put"
    s"AsyncTable.$operation can deliver its first reply after the fill has failed" in {
      val entered, release, published = Promise[Unit]()
      val sending = Promise[Boolean]()
      val factory = Promise[Int]()
      val failure = new IllegalStateException("factory")

      // Pause the publisher after its table update, just before delivery.
      // The factory can then fail registration before this first reply.
      val adapter = new MonixTaskEffect {
        override def promiseF[A](register: Effect.Promise[A] => Task[Unit]): Task[A] =
          super.promiseF(resume => register { answer =>
            sending.success(answer.isLeft)
            await(release.future)
            resume(answer)
          })
      }
      val table = AsyncTable.unsafeCreateEmpty[Task, String, Int](using adapter)
      val owner = adapter.toFuture(table.getFill("key") {
        entered.success(())
        Task.fromFuture(factory.future)
      })
      await(entered.future)
      val change = if (remove) table.remove("key") else table.put("key", 7)
      val sender = new Thread(() => adapter.runAsync(change)(r => { published.complete(r.toTry); () }))
      sender.start()
      try {
        assert(await(sending.future) == remove)
        factory.failure(failure)
        assert(await(owner.failed) eq failure)
      } finally {
        release.success(())
        sender.join(5000)
      }
      await(published.future)
      assert(!sender.isAlive)
      assert(await(adapter.toFuture(table.getImmediately("key"))) == Option.unless(remove)(7))
    }
  }
}
