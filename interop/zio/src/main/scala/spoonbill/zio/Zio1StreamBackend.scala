package spoonbill.zio

import _root_.zio.{Cause, Exit, RIO, UIO, ZIO, ZScope}
import spoonbill.effect.Effect
import spoonbill.effect.scoped.{StreamBackend, StreamCanceled, TaskExit}

private[spoonbill] object Zio1StreamBackend {
  /** The worker normally returns its task's Exit as data. The worker itself
    * can also die before returning it. Register at the fiber boundary so
    * either exit settles the work ticket exactly once, including a worker
    * that already finished before we registered.
    */
  private[zio] def watch(scope: ZScope[Exit[Nothing, Exit[Throwable, Unit]]])(
    notifyExit: Exit[Throwable, Unit] => Unit
  ): UIO[Unit] = {
    def notify(exit: Exit[Nothing, Exit[Throwable, Unit]]) = UIO(notifyExit(exit.flatten))
    scope.ensure(notify).flatMap {
      case Left(done) => notify(done)
      case Right(_)   => ZIO.unit
    }
  }

  def apply[R](selected: Effect[RIO[R, *]]): StreamBackend[RIO[R, *]] = new StreamBackend[RIO[R, *]](selected) {
    // Keep creation, worker exit and rollback on the same error even when
    // a failed parallel step also interrupts a sibling.
    private def failure(cause: Cause[Throwable]): Option[Throwable] =
      ZioFailure.primary(cause)(identity)

    private def result(exit: Exit[Throwable, Unit]): TaskExit = exit match {
      case Exit.Success(_)                      => TaskExit.Completed
      case Exit.Failure(c) if c.interruptedOnly => TaskExit.Canceled
      case Exit.Failure(c) => failure(c).getOrElse(c.squash) match {
        case _: StreamCanceled => TaskExit.Canceled
        case error             => TaskExit.Failed(error)
      }
    }

    def run[A](task: => RIO[R, Unit], answer: => RIO[R, A])(exited: TaskExit => Unit): RIO[R, A] =
      ZIO.uninterruptibleMask { restore =>
        // A mask on the waiting caller must not prevent the answer from
        // interrupting this independent worker. Keep the observer protected.
        val worker = ZIO.effectSuspend(task).interruptible.run
        worker.forkDaemon.flatMap { fiber =>
          watch(fiber.scope)(e => exited(result(e))) *> restore(ZIO.effectSuspend(answer)).onExit { exit =>
            fiber.interruptFork *> ZIO.when(exit.succeeded)(fiber.inheritRefs)
          }
        }
      }

    def inline[A](task: => RIO[R, Unit], answer: => RIO[R, A])(exited: TaskExit => Unit): RIO[R, A] =
      ZIO.uninterruptibleMask { restore =>
        restore(ZIO.effectSuspend(task)).run.flatMap(e => UIO(exited(result(e)))) *> restore(ZIO.effectSuspend(answer))
      }

    override def observeFailure[A](task: RIO[R, A])(record: Throwable => Unit): RIO[R, A] =
      task.tapCause(cause => UIO(failure(cause).foreach(record)))

    def handoff[A](create: => RIO[R, A])(commit: A => Unit, rollback: A => RIO[R, Unit]): RIO[R, Unit] =
      ZIO.uninterruptible {
        // Keep the join and deposit protected while the creator can still
        // use an interruptible wait or a timeout of its own. Carry its Exit
        // to the owner so a defect cannot also escape as a daemon report.
        val created = ZIO.effectSuspend(create).interruptible.run.forkDaemon.flatMap(_.join)
        created.flatMap(exit => ZIO.done(exit)).flatMap { value =>
          ZIO.effect(commit(value)).catchAll { primary =>
            ZIO.effectSuspend(rollback(value)).run.flatMap {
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
