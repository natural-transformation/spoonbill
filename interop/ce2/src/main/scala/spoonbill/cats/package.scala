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

package spoonbill

import _root_.cats.Traverse
import _root_.cats.effect._
import _root_.cats.instances.list._
import spoonbill.effect.{Effect => KEffect}
import scala.concurrent.{blocking => futureBlocking, ExecutionContext, Future}
import scala.util.Try

package object cats {

  /**
   * The Cats Effect 2 instance. A cancellation of an `IO` does not wait for
   * uncancelable work: it returns at once and runs the finalizers of
   * `guarantee` at once, while the uncancelable task goes on. So the finalizer
   * of `guarantee` can run before its task settles; see `Effect.guarantee`.
   */
  implicit object IOEffect extends KEffect[IO] {

    def pure[A](value: A): IO[A] =
      IO.pure(value)

    def delay[A](value: => A): IO[A] =
      IO.delay(value)

    def uncancelable[A](task: => IO[A]): IO[A] =
      IO.suspend(task).uncancelable

    override def guarantee[A](task: IO[A])(finalizer: => IO[Unit]): IO[A] =
      task.guarantee(IO.suspend(finalizer))

    def fail[A](e: Throwable): IO[A] = IO.raiseError(e)

    // A view's execution context can retain its entire service. Resolve
    // shifts per call so a stopped host is neither retained nor reused.
    def fork[A](m: => IO[A])(implicit ec: ExecutionContext): IO[A] =
      IO.contextShift(ec).shift *> m

    def blocking[A](f: => A)(implicit ec: ExecutionContext): IO[A] =
      IO.fromFuture(IO.delay(Future(futureBlocking(f))))(IO.contextShift(ec))

    def unit: IO[Unit] =
      IO.unit

    def never[T]: IO[T] =
      IO.never

    def fromTry[A](value: => Try[A]): IO[A] =
      IO.fromTry(value)

    def start[A](m: => IO[A])(implicit ec: ExecutionContext): IO[KEffect.Fiber[IO, A]] =
      m.start(IO.contextShift(ec)).map { fiber =>
        new KEffect.Fiber[IO, A] {
          def join(): IO[A] = fiber.join
        }
      }

    def promise[A](cb: (Either[Throwable, A] => Unit) => Unit): IO[A] =
      IO.async(cb)

    // Protect registration alone. A deadline must still be able to answer
    // while runAsync executes a blocking check on the registering thread.
    // CE2's asyncF reports registration errors without resuming the wait.
    def promiseF[A](cb: (Either[Throwable, A] => Unit) => IO[Unit]): IO[A] =
      IO.asyncF { resume =>
        uncancelable(cb(resume)).handleErrorWith(error => IO(resume(Left(error))))
      }

    def flatMap[A, B](m: IO[A])(f: A => IO[B]): IO[B] =
      m.flatMap(f)

    def map[A, B](m: IO[A])(f: A => B): IO[B] =
      m.map(f)

    def recover[A, AA >: A](m: IO[A])(f: PartialFunction[Throwable, AA]): IO[AA] =
      m.handleErrorWith(e => f.andThen(IO.pure[AA] _).applyOrElse(e, IO.raiseError[AA] _))

    def recoverF[A, AA >: A](m: IO[A])(f: PartialFunction[Throwable, IO[AA]]): IO[AA] =
      m.handleErrorWith(e => f.applyOrElse(e, IO.raiseError[AA] _))

    def sequence[A](in: List[IO[A]]): IO[List[A]] =
      Traverse[List].sequence(in)

    def runAsync[A](m: IO[A])(callback: Either[Throwable, A] => Unit): Unit =
      m.unsafeRunAsync(callback)

    def run[A](m: IO[A]): Either[Throwable, A] =
      Try(m.unsafeRunSync()).toEither

    def toFuture[A](m: IO[A]): Future[A] =
      m.unsafeToFuture()
  }
}
