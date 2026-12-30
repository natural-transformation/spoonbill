package spoonbill.effect.proposal

import java.nio.file.Path
import spoonbill.effect.Effect

/** A positive limit on simultaneously open children. */
opaque type Width = Int
object Width {
  val one: Width = 1
  def from(n: Int): Option[Width] = Option.when(n > 0)(n)
  extension (width: Width) def value: Int = width
}

/** A description has no read position. Opening a description can fail,
  * including when another traversal already claimed a one-shot offer.
  */
sealed trait Stream[F[_], A] {
  final def map[B](f: A => B): Stream[F, B] = Stream.Transform(this, f)
  final def evalMap[B](f: A => F[B]): Stream[F, B] = Stream.Evaluate(this, f)
  final def ++(later: => Stream[F, A]): Stream[F, A] = Stream.Append(this, () => later)
  final def interleaveMap[B](width: Width)(child: A => Stream[F, B]): Stream[F, B] =
    Stream.Interleave(this, width, child)
  final def flatMap[B](child: A => Stream[F, B]): Stream[F, B] =
    interleaveMap(Width.one)(child)
}

object Stream {
  final case class Values[F[_], A](values: Vector[A]) extends Stream[F, A]
  final case class Lines[F[_]](path: Path) extends Stream[F, String]
  final case class Source[F[_], A](input: Resource[F, Input[F, A]]) extends Stream[F, A]
  final case class Claim[F[_], A](offer: OneShot[F, A]) extends Stream[F, A]
  final case class Dequeue[F[_], A](queue: Queue[F, A]) extends Stream[F, A]
  final case class Subscription[F[_], A](producer: Hub[F, A]) extends Stream[F, A]
  final case class Transform[F[_], A, B](input: Stream[F, A], f: A => B) extends Stream[F, B]
  final case class Evaluate[F[_], A, B](input: Stream[F, A], f: A => F[B]) extends Stream[F, B]
  final case class Append[F[_], A](first: Stream[F, A], later: () => Stream[F, A]) extends Stream[F, A]
  final case class Interleave[F[_], A, B](input: Stream[F, A], width: Width, child: A => Stream[F, B])
      extends Stream[F, B]

  /** The interpreter supplies a new reservation on every opening. */
  def resource[F[_], A](open: Opening[F, Input[F, A]] => F[Unit]): Stream[F, A] =
    Source(Resource(open, _.interrupt(), _.close()))

  /** These operations start roots. Within an existing scope use scope.use. */
  extension [F[_], A](plan: Stream[F, A])(using effect: Effect[F])(using run: StreamRuntime[F, effect.type]) {
    def use[R](consume: Cursor[F, A] => F[R]): F[R] =
      run.scoped(_.use(plan)(consume))
    def fold[R](initial: R)(step: (R, A) => R): F[R] = plan.use(_.fold(initial)(step))
    def foreach(consume: A => F[Unit]): F[Unit] = plan.use(_.foreach(consume))
  }
}

/** Source adapter contract. Interrupt wakes or withdraws a pending read.
  * Close acknowledges actual release after the last resource user exits.
  */
trait Input[F[_], A] {
  def read(): F[Option[A]]
  def interrupt(): F[Unit]
  def close(): F[Unit]
}

/** Implemented by the runtime. Register interruption before an unbounded
  * wait. Acquire and register form one protected handoff. Only a bounded
  * handoff may be masked. The producer owns partial allocations until it
  * produces A. The runtime owes either rollback or registered release,
  * never both, including when a stop races delivery.
  */
trait Opening[F[_], A] {
  def onStop(signal: => F[Unit]): F[Unit]
  def acquire(create: => F[A])(rollback: A => F[Unit]): F[Unit]
}

/** An adapter calls Opening.acquire once per successful open. The scope
  * owns interruption and final release of the registered value. A sink
  * can expose only a write function as its value.
  */
final case class Resource[F[_], A](
  open: Opening[F, A] => F[Unit],
  interrupt: A => F[Unit],
  close: A => F[Unit]
)

/** A read capability within one scope. It has no release authority. */
trait Cursor[F[_], A] {
  def pull(): F[Option[A]]
  def fold[R](initial: R)(step: (R, A) => R): F[R]
  def foreach(consume: A => F[Unit]): F[Unit]
}

/** The interpreter fences reads and registrations when the scope stops.
  * A child participates in the parent's stop and release accounting.
  */
trait Scope[F[_]] {
  val effect: Effect[F]
  def scoped[R](consume: Scope[F] => F[R]): F[R]
  def use[A, R](stream: Stream[F, A])(consume: Cursor[F, A] => F[R]): F[R]
  def useResource[A, R](resource: Resource[F, A])(consume: A => F[R]): F[R]
  def open[A](stream: Stream[F, A]): F[Cursor[F, A]]
  def requestStop(): F[Unit]
  def awaitReleased(): F[Unit]
}

object Scope {
  def scoped[F[_], R](consume: Scope[F] => F[R])(using effect: Effect[F])(using run: StreamRuntime[F, effect.type]): F[R] =
    run.scoped(consume)
}

/** External interpreter boundary. The singleton type binds the adapter to
  * the selected Effect instance, including wrappers of the same Future type.
  * The root and all descendants use that instance for their operations.
  */
trait StreamRuntime[F[_], E <: Effect[F]] {
  val effect: E
  def scoped[R](consume: Scope[F] => F[R]): F[R]
}

final class Files[F[_]] {
  def lines(path: Path): Stream[F, String] = Stream.Lines(path)
}

/** The interpreter couples a queue take to the current cursor turn. */
trait Queue[F[_], A] {
  final def stream: Stream[F, A] = Stream.Dequeue(this)
}

/** The producer scope owns upstream. Each opening registers its own lane. */
trait Hub[F[_], A] {
  final def subscribe: Stream[F, A] = Stream.Subscription(this)
}

/** The offering service owns the live input until a scope claims it.
  * Every plan referring to the offer competes for the same claim.
  */
trait OneShot[F[_], A] {
  final def stream: Stream[F, A] = Stream.Claim(this)
}

object Example {
  def count[F[_]](files: Files[F], paths: Stream[F, Path])(using effect: Effect[F])(using
    StreamRuntime[F, effect.type]
  ): F[Long] =
    paths.flatMap(files.lines).fold(0L)((n, _) => n + 1)

  // Claim the upload before opening the destination. Both belong to the child.
  def copy[F[_], A](scope: Scope[F], source: OneShot[F, A], sink: Resource[F, A => F[Unit]]): F[Unit] =
    scope.scoped { child =>
      child.effect.flatMap(child.open(source.stream)) { input =>
        child.useResource(sink)(write => input.foreach(write))
      }
    }
}
