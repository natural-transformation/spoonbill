package spoonbill.effect.scoped

import scala.concurrent.Future
import spoonbill.effect.Effect

object TheTurns extends Turns[Future]("Future") {
  lazy val backend = new FutureStreamBackend(Effect.futureEffect)
  def start(program: => Future[Unit]): Future[Unit] = f.fork(f.delayAsync(program))(executor)
}
