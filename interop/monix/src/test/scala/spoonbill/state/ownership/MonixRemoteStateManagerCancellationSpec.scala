package spoonbill.state.ownership

import monix.eval.Task
import monix.execution.Scheduler
import scala.concurrent.ExecutionContext
import spoonbill.effect.Effect
import spoonbill.monix.MonixTaskEffect

final class MonixRemoteStateManagerCancellationSpec extends RemoteStateManagerCancellationChecks[Task] {
  private given Scheduler = Scheduler(ExecutionContext.parasitic)
  protected given effect: Effect[Task] = new MonixTaskEffect()
  protected def start(write: Task[Unit]): Task[Task[Unit]] = write.start.map(_.cancel)
}
