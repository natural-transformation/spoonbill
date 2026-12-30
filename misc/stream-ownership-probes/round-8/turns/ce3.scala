package spoonbill.effect.scoped

import cats.effect.IO
import cats.effect.unsafe.{IORuntime, IORuntimeConfig}
import cats.syntax.all.*
import java.util.concurrent.atomic.AtomicBoolean
import scala.concurrent.Future
import spoonbill.cats.{Ce3StreamBackend, IO3Effect}

object TheTurns extends Turns[IO]("CE3") {
  private lazy val runtime = IORuntime(executor, executor, IORuntime.global.scheduler, () => (), IORuntimeConfig())
  lazy val backend = Ce3StreamBackend(new IO3Effect(runtime))
  def start(program: => IO[Unit]): Future[Unit] = IO.defer(program).unsafeToFuture()(runtime)
}

object TheBusyPage extends BusyPage[IO]("CE3") {
  lazy val backend = Ce3StreamBackend(spoonbill.cats.withDefaultRuntime)
  def launch(n: Int, stop: AtomicBoolean, work: () => Unit): Unit = {
    def loop: IO[Unit] = IO.defer(if (stop.get()) IO.unit else IO(work()) *> IO.cede *> loop)
    (1 to n).toList.traverse_(_ => loop.start).unsafeRunSync()(IORuntime.global)
  }
}
