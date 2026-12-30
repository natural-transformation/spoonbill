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

import _root_.zio.{IO, RIO, Runtime, Task, ZIO}
import spoonbill.effect.Effect
import scala.concurrent.{ExecutionContext, Future}
import scala.util.Try

class ZioEffect[R, E](rts: Runtime[R], liftError: Throwable => E, unliftError: E => Throwable)
    extends Effect[ZIO[R, E, *]] {

  def pure[A](value: A): ZIO[R, E, A] =
    ZIO.succeed(value)

  def delay[A](value: => A): ZIO[R, E, A] =
    IO.effect(value).mapError(liftError)

  def uncancelable[A](task: => ZIO[R, E, A]): ZIO[R, E, A] =
    ZIO.effectSuspendTotal(task).uninterruptible

  // ensuring needs an infallible finalizer; the Effect contract asks callers for one.
  override def guarantee[A](task: ZIO[R, E, A])(finalizer: => ZIO[R, E, Unit]): ZIO[R, E, A] =
    task.ensuring(ZIO.effectSuspendTotal(finalizer).ignore)

  def blocking[T](f: => T)(implicit ec: ExecutionContext): ZIO[R, E, T] =
    zio.blocking.Blocking.Service.live.effectBlocking(f).mapError(liftError)

  def fail[A](e: Throwable): ZIO[R, E, A] =
    Task.fail(e).mapError(liftError)

  def unit: ZIO[R, E, Unit] =
    ZIO.unit

  def never[T]: ZIO[R, E, T] =
    ZIO.never

  def fromTry[A](value: => Try[A]): ZIO[R, E, A] =
    Task.fromTry(value).mapError(liftError)

  def promise[A](callback: (Either[Throwable, A] => Unit) => Unit): ZIO[R, E, A] =
    ZIO.effectAsync { register =>
      callback { either =>
        register {
          either match {
            case Left(error)  => ZIO.fail(liftError(error))
            case Right(value) => ZIO.succeed(value)
          }
        }
      }
    }

  def promiseF[A](callback: (Either[Throwable, A] => Unit) => ZIO[R, E, Unit]): ZIO[R, E, A] =
    ZIO.effectAsyncM { register =>
      callback { either =>
        register {
          either match {
            case Left(error)  => ZIO.fail(liftError(error))
            case Right(value) => ZIO.succeed(value)
          }
        }
      }
    }

//  def onError[A](m: ZIO[R, E, A])(f: Throwable => Unit): ZIO[R, E, A] =
//    m.catchAll { e =>
//      f(unliftError(e))
//      ZIO.fail(e)
//    }
//
//  def onErrorF[A](m: ZIO[R, E, A])(f: Throwable => ZIO[R, E, Unit]): ZIO[R, E, A] =
//    m.catchAll { e =>
//      f(unliftError(e)) *> ZIO.fail(e)
//    }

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
      def propagate = ZIO.halt(cause)
      def handle(error: Throwable) = f.applyOrElse(error, (_: Throwable) => propagate)
      def primaryOr(fallback: => ZIO[R, E, AA]) = ZioFailure.primary(cause)(unliftError).fold(fallback)(handle)

      if (!cause.interrupted) primaryOr(propagate)
      else ZIO.descriptorWith { fiber =>
        // Cancellation can be pending while protected work fails and
        // interrupts a sibling. Propagate a matching stop conservatively.
        // One supervisor can stop both fibers, so release must use a finalizer.
        if (cause.interruptors.exists(fiber.interrupters)) propagate
        else primaryOr(handle(new java.util.concurrent.CancellationException("ZIO task interrupted")))
      }
    }

  def start[A](task: => ZIO[R, E, A])(implicit ec: ExecutionContext): ZIO[R, E, Effect.Fiber[ZIO[R, E, *], A]] =
    RIO
      .interruptible(task.mapError(unliftError))
      .forkDaemon
      .map { fiber =>
        new Effect.Fiber[ZIO[R, E, *], A] {
          def join(): ZIO[R, E, A] =
            fiber.join.mapError(liftError)
        }
      }

  def fork[A](m: => ZIO[R, E, A])(implicit ec: ExecutionContext): ZIO[R, E, A] =
    m.on(ec)

  def sequence[A](in: List[ZIO[R, E, A]]): ZIO[R, E, List[A]] =
    ZIO.collectAll(in)

  def runAsync[A](m: ZIO[R, E, A])(callback: Either[Throwable, A] => Unit): Unit =
    rts.unsafeRunAsync(m)(exit => callback(exitEither(exit)))

  def run[A](m: ZIO[R, E, A]): Either[Throwable, A] =
    exitEither(rts.unsafeRunSync(m))

  /** `Exit.toEither` wraps the original error in `FiberFailure`. Spoonbill
    * recovery matches that original error.
    */
  private def exitEither[A](exit: zio.Exit[E, A]): Either[Throwable, A] =
    exit match {
      case zio.Exit.Success(value) => Right(value)
      case zio.Exit.Failure(cause) => Left(ZioFailure.primary(cause)(unliftError).getOrElse(cause.squashWith(unliftError)))
    }

  def toFuture[A](m: ZIO[R, E, A]): Future[A] =
    rts.unsafeRunToFuture(m.mapError(unliftError))
}
