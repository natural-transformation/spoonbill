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

package spoonbill.cats

import _root_.cats.Traverse
import _root_.cats.effect._
import _root_.cats.effect.unsafe.IORuntime
import _root_.cats.instances.list._
import spoonbill.effect.{Effect => KEffect}
import scala.concurrent.{ExecutionContext, Future}
import scala.util.Try

class IO3Effect(runtime: IORuntime) extends KEffect[IO] {

  def pure[A](value: A): IO[A] =
    IO.pure(value)

  def delay[A](value: => A): IO[A] =
    IO.delay(value)

  def uncancelable[A](task: => IO[A]): IO[A] =
    IO.uncancelable(_ => IO.defer(task))

  override def guarantee[A](task: IO[A])(finalizer: => IO[Unit]): IO[A] =
    task.guarantee(IO.defer(finalizer))

  def fail[A](e: Throwable): IO[A] = IO.raiseError(e)

  def fork[A](m: => IO[A])(implicit ec: ExecutionContext): IO[A] =
    m.evalOn(ec)

  def blocking[A](f: => A)(implicit ec: ExecutionContext): IO[A] =
    IO.blocking(f)

  def unit: IO[Unit] =
    IO.unit

  def never[T]: IO[T] =
    IO.never

  def fromTry[A](value: => Try[A]): IO[A] =
    IO.fromTry(value)

  def start[A](m: => IO[A])(implicit ec: ExecutionContext): IO[KEffect.Fiber[IO, A]] =
    m.startOn(ec).map { fiber =>
      new KEffect.Fiber[IO, A] {
        def join(): IO[A] = fiber.joinWithNever
      }
    }

  // A wait that can be cancelled, as on the cats-effect that the build pins.
  // From cats-effect 3.5 on `async_` cannot be cancelled while it waits; a
  // finalizer that does nothing keeps the wait cancelable there too. A long
  // poll whose request is cancelled leaves its wait this way.
  def promise[A](cb: (Either[Throwable, A] => Unit) => Unit): IO[A] =
    IO.async[A](resume => IO.delay { cb(resume); Some(IO.unit) })

  def promiseF[A](cb: (Either[Throwable, A] => Unit) => IO[Unit]): IO[A] =
    // Keep construction inside IO. On 3.3.12 a throw directly in the
    // async registration function can terminate the compute worker.
    // As in promise, Some(IO.unit) keeps the wait cancelable on 3.5+.
    Async[IO].async(resume => IO.defer(cb(resume)).as(Some(IO.unit)))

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
    m.unsafeRunAsync(callback)(runtime)

  def run[A](m: IO[A]): Either[Throwable, A] =
    Try(m.unsafeRunSync()(runtime)).toEither

  def toFuture[A](m: IO[A]): Future[A] =
    m.unsafeToFuture()(runtime)
}
