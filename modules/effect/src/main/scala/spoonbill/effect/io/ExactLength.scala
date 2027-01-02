package spoonbill.effect.io

import java.io.IOException
import java.util.concurrent.CancellationException
import spoonbill.data.BytesLike
import spoonbill.effect.{Effect, StateCell, Stream, StreamLoop, StreamOperation}
import spoonbill.effect.syntax.*

/** A positive byte count is a promise about the whole source. Releasing
  * the last piece before EOF would make a later error or surplus invisible
  * to a receiver that stops at the declared length.
  *
  * Shared by the HTTP hosts. The consumer owns cancellation after an error.
  * EOF releases the source even when it arrived too early. The caller must
  * serialize pulls, as for the underlying stream. Cancellation may race one.
  */
private[spoonbill] object ExactLength {
  enum Position[+A] {
    case Reading(left: Long)
    case Checking(last: A)
  }
  enum Step[+A] {
    case Emit(value: A, left: Long)
    case Hold(value: A)
    case Complete(last: A)
    case Skip, Short, Surplus
  }

  /** See SpoonbillCore.Commitment.fixed. A failed pull is never an EOF.
    * Keep each payload with its instruction. The verifier only counts bytes.
    */
  def fixed[A](position: Position[A], value: Option[A])(size: A => Long): Step[A] = value match {
    case None => position match {
      case Position.Reading(_) => Step.Short
      case Position.Checking(last) => Step.Complete(last)
    }
    case Some(piece) =>
      val n = size(piece)
      require(n >= 0L, "Invalid piece size")
      if (n == 0L) Step.Skip
      else position match {
        case Position.Checking(_) => Step.Surplus
        case Position.Reading(left) =>
          if (n < left) Step.Emit(piece, left - n)
          else if (n == left) Step.Hold(piece)
          else Step.Surplus
      }
  }

  private enum Cursor[+A] {
    case Active(position: Position[A])
    case Failed(error: Throwable)
    // Early EOF exhausts the source, but the length failure must replay.
    case Short(error: Throwable)
    case Ended, Canceled
  }

  def apply[F[_], B](
    source: Stream[F, B],
    length: Long,
    short: => Throwable = new IOException("Response ended before Content-Length"),
    surplus: => Throwable = new IOException("Response exceeds Content-Length")
  )(using effect: Effect[F], bytes: BytesLike[B]): Stream[F, B] = {
    require(length > 0, "Expected a positive length")
    // Once offered to a writer, this cursor owns the last piece and the
    // release claim. A built-in Future hook cannot interrupt either.
    def checked(using F: Effect[F]): Stream[F, B] = new Stream[F, B] {
      private val cursor = new StateCell[Cursor[B]](Cursor.Active(Position.Reading(length)))

      private def canceled: F[Option[B]] = F.fail(new CancellationException("Byte transfer canceled"))

      def pull(): F[Option[B]] = F.delayAsync(read(new StreamLoop))

      private def read(loop: => StreamLoop): F[Option[B]] = cursor.get match {
        case Cursor.Ended => F.none
        case Cursor.Canceled => canceled
        case Cursor.Failed(error) => F.fail(error)
        case Cursor.Short(error) => F.fail(error)
        case Cursor.Active(position) =>
          val pending = F.delayAsync(StreamOperation.protect(source.pull()))
          pending.map(value => Right(value): Either[Throwable, Option[B]]).recover {
            case error => Left(error)
          }.flatMap { result =>
            def choose(next: Cursor[B])(deliver: => F[Option[B]]): F[Option[B]] = {
              val won = cursor.modify {
                case Cursor.Active(_) => (next, true)
                case stopped => (stopped, false)
              }
              if (won) deliver else canceled
            }
            def again(next: Position[B]) = choose(Cursor.Active(next)) {
              val turns = loop
              turns.again(pending)(read(turns))
            }
            result match {
              case Left(error) => choose(Cursor.Failed(error))(F.fail(error))
              case Right(value) => fixed(position, value)(bytes.length) match {
                case Step.Emit(piece, left) => choose(Cursor.Active(Position.Reading(left)))(F.pure(Some(piece)))
                // A source can reuse its buffer on its next pull.
                case Step.Hold(piece) => again(Position.Checking(bytes.copyFromArray(bytes.asArray(piece))))
                case Step.Skip => again(position)
                case Step.Complete(last) => choose(Cursor.Ended)(F.pure(Some(last)))
                case Step.Short =>
                  val error = short
                  choose(Cursor.Short(error))(F.fail(error))
                case Step.Surplus =>
                  val error = surplus
                  choose(Cursor.Failed(error))(F.fail(error))
              }
            }
          }
      }

      def cancel(): F[Unit] = F.uncancelable {
        F.delayAsync {
          val release = cursor.modify {
            case Cursor.Active(_) | Cursor.Failed(_) => (Cursor.Canceled, true)
            case done => (done, false)
          }
          if (release) StreamOperation.protect(source.cancel()) else F.unit
        }
      }
    }
    checked(using Effect.bookkeeping(effect))
  }
}
