/*
 * Copyright 2017-2020 Aleksey Fomkin
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package spoonbill.effect

import scala.annotation.implicitNotFound
import scala.concurrent.{blocking => futureBlocking, Await, ExecutionContext, Future}
import scala.concurrent.duration.Duration
import scala.util.{Failure, Success, Try}
import scala.util.control.NonFatal
import spoonbill.effect.Effect.Fiber

/**
 * Spoonbill's internal presentation of effect (such as Future, cats.effect.IO,
 * Monix or ZIO tasks). Contains enough functionality to make Spoonbill works.
 */
@implicitNotFound("Instance of Effect for ${F} is not found.")
trait Effect[F[_]] {
  private val noneVal: F[None.type] = pure(None)
  def none[A]: F[Option[A]]         = noneVal.asInstanceOf[F[Option[A]]]
  def pure[A](value: A): F[A]
  def delay[A](value: => A): F[A]

  /**
   * Run resource cleanup to completion before honoring external cancellation.
   * Preserve the calling effect's environment and local context.
   *
   * On Cats Effect 2 (`spoonbill.cats.IOEffect`) and Monix
   * (`spoonbill.monix.MonixTaskEffect`) a cancellation does not wait for this
   * task: it returns at once, and the finalizers of an enclosing [[guarantee]]
   * run while the task goes on. See [[guarantee]].
   */
  def uncancelable[A](task: => F[A]): F[A]

  /**
   * Run finalizer once task settles, whether it succeeds, fails or is
   * cancelled. This default covers success and failure, which is all a Future
   * can do; instances of cancelable effects override it with their native
   * guarantee so cancellation runs the finalizer too. The finalizer is taken by
   * name because a strict effect evaluates it when constructed; it should not
   * fail.
   *
   * On Cats Effect 2 (`spoonbill.cats.IOEffect`) and Monix
   * (`spoonbill.monix.MonixTaskEffect`) a cancellation runs the finalizer at
   * once and does not wait for [[uncancelable]] work in `task`. So the
   * finalizer can run before `task` settles: after `task` took something, which
   * the finalizer then gives back while `task` still uses it, or before, so
   * that the finalizer finds nothing to give back and `task` takes it later.
   * On those two runtimes, do not end mutual exclusion in such a finalizer. The
   * Cats Effect 3 and ZIO instances wait until the uncancelable work has ended.
   */
  def guarantee[A](task: F[A])(finalizer: => F[Unit]): F[A] =
    flatMap(recover(map(task)(value => Right(value): Either[Throwable, A])) { case error => Left(error) }) { result =>
      flatMap(finalizer)(_ => result.fold(fail, pure))
    }
  def delayAsync[A](value: => F[A]): F[A] = flatMap(delay(value))(identity)
  def fail[A](e: Throwable): F[A]
  def unit: F[Unit]
  def never[T]: F[T]
  def fromTry[A](value: => Try[A]): F[A]
  def promise[A](cb: (Either[Throwable, A] => Unit) => Unit): F[A]

  /** Register a callback with an effect. Supply at most one answer.
    * Once started, registration continues through external cancellation.
    * A nonfatal registration throw or an effect failure before an answer
    * fails the waiting caller. If the answer arrives after registration
    * has failed, sending it must neither throw nor change that failure.
    *
    * Future, Cats Effect 3 and both ZIO versions await successful registration
    * before using an early reply. CE3 and ZIO mask cancellation on the
    * calling fiber during registration and restore it for the wait.
    *
    * On Cats Effect 2 and Monix an early reply can win and a canceled caller
    * can leave while registration continues. An enclosing finalizer can run
    * concurrently, as described in [[guarantee]]. Keep registration bounded.
    */
  def promiseF[A](cb: (Either[Throwable, A] => Unit) => F[Unit]): F[A]
  def flatMap[A, B](m: F[A])(f: A => F[B]): F[B]
  def map[A, B](m: F[A])(f: A => B): F[B]

