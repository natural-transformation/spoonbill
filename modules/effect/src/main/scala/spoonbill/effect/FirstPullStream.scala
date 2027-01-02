package spoonbill.effect

import java.util.concurrent.CancellationException
import scala.concurrent.{ExecutionContext, Promise}

/** Interpret the decision after the cell commits. The wakeups carry no
  * result. A live caller retries against the cell, so an interrupted
  * observer cannot receive a late error from a failed release.
  */
private[effect] final class FirstPullStream[F[_], A](make: () => F[Stream[F, A]])(using effect: Effect[F])
    extends Stream[F, A] {
  import AcquisitionMachine.*, Command.*, Event.*

  private type Source = Stream[F, A]
  private type Recipe = () => F[Source]
  private type Decision = Command[Recipe, Source]

  private val book = Effect.bookkeeping(effect)
  private val owner = new StateCell[State[Recipe, Source]](State.Idle(make))
  private val opened, released = Promise[Unit]()

  private def send(event: Event[Source]): Decision = owner.modify(step(_, event))

  private def await(signal: Promise[Unit]): F[Unit] =
    book.promise(resume => signal.future.foreach(_ => resume(Right(())))(ExecutionContext.parasitic))

  // Catch errors supplied as values regardless of their type. Guard throws
  // where custom code constructs the effect as well as inside IO workers.
  private def attempt[T](operation: => F[T]): F[Either[Throwable, T]] =
    book.recover(book.map(book.delayAsync(StreamOperation.protect(operation))) { value =>
      Right(value): Either[Throwable, T]
    }) { case cause => Left(cause) }

  private def finish(failure: ReleaseFailure): F[Unit] = book.delay {
    if (send(Released(failure)) == Notify) released.success(())
    ()
  }

  private def release(source: Source): F[ReleaseFailure] =
    book.guarantee {
      book.flatMap(attempt(source.cancel())) { result =>
        val failure = result.swap.toOption
        book.map(finish(failure))(_ => failure)
      }
    }(finish(Some(new IllegalStateException("Stream release did not settle"))))

  private def refuse(error: Throwable): Decision = {
    val cause = error match {
      case existing: StreamOpeningException => existing
      case other                            => new StreamOpeningException(other)
    }
    val decision = send(Refused(cause))
    decision match {
      case Fail(_) =>
        opened.trySuccess(())
        released.success(())
      case _ => ()
    }
    decision
  }

  // The finalizers are inside the mask. CE2 and Monix can run an outer
  // finalizer while the protected work continues. On a native exit that
  // bypasses recovery the cell still owes an answer to every observer.
  private def start(create: Recipe): F[Decision] =
    book.guarantee {
      book.flatMap(attempt(create())) {
        case Left(cause) => book.pure(refuse(cause))
        case Right(null) => book.pure(refuse(new NullPointerException("Stream factory returned null")))
        case Right(source) =>
          val decision = send(Acquired(source))
          opened.trySuccess(())
          decision match {
            case Release(in) => book.map(release(in))(_ => Cancelled: Decision)
            case other       => book.pure(other)
          }
      }
    }(book.delay {
      refuse(new IllegalStateException("Stream opening did not settle"))
      ()
    })

  private def cancelled: F[Option[A]] = book.fail(new CancellationException("Stream cancelled"))

  def pull(): F[Option[A]] = book.flatMap(book.uncancelable(book.delayAsync {
    send(Pull) match {
      case Start(create) => start(create)
      case other         => book.pure(other)
    }
  })) {
    case Read(source) =>
      book.flatMap(attempt(source.pull())) { result =>
        if (send(ReadFinished) == Deliver) result.fold(book.fail, book.pure)
        else cancelled
      }
    case WaitForOpen => book.flatMap(await(opened))(_ => pull())
    case Cancelled   => cancelled
    case Fail(cause) => book.fail(cause)
    case _           => book.fail(new AssertionError("Unexpected acquisition decision on pull"))
  }

  def cancel(): F[Unit] = book.flatMap(book.uncancelable(book.delayAsync {
    send(Cancel) match {
      case Release(in) => book.map(release(in))(failure => Reply(failure): Decision)
      case WaitForClose =>
        // A pending reader can already observe cancellation, even when
        // the opener and the callers waiting on cleanup are still blocked.
        opened.trySuccess(())
        book.pure(WaitForClose: Decision)
      case other => book.pure(other)
    }
  })) {
    case Reply(failure) => failure.fold(book.unit)(book.fail[Unit])
    case WaitForClose   => book.flatMap(await(released))(_ => cancel())
    case _              => book.fail(new AssertionError("Unexpected acquisition decision on cancel"))
  }
}
