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

package spoonbill.monix

import _root_.monix.eval.Task
import _root_.monix.execution.Scheduler
import spoonbill.effect.Effect
import scala.concurrent.{blocking => futureBlocking, ExecutionContext, Future}
import scala.util.Try

/**
 * The Monix instance. A cancellation of a `Task` does not wait for
 * uncancelable work: it returns at once and runs the finalizers of
 * `guarantee` at once, while the uncancelable task goes on. So the finalizer of
 * `guarantee` can run before its task settles; see `Effect.guarantee`.
 */
class MonixTaskEffect(implicit scheduler: Scheduler) extends Effect[Task] {

  def pure[A](value: A): Task[A] =
    Task.pure(value)

  def delay[A](value: => A): Task[A] =
    Task.delay(value)

  def uncancelable[A](task: => Task[A]): Task[A] =
    Task.defer(task).uncancelable

  override def guarantee[A](task: Task[A])(finalizer: => Task[Unit]): Task[A] =
    task.guarantee(Task.defer(finalizer))

  def fail[A](e: Throwable): Task[A] = Task.raiseError(e)

  def fork[A](m: => Task[A])(implicit ec: ExecutionContext): Task[A] =
    m.executeOn(Scheduler(ec))

  def blocking[A](f: => A)(implicit ec: ExecutionContext): Task[A] =
    Task.deferFuture(Future(futureBlocking(f)))

  def unit: Task[Unit] =
    Task.unit

  def never[T]: Task[T] =
    Task.never

  def fromTry[A](value: => Try[A]): Task[A] =
    Task.fromTry(value)

  def start[A](m: => Task[A])(implicit ec: ExecutionContext): Task[Effect.Fiber[Task, A]] =
    m.executeOn(Scheduler(ec)).start.map { fiber =>
      new Effect.Fiber[Task, A] {
        def join(): Task[A] = fiber.join
      }
    }

  def promise[A](cb: (Either[Throwable, A] => Unit) => Unit): Task[A] =
    Task.async(cb)

  // Keep the wait independent. runAsync can execute a blocking check
  // inline, and its deadline must still be able to answer.
  // A failed registration can settle Monix's callback before the first
  // reply arrives. The sender of that reply must be able to finish normally.
  def promiseF[A](cb: (Either[Throwable, A] => Unit) => Task[Unit]): Task[A] =
    Task.asyncF[A](resume => uncancelable(cb(answer => { resume.tryApply(answer); () })))

  def flatMap[A, B](m: Task[A])(f: A => Task[B]): Task[B] =
    m.flatMap(f)

  def map[A, B](m: Task[A])(f: A => B): Task[B] =
    m.map(f)

  def recover[A, AA >: A](m: Task[A])(f: PartialFunction[Throwable, AA]): Task[AA] =
    m.onErrorRecover(f)

  def recoverF[A, AA >: A](m: Task[A])(f: PartialFunction[Throwable, Task[AA]]): Task[AA] =
    m.onErrorRecoverWith(f)

//  def onError[A](m: Task[A])(f: Throwable => Unit): Task[A] =
//    m.doOnFinish {
//      case Some(error) => Task.delay(f(error))
//      case None => Task.unit
//    }
//
//  def onErrorF[A](m: Task[A])(f: Throwable => Task[Unit]): Task[A] =
//    m.doOnFinish {
//      case Some(error) => f(error)
//      case None => Task.unit
//    }

  def sequence[A](in: List[Task[A]]): Task[List[A]] =
    Task.sequence(in)

  def runAsync[A](m: Task[A])(callback: Either[Throwable, A] => Unit): Unit = {
    m.runAsync(callback)
    ()
  }

  def run[A](m: Task[A]): Either[Throwable, A] =
    Try(m.runSyncUnsafe()).toEither

  def toFuture[A](m: Task[A]): Future[A] =
    m.runToFuture
}