  /** Offer an application failure to a partial handler once, including a
    * nonfatal throw in a map or flatMap step. Propagate the original failure
    * on a miss. A handler's own failure escapes this recovery.
    *
    * Preserve external cancellation. On ZIO a failed parallel operation can
    * also contain an interrupted sibling. Select the first typed failure,
    * then the first defect, then a CancellationException for an interrupted
    * task or join. An interruption attributed to a caller's own interrupter
    * propagates with its full cause. One supervisor can stop both fibers.
    *
    * Recovery can be skipped on cancellation. Use [[guarantee]] for mandatory
    * release, observing its rules for work that outlives the caller.
    */
  def recover[A, AA >: A](m: F[A])(f: PartialFunction[Throwable, AA]): F[AA]

  /** As [[recover]], with an effectful handler. */
  def recoverF[A, AA >: A](m: F[A])(f: PartialFunction[Throwable, F[AA]]): F[AA]
//  def onError[A](m: F[A])(f: Throwable => Unit): F[A]
//  def onErrorF[A](m: F[A])(f: Throwable => F[Unit]): F[A]
  /**
   * Keep in mind that when [[F]] has strict semantic, effect should created
   * inside 'start()' brackets.
   */
  def start[A](create: => F[A])(implicit ec: ExecutionContext): F[Fiber[F, A]]
  def blocking[T](f: => T)(implicit ec: ExecutionContext): F[T]

  /**
   * Keep in mind that when [[F]] has strict semantic, effect should created
   * inside 'fork()' brackets.
   */
  def fork[A](m: => F[A])(implicit ec: ExecutionContext): F[A]
  def sequence[A](in: List[F[A]]): F[List[A]]
  def runAsync[A](m: F[A])(callback: Either[Throwable, A] => Unit): Unit
  def run[A](m: F[A]): Either[Throwable, A]
  def toFuture[A](m: F[A]): Future[A]
}

object Effect {

  type Promise[A] = Either[Throwable, A] => Unit

  trait Fiber[F[_], A] {
    def join(): F[A]
  }

  def apply[F[_]: Effect]: Effect[F] = implicitly[Effect[F]]

  /**
   * Runs one Unit step of a serial lane, `delayAsync(handle(item))`, and passes
   * it to `observe` unless it has already succeeded. True when the step has
   * settled already: it succeeded at once, or `observe` returned true.
   *
   * Only the uninstrumented default instance skips `observe`, and only for a
   * Future that has already succeeded: such a step has nothing to report and
   * nobody to resume. A handler that throws, a null result and a Future that
   * is pending or has failed take the original `delayAsync`, with its error
   * normalization. Every other instance, including a custom one, gets its own
   * `delayAsync`, and `observe` receives each of its results, null included:
   * only that instance's `runAsync` knows what a result means.
   */
  private[spoonbill] def runUnitStep[F[_], A](effect: Effect[F])(
    handle: A => F[Unit],
    item: A,
    observe: (A, F[Unit]) => Boolean
  ): Boolean =
    effect match {
      // Here F is Future. Spell the types out instead of relying on the
      // pattern's type refinement; the casts are erased.
      case default: DefaultFutureEffect =>
        default.runUnitStep[A](
          handle.asInstanceOf[A => Future[Unit]],
          item,
          observe.asInstanceOf[(A, Future[Unit]) => Boolean]
        )
      case _ => observe(item, effect.delayAsync(handle(item)))
    }

  /** Join checks whose results are discarded. Scala's Future.sequence finishes
    * on the thread's parasitic batch. A render with no outstanding checks would
    * then wait behind the handler feeding it. Keep the final map for continuation
    * hooks. Pending and failed checks retain the instance's sequencing rules.
    * Without checks there is nothing to join, whatever the instance. A custom
    * instance often delegates `sequence` to the built-in one.
    */
  private[spoonbill] def sequenceUnit[F[_]](checks: List[F[Unit]])(using F: Effect[F]): F[Unit] = {
    val ready = checks.isEmpty || (F.isInstanceOf[BuiltinFutureEffect] &&
      checks.forall(check => F.toFuture(check).value.exists(_.isSuccess)))
    if (ready) F.map(F.unit)(identity)
    else F.map(F.sequence(checks))(_ => ())
  }

