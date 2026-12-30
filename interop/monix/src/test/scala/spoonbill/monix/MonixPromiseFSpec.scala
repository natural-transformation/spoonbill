package spoonbill.monix

import _root_.monix.eval.Task
import _root_.monix.execution.Scheduler.Implicits.global
import spoonbill.effect.EarlyReplyContract

final class MonixPromiseFSpec extends EarlyReplyContract[Task](monixTaskEffect) {
  protected def launch(task: Task[Int]): () => Unit = {
    val running = task.executeAsync.runToFuture
    () => running.cancel()
  }
}
