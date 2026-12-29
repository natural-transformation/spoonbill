package spoonbill.effect.scoped

import scala.concurrent.{ExecutionContext, Future}
import scala.util.Try
import spoonbill.effect.Effect

private[scoped] final class FutureStreamBackend(selected: Effect[Future]) extends StreamBackend[Future](selected) {
  def run[A](task: => Future[Unit], answer: => Future[A])(exited: TaskExit => Unit): Future[A] = {
    effect.runAsync(effect.delayAsync(task)) {
      case Right(_)                => exited(TaskExit.Completed)
      case Left(_: StreamCanceled) => exited(TaskExit.Canceled)
      case Left(error)             => exited(TaskExit.Failed(error))
    }
    answer
  }

  def inline[A](task: => Future[Unit], answer: => Future[A])(exited: TaskExit => Unit): Future[A] =
    run(task, answer)(exited)

  def handoff[A](create: => Future[A])(commit: A => Unit, rollback: A => Future[Unit]): Future[Unit] =
    // No application continuation hook may intercept an already created
    // value before the protected transfer. Observe the Future directly.
    Try(create).fold(Future.failed, identity).flatMap { handle =>
      Try(commit(handle)).fold(
        primary => Try(rollback(handle)).fold(Future.failed, identity).transformWith { cleanup =>
          cleanup.failed.foreach { e => if (e ne primary) primary.addSuppressed(e) }
          Future.failed(primary)
        }(ExecutionContext.parasitic),
        _ => Future.unit
      )
    }(ExecutionContext.parasitic)
}
