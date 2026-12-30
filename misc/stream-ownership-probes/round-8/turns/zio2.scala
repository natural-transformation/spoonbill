package spoonbill.effect.scoped

import java.util.concurrent.atomic.AtomicBoolean
import scala.concurrent.Future
import spoonbill.zio.{Zio2StreamBackend, taskEffectInstance}
import zio.{Executor, Runtime, Task, Unsafe, ZIO}

object TheTurns extends Turns[Task]("ZIO 2") {
  private lazy val runtime = Unsafe.unsafe { implicit u =>
    Runtime.unsafe.fromLayer(Runtime.setExecutor(Executor.fromExecutionContext(executor)))
  }
  lazy val backend = Zio2StreamBackend[Any](taskEffectInstance(runtime))
  def start(program: => Task[Unit]): Future[Unit] =
    Unsafe.unsafe { implicit u => runtime.unsafe.runToFuture(ZIO.suspend(program)) }
}

object TheBusyPage extends BusyPage[Task]("ZIO 2") {
  private val runtime = Runtime.default
  lazy val backend = Zio2StreamBackend[Any](taskEffectInstance(runtime))
  def launch(n: Int, stop: AtomicBoolean, work: () => Unit): Unit = {
    def loop: Task[Unit] = ZIO.suspendSucceed(if (stop.get()) ZIO.unit else ZIO.succeed(work()) *> ZIO.yieldNow *> loop)
    Unsafe.unsafe { implicit u =>
      runtime.unsafe.run(ZIO.foreachDiscard((1 to n).toList)(_ => loop.forkDaemon)).getOrThrowFiberFailure()
    }
  }
}
