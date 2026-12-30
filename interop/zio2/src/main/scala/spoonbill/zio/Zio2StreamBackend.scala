package spoonbill.zio

import _root_.zio.{Cause, Exit, RIO, ZIO}
import spoonbill.effect.Effect
import spoonbill.effect.scoped.{StreamBackend, StreamCanceled, TaskExit}

private[spoonbill] object Zio2StreamBackend {
  def apply[R](selected: Effect[RIO[R, *]]): StreamBackend[RIO[R, *]] = new StreamBackend[RIO[R, *]](selected) {
    // Keep creation, worker exit and rollback on the same error even when
    // a failed parallel step also interrupts a sibling.
    private def failure(cause: Cause[Throwable]): Option[Throwable] =
      ZioFailure.primary(cause)(identity)

    private def result(exit: Exit[Throwable, Unit]): TaskExit = exit match {
      case Exit.Success(_)                        => TaskExit.Completed
      case Exit.Failure(c) if c.isInterruptedOnly => TaskExit.Canceled
      case Exit.Failure(c) => failure(c).getOrElse(c.squash) match {
        case _: StreamCanceled => TaskExit.Canceled
        case error             => TaskExit.Failed(error)
      }
    }

    def run[A](task: => RIO[R, Unit], answer: => RIO[R, A])(exited: TaskExit => Unit): RIO[R, A] =
      ZIO.uninterruptibleMask { restore =>
        // A mask on the waiting caller must not prevent the answer from
        // interrupting this independent worker. Keep the observer protected.
        val worker = ZIO.suspend(task).interruptible.exit.flatMap(e => ZIO.succeed(exited(result(e))))
        worker.forkDaemon.flatMap { fiber =>
          restore(ZIO.suspend(answer)).onExit { exit =>
            fiber.interruptFork *> ZIO.when(exit.isSuccess)(fiber.inheritAll)
          }
        }
      }

    def inline[A](task: => RIO[R, Unit], answer: => RIO[R, A])(exited: TaskExit => Unit): RIO[R, A] =
      ZIO.uninterruptibleMask { restore =>
        restore(ZIO.suspend(task)).exit.flatMap(e => ZIO.succeed(exited(result(e)))) *> restore(ZIO.suspend(answer))
      }

    override def observeFailure[A](task: RIO[R, A])(record: Throwable => Unit): RIO[R, A] =
      task.tapErrorCause(cause => ZIO.succeed(failure(cause).foreach(record)))

    def handoff[A](create: => RIO[R, A])(commit: A => Unit, rollback: A => RIO[R, Unit]): RIO[R, Unit] =
      ZIO.uninterruptible {
        // A supervised child could be interrupted with its caller. Join the
        // independent creator here while preserving timeouts inside create.
        ZIO.suspend(create).interruptible.forkDaemon.flatMap(_.join).flatMap { value =>
          ZIO.attempt(commit(value)).catchAll { primary =>
            ZIO.suspend(rollback(value)).exit.flatMap {
              case Exit.Success(_) => ZIO.fail(primary)
              case Exit.Failure(cause) =>
                val other = failure(cause).getOrElse(cause.squash)
                if (other ne primary) primary.addSuppressed(other)
                ZIO.fail(primary)
            }
          }
        }
      }
  }
}
