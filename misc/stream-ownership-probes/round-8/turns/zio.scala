package spoonbill.effect.scoped

import java.util.concurrent.atomic.AtomicBoolean
import scala.concurrent.Future
import spoonbill.zio.{Zio1StreamBackend, taskEffectInstance}
import zio.{Runtime, Task, ZIO}
import zio.internal.Executor

object TheTurns extends Turns[Task]("ZIO 1") {
  private lazy val runtime = Runtime.default.withExecutor(Executor.fromExecutionContext(2048)(executor))
  lazy val backend = Zio1StreamBackend[Any](taskEffectInstance(runtime))
  def start(program: => Task[Unit]): Future[Unit] = runtime.unsafeRunToFuture(ZIO.effectSuspend(program))
}

object TheBusyPage extends BusyPage[Task]("ZIO 1") {
  private val runtime = Runtime.default
  lazy val backend = Zio1StreamBackend[Any](taskEffectInstance(runtime))
  def launch(n: Int, stop: AtomicBoolean, work: () => Unit): Unit = {
    def loop: Task[Unit] =
      ZIO.effectSuspendTotal(if (stop.get()) ZIO.unit else ZIO.effectTotal(work()) *> ZIO.yieldNow *> loop)
    runtime.unsafeRun(ZIO.foreach_((1 to n).toList)(_ => loop.forkDaemon))
  }
}
