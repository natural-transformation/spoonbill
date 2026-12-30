package spoonbill.cats

import _root_.cats.effect.{IO, Outcome}
import spoonbill.effect.Effect
import spoonbill.effect.scoped.{StreamBackend, StreamCanceled, TaskExit}

private[spoonbill] object Ce3StreamBackend {
  def apply(selected: Effect[IO]): StreamBackend[IO] = new StreamBackend[IO](selected) {
    private def observe(exited: TaskExit => Unit)(outcome: Outcome[IO, Throwable, Unit]): IO[Unit] =
      IO(exited(outcome match {
        case Outcome.Succeeded(_)               => TaskExit.Completed
        case Outcome.Errored(_: StreamCanceled) => TaskExit.Canceled
        case Outcome.Errored(e)                 => TaskExit.Failed(e)
        case Outcome.Canceled()                 => TaskExit.Canceled
      }))

    def run[A](task: => IO[Unit], answer: => IO[A])(exited: TaskExit => Unit): IO[A] =
      IO.uncancelable { poll =>
        IO.deferred[Unit].flatMap { armed =>
          // A fiber canceled before its first instruction might never install
          // its observer. Only expose cancellation after registration.
          val worker = IO.uncancelable { restore =>
            (armed.complete(()) *> restore(IO.defer(task))).guaranteeCase(observe(exited))
          }
          worker.attempt.start.onError { case e => IO(exited(TaskExit.Rejected(e))) }.flatMap { fiber =>
            // The scope waits for the exit signal independently of this answer.
            armed.get *> poll(IO.defer(answer)).guarantee(fiber.cancel.start.void)
          }
        }
      }

    // A child fiber would inherit IOLocals but lose the step's changes.
    def inline[A](task: => IO[Unit], answer: => IO[A])(exited: TaskExit => Unit): IO[A] =
      IO.uncancelable { restore =>
        restore(IO.defer(task)).guaranteeCase(observe(exited)).attempt *> restore(IO.defer(answer))
      }

    def observeFailure[A](task: IO[A])(record: Throwable => Unit): IO[A] =
      task.onError { case error => IO(record(error)) }

    def handoff[A](create: => IO[A])(commit: A => Unit, rollback: A => IO[Unit]): IO[Unit] =
      IO.uncancelable { _ =>
        // The creator keeps its own cancellation semantics. Carry failure
        // as a value so an exit before the join cannot also report it as
        // unhandled. The masked parent owns the result and any late handle.
        val created = IO.defer(create).attempt.start.flatMap(_.joinWith(IO.raiseError(new StreamCanceled)))
        created.flatMap(IO.fromEither).flatMap { value =>
          IO(commit(value)).onError { case primary =>
            IO.defer(rollback(value)).handleErrorWith { other =>
              IO(if (other ne primary) primary.addSuppressed(other))
            }
          }
        }
      }
  }
}