  /**
   * Optional instrumentation for the fixed built-in Future implementation.
   * Startup hooks run synchronously on the caller of `start`: `beforeStart`
   * runs before dispatch, and `afterStart` receives the child's completion
   * without joining it. A hook may block or throw; an `afterStart` failure does
   * not stop the already-dispatched child. Continuation hooks run before
   * delayed bodies and map/flatMap callbacks, on their executing thread, and
   * participate in those operations' normal failure handling.
   */
  final case class FutureInstrumentation(
    beforeStart: () => Unit = () => (),
    afterStart: Future[Unit] => Unit = _ => (),
    continuation: Option[() => Unit] = None
  )

  /**
   * Create a built-in Future instance with explicit instrumentation. Custom
   * effect semantics should implement or delegate `Effect[Future]`; such
   * instances use the generic stream interpreter.
   */
  def future(instrumentation: FutureInstrumentation): Effect[Future] =
    instrumentation.continuation match {
      case None          => new PlainFutureEffect(instrumentation)
      case Some(observe) => new CheckedFutureEffect(instrumentation, observe)
    }

  /** Use only for internal ownership changes that must run once work
    * starts. The built-in Future keeps its startup hooks. Custom and
    * native instances retain their own execution and cancellation rules.
    */
  private[spoonbill] def bookkeeping[F[_]](selected: Effect[F]): Effect[F] = selected match {
    case checked: CheckedFutureEffect => checked.bookkeeping
    case other                        => other
  }

  private[effect] sealed abstract class BuiltinFutureEffect(instrumentation: FutureInstrumentation)
      extends Effect[Future] {
    def uncancelable[A](task: => Future[A]): Future[A] = task
    private implicit val immediateEc: ExecutionContext = BuiltinFutureEffect.immediate
    val unit: Future[Unit]                             = Future.unit
    def never[T]: Future[T]                            = Future.never
    def toFuture[A](m: Future[A]): Future[A]           = m
    final def fail[A](e: Throwable): Future[A]         = Future.failed(e)
    def pure[A](value: A): Future[A]                   = Future.successful(value)
    def delay[A](value: => A): Future[A] =
      try {
        Future.successful(value)
      } catch {
        case error: Throwable =>
          Future.failed(error)
      }
    def fork[A](m: => Future[A])(implicit ec: ExecutionContext): Future[A] = ec match {
      // The loop owns completion too. `flatten` would enqueue a callback per
      // turn in the calling thread's shared parasitic batch until it returns.
      case _: StreamLoop => Future.delegate(m)(ec)
      case _             => Future(m)(ec).flatten
    }
    def fromTry[A](value: => Try[A]): Future[A]                   = Future.fromTry(value)
    def flatMap[A, B](m: Future[A])(f: A => Future[B]): Future[B] = m.flatMap(f)
    def map[A, B](m: Future[A])(f: A => B): Future[B]             = m.map(f)
    final def runAsync[A](m: Future[A])(f: Either[Throwable, A] => Unit): Unit =
      m.onComplete(x => f(x.toEither))
    def run[A](m: Future[A]): Either[Throwable, A] =
      Try(Await.result(m, Duration.Inf)).toEither
    def recover[A, AA >: A](m: Future[A])(f: PartialFunction[Throwable, AA]): Future[AA]          = m.recover(f)
    def recoverF[A, AA >: A](m: Future[A])(f: PartialFunction[Throwable, Future[AA]]): Future[AA] = m.recoverWith(f)
//    def onError[A](m: Future[A])(f: Throwable => Unit): Future[A] = {
//      m.onComplete {
//        case Success(value) => ()
//        case Failure(exception) =>
//          f(exception)
//      }
//      m
//    }
//    def onErrorF[A](m: Future[A])(f: Throwable => Future[Unit]): Future[A] = {
//      m.onComplete {
//        case Success(value) => ()
//        case Failure(exception) =>
//          f(exception)
//      }
//      m
//    }
    /**
     * Keep in mind that when [[F]] has strict semantic, effect should created
     * inside 'start()' brackets.
     */
    def sequence[A](in: List[Future[A]]): Future[List[A]] =
      Future.sequence(in)
    def start[A](create: => Future[A])(implicit ec: ExecutionContext): Future[Fiber[Future, A]] = {
      instrumentation.beforeStart()
      val f = Future(create)(ec).flatten
      instrumentation.afterStart(f.map(_ => ())(ExecutionContext.parasitic))
      Future.successful {
        new Fiber[Future, A] {
          override def join(): Future[A] = f
        }
      }
    }
    final def promise[A](cb: (Either[Throwable, A] => Unit) => Unit): Future[A] = {
      val promise = scala.concurrent.Promise[A]()
      try {
        cb(or => promise.complete(or.toTry))
        promise.future
      } catch {
        case e: Throwable =>
          Future.failed(e)
      }
    }
    def promiseF[A](cb: (Either[Throwable, A] => Unit) => Future[Unit]): Future[A] = {
      val promise = scala.concurrent.Promise[A]()
      try cb(or => promise.complete(or.toTry)).flatMap(_ => promise.future)
      catch { case NonFatal(error) => Future.failed(error) }
    }
    def blocking[T](f: => T)(implicit ec: ExecutionContext): Future[T] =
      Future(futureBlocking(f))(ec)
  }

