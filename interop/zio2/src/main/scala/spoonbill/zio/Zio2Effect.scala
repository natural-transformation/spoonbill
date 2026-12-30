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

package spoonbill.zio

import _root_.zio.{Runtime, Unsafe, ZIO}
import spoonbill.effect.Effect
import scala.concurrent.{ExecutionContext, Future, Promise}
import scala.util.Try

class Zio2Effect[R, E](rts: Runtime[R], liftError: Throwable => E, unliftError: E => Throwable)
    extends Effect[ZIO[R, E, *]] {

  def pure[A](value: A): ZIO[R, E, A] =
    ZIO.succeed(value)

  def delay[A](value: => A): ZIO[R, E, A] =
    ZIO.attempt(value).mapError(liftError)

  def uncancelable[A](task: => ZIO[R, E, A]): ZIO[R, E, A] =
    ZIO.suspendSucceed(task).uninterruptible

  // ensuring needs an infallible finalizer; the Effect contract asks callers for one.
  override def guarantee[A](task: ZIO[R, E, A])(finalizer: => ZIO[R, E, Unit]): ZIO[R, E, A] =
    task.ensuring(ZIO.suspendSucceed(finalizer).ignore)

  def fail[A](e: Throwable): ZIO[R, E, A] =
    ZIO.fail(e).mapError(liftError)

  def blocking[T](f: => T)(implicit ec: ExecutionContext): ZIO[R, E, T] =
    ZIO.attemptBlocking(f).mapError(liftError)

  def unit: ZIO[R, E, Unit] =
    ZIO.unit

  def never[T]: ZIO[R, E, T] =
    ZIO.never

  def fromTry[A](value: => Try[A]): ZIO[R, E, A] =
    ZIO.fromTry(value).mapError(liftError)

  def promise[A](callback: (Either[Throwable, A] => Unit) => Unit): ZIO[R, E, A] =
    ZIO.async { register =>
      callback { either =>
        register {
          either match {
            case Left(error)  => ZIO.fail(liftError(error))
            case Right(value) => ZIO.succeed(value)
          }
        }
      }
    }

  // asyncZIO runs registration in a child that an early reply or
  // interruption can cut short. The caller owns registration through exit.
  def promiseF[A](callback: (Either[Throwable, A] => Unit) => ZIO[R, E, Unit]): ZIO[R, E, A] =
    ZIO.uninterruptibleMask { restore =>
      ZIO.suspendSucceed {
        val answer = Promise[Either[Throwable, A]]()
        delayAsync(callback(result => { answer.trySuccess(result); () })).flatMap { _ =>
          restore(promise[A](resume => answer.future.foreach(resume)(ExecutionContext.parasitic)))
        }
      }
    }

  def flatMap[A, B](m: ZIO[R, E, A])(f: A => ZIO[R, E, B]): ZIO[R, E, B] =
    m.flatMap(f)

  def map[A, B](m: ZIO[R, E, A])(f: A => B): ZIO[R, E, B] =
    m.map(f)

  def recover[A, AA >: A](m: ZIO[R, E, A])(f: PartialFunction[Throwable, AA]): ZIO[R, E, AA] =
    recoverF[A, AA](m)(f.andThen(result => ZIO.succeed(result)))

  // The component queue runs on one fiber. Recover the failed turn once, even
  // if it died inside map or joined an interrupted child. Keep an unmatched
  // native cause intact and let failures of the handler escape this catch.
  def recoverF[A, AA >: A](m: ZIO[R, E, A])(f: PartialFunction[Throwable, ZIO[R, E, AA]]): ZIO[R, E, AA] =
    m.catchAllCause { cause =>
      def propagate = ZIO.refailCause(cause)
      def handle(error: Throwable) = f.applyOrElse(error, (_: Throwable) => propagate)
      def primaryOr(fallback: => ZIO[R, E, AA]) = ZioFailure.primary(cause)(unliftError).fold(fallback)(handle)

      if (!cause.isInterrupted) primaryOr(propagate)
      else ZIO.descriptorWith { fiber =>
        // Cancellation can be pending while protected work fails and
        // interrupts a sibling. Propagate a matching stop conservatively.
        // One supervisor can stop both fibers, so release must use a finalizer.
        if (cause.interruptors.exists(fiber.interrupters)) propagate
        else primaryOr(handle(new java.util.concurrent.CancellationException("ZIO task interrupted")))
      }
    }

  def start[A](task: => ZIO[R, E, A])(implicit ec: ExecutionContext): ZIO[R, E, Effect.Fiber[ZIO[R, E, *], A]] =
    ZIO
      .interruptible(task.mapError(unliftError))
      .forkDaemon
      .map { fiber =>
        new Effect.Fiber[ZIO[R, E, *], A] {
          def join(): ZIO[R, E, A] =
            fiber.join.mapError(liftError)
        }
      }

  def fork[A](m: => ZIO[R, E, A])(implicit ec: ExecutionContext): ZIO[R, E, A] =
    m.onExecutionContext(ec)

  def sequence[A](in: List[ZIO[R, E, A]]): ZIO[R, E, List[A]] =
    ZIO.collectAll(in)

  def runAsync[A](m: ZIO[R, E, A])(callback: Either[Throwable, A] => Unit): Unit =
    Unsafe.unsafe { implicit u: Unsafe =>
      rts.unsafe
        .fork(m)
        .unsafe
        .addObserver(exit => callback(exitEither(exit)))
    }

  def run[A](m: ZIO[R, E, A]): Either[Throwable, A] =
    Unsafe.unsafe { implicit u: Unsafe =>
      exitEither(rts.unsafe.run(m))
    }

  /** `Exit.toEither` preserves the ZIO trace by wrapping the original error in
    * `FiberFailure`. Spoonbill recovery matches that original error.
    */
  private def exitEither[A](exit: zio.Exit[E, A]): Either[Throwable, A] =
    exit match {
      case zio.Exit.Success(value) => Right(value)
      case zio.Exit.Failure(cause) => Left(ZioFailure.primary(cause)(unliftError).getOrElse(cause.squashWith(unliftError)))
    }

  def toFuture[A](m: ZIO[R, E, A]): Future[A] =
    Unsafe.unsafe { implicit u: Unsafe =>
      val unlifted = m.mapError(unliftError)
      rts.unsafe.runToFuture(unlifted)
    }
}
