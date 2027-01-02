package spoonbill.monix

import _root_.monix.eval.Task
import _root_.monix.execution.Scheduler.Implicits.global
import spoonbill.effect.AcquisitionContract

final class MonixAcquisitionSpec extends AcquisitionContract[Task](monixTaskEffect) {
  cancellable { task =>
    val running = task.executeAsync.runToFuture
    () => running.cancel()
  }
}