  private final class DefaultFutureEffect extends BuiltinFutureEffect(FutureInstrumentation()) {
    override def start[A](create: => Future[A])(implicit ec: ExecutionContext): Future[Fiber[Future, A]] = {
      val f = Future(create)(ec).flatten
      Future.successful {
        new Fiber[Future, A] {
          override def join(): Future[A] = f
        }
      }
    }

    /** See [[Effect.runUnitStep]]. */
    def runUnitStep[A](handle: A => Future[Unit], item: A, observe: (A, Future[Unit]) => Boolean): Boolean = {
      // The handler runs here, on the caller, as it does inside `delay`.
      var thrown: Throwable = null
      val returned =
        try handle(item)
        catch { case error: Throwable => thrown = error; null }
      if (thrown != null)
        // `delay` boxes a fatal error, and `flatMap` follows a non-local return
        // that carries a Future. Keep both by taking the original path.
        observe(item, delayAsync[Unit](throw thrown))
      // Already succeeded: nothing to report and nobody to resume.
      else if ((returned eq Future.unit) || (returned != null && succeeded(returned))) true
      // Pending, failed or null: observe it exactly as before.
      else observe(item, delayAsync(returned))
    }

    private def succeeded(step: Future[Unit]): Boolean =
      step.isCompleted && step.value.exists(_.isSuccess)
  }

  private final class PlainFutureEffect(instrumentation: FutureInstrumentation)
      extends BuiltinFutureEffect(instrumentation)

  private final class CheckedFutureEffect(instrumentation: FutureInstrumentation, observe: () => Unit)
      extends BuiltinFutureEffect(instrumentation) {
    lazy val bookkeeping: Effect[Future] = new PlainFutureEffect(instrumentation)
    override def delay[A](value: => A): Future[A] = super.delay { observe(); value }
    override def map[A, B](m: Future[A])(f: A => B): Future[B] = super.map(m) { value =>
      observe(); f(value)
    }
    override def flatMap[A, B](m: Future[A])(f: A => Future[B]): Future[B] =
      super.flatMap(m) { value =>
        observe(); f(value)
      }

    // Check before starting the body. A second check while flattening
    // could fail the result and leave the started Future unobserved.
    override def delayAsync[A](value: => Future[A]): Future[A] =
      super.flatMap(delay(value))(identity)
  }

  private[effect] object BuiltinFutureEffect {

    /**
     * Built-in Future instances run their continuations on the completing
     * thread.
     */
    private[effect] val immediate: ExecutionContext = new ExecutionContext {
      // Run on the same thread
      def execute(runnable: Runnable): Unit     = runnable.run()
      def reportFailure(cause: Throwable): Unit = cause.printStackTrace()
    }
  }

  implicit val futureEffect: Effect[Future] =
    new DefaultFutureEffect
}
