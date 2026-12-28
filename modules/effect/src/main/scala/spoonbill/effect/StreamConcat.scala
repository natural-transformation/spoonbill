package spoonbill.effect

import spoonbill.effect.syntax.*
import scala.annotation.tailrec

/** Concatenation is a sequence of inputs, even when built with nested
  * calls to ++. The single consumer chooses its input at execution time.
  */
private[effect] object StreamConcat {
  import StreamConcatMachine.*

  private final class Part[F[_], A](val stream: Stream[F, A]) {
    var state: Input = Input.Open
  }

  private final class Joined[F[_], A](val parts: Vector[Part[F, A]])(using val F: Effect[F]) extends Stream[F, A] {
    private var cursor = 0

    @tailrec private def current(): Option[Part[F, A]] = {
      val part = parts(cursor)
      next(part.state, cursor + 1 < parts.size) match {
        case Step.Read => Some(part)
        case Step.End  => None
        case Step.Advance =>
          cursor += 1
          current()
      }
    }

    def pull(): F[Option[A]] = F.delayAsync {
      lazy val turns = new StreamLoop
      def read(): F[Option[A]] = current() match {
        case None => F.none
        case Some(part) =>
          val item = part.stream.pull()
          item.flatMap {
            case value @ Some(_) => F.pure(value)
            case None =>
              part.state = Input.Ended
              if (cursor + 1 == parts.size) F.none
              else turns.again(item)(read())
          }
      }
      read()
    }

    def cancel(): F[Unit] = F.delayAsync {
      // As for a binary join, construct all cancellations before chaining
      // them. Eager effects start immediately and lazy ones execute in order.
      val releases = parts.map(_.stream.cancel()).iterator
      Stream.foreachPull[F, F[Unit]](F.delay(releases.nextOption()))(identity)
    }
  }

  // The left side supplies the effect. Keep a right join with different
  // effect semantics intact so its instance still controls its operations.
  def apply[F[_], A](left: Stream[F, A], right: Stream[F, A])(using effect: Effect[F]): Stream[F, A] =
    (left, right) match {
      case (a: Joined[F, A], b: Joined[F, A]) if b.F eq effect => new Joined(a.parts ++ b.parts)
      case (a: Joined[F, A], _) => new Joined(a.parts :+ new Part(right))
      case (_, b: Joined[F, A]) if b.F eq effect => new Joined(new Part(left) +: b.parts)
      case _ => new Joined(Vector(new Part(left), new Part(right)))
    }
}
