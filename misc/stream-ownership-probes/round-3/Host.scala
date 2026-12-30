package spoonbill.effect.proposal

import scala.concurrent.{ExecutionContext, Future}
import scala.util.Try
import spoonbill.effect.Effect

/** How a stop meets `create`, the part of an opening that makes the handle.
  * Value: it can interrupt `create`, but not the handoff of the finished handle, as the proposal says.
  * Create: it cannot interrupt `create`. Apart: the same, and `create` has a fiber of its own, so that a time limit inside of it still works.
  */
enum Protect { case Value, Create, Apart }

/** An effect with a StreamBackend, and what the checks need besides. */
trait Host[F[_]] {
  val name: String
  val effect: Effect[F]
  def backend(protect: Protect): StreamBackend[F]
  /** The result, and a native interruption that ends when the interrupted fiber has ended. */
  def launch[A](f: => F[A]): (Future[A], Option[() => Future[Unit]])
  /** A value in the caller's local context: read and change it. */
  def local: Option[(F[String], String => F[Unit])] = None
  /** Give up on f after some milliseconds. */
  def timeout[A](f: F[A], ms: Int): Option[F[Option[A]]] = None
  /** The bracket of the library itself, which then waits for ever. */
  def bracket[A](create: F[A])(close: A => F[Unit]): Option[F[Unit]] = None
  /** The native way to cancel oneself. */
  def cancelSelf: Option[F[Unit]] = None
}

/** Today's Future instance runs its continuations on the caller's stack. This one is safe for long loops, as the library's own StreamLoop is. */
final class SafeFuture extends Effect[Future] {
  private val E = Effect.futureEffect; private given ExecutionContext = ExecutionContext.parasitic
  def pure[A](a: A) = Future.successful(a); def delay[A](a: => A) = E.delay(a); def uncancelable[A](t: => Future[A]) = t; def fail[A](e: Throwable) = Future.failed(e); val unit = Future.unit; def never[T] = Future.never
  def fromTry[A](t: => Try[A]) = Future.fromTry(t); def promise[A](cb: (Either[Throwable, A] => Unit) => Unit) = E.promise(cb); def promiseF[A](cb: (Either[Throwable, A] => Unit) => Future[Unit]) = E.promiseF(cb)
  def flatMap[A, B](m: Future[A])(f: A => Future[B]) = m.flatMap(f); def map[A, B](m: Future[A])(f: A => B) = m.map(f)
  def recover[A, AA >: A](m: Future[A])(f: PartialFunction[Throwable, AA]) = m.recover(f); def recoverF[A, AA >: A](m: Future[A])(f: PartialFunction[Throwable, Future[AA]]) = m.recoverWith(f)
  def start[A](c: => Future[A])(implicit ec: ExecutionContext) = E.start(c)(ec); def blocking[T](f: => T)(implicit ec: ExecutionContext) = E.blocking(f)(ec); def fork[A](m: => Future[A])(implicit ec: ExecutionContext) = E.fork(m)(ec)
  def sequence[A](in: List[Future[A]]) = Future.sequence(in); def runAsync[A](m: Future[A])(f: Either[Throwable, A] => Unit) = m.onComplete(r => f(r.toEither)); def run[A](m: Future[A]) = E.run(m); def toFuture[A](m: Future[A]) = m
}
