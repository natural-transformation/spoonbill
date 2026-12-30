package spoonbill.effect.scoped

import scala.concurrent.{ExecutionContext, Future}
import spoonbill.effect.Effect

private[scoped] final class FutureStreamBackend(selected: Effect[Future]) extends StreamBackend[Future](selected) {
  // Match the built-in delay's failure normalization, including a synchronous
  // InterruptedException. An instrumented delay could skip mandatory cleanup.
  private def invoke[A](task: => Future[A]): Future[A] =
    try task
    catch { case error: Throwable => Future.failed(error) }

  def run[A](task: => Future[Unit], answer: => Future[A])(exited: TaskExit => Unit): Future[A] = {
    effect.runAsync(invoke(task)) {
      case Right(_)                => exited(TaskExit.Completed)
      case Left(_: StreamCanceled) => exited(TaskExit.Canceled)
      case Left(error)             => exited(TaskExit.Failed(error))
    }
    answer
  }

  def inline[A](task: => Future[Unit], answer: => Future[A])(exited: TaskExit => Unit): Future[A] =
    run(task, answer)(exited)

  def observeFailure[A](task: Future[A])(record: Throwable => Unit): Future[A] =
    task.andThen { case scala.util.Failure(error) => record(error) }(ExecutionContext.parasitic)

  def handoff[A](create: => Future[A])(commit: A => Unit, rollback: A => Future[Unit]): Future[Unit] =
    // No application continuation hook may intercept an already created
    // value before the protected transfer. Observe the Future directly.
    invoke(create).flatMap { handle =>
      try {
        commit(handle)
        Future.unit
      } catch {
        case primary: Throwable =>
          invoke(rollback(handle)).transformWith { cleanup =>
            cleanup.failed.foreach { e => if (e ne primary) primary.addSuppressed(e) }
            Future.failed(primary)
          }(ExecutionContext.parasitic)
      }
    }(ExecutionContext.parasitic)
}
