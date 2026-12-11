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

import _root_.zio.{Runtime, Task, ZIO}
import spoonbill.effect.Effect

package object zio {

  /**
   * Provides [[Effect]] instance for ZIO[Any, Throwable, *]. Use this method if
   * your app uses [[Throwable]] to express errors.
   */
  def taskEffectInstance[R](runtime: Runtime[R]): Effect[Task] =
    new ZioEffect[Any, Throwable](runtime, identity, identity)

  /**
   * Provides an `Effect` for ZIO with a custom error type.
   *
   * Spoonbill recovers some exceptions by class. For each of Spoonbill's
   * own exceptions, `unliftError(liftError(e))` must return the original
   * exception. In the other direction, Spoonbill may catch an application
   * error, clean up and raise it again. In that case `liftError` must undo
   * `unliftError` so the application gets its own error back.
   *
   * Reserve `MyErrorException` for carrying application errors through
   * Spoonbill. Use `Unexpected` for all other exceptions.
   *
   * {{{
   *   import _root_.zio.{Runtime, ZIO}
   *   import spoonbill.effect.Effect
   *
   *   sealed trait MyError
   *   object MyError {
   *     final case class UserNotFound(id: Long) extends MyError
   *     final case class Unexpected(e: Throwable) extends MyError
   *   }
   *   final case class MyErrorException(error: MyError) extends Exception
   *
   *   type AppIO[A] = ZIO[Any, MyError, A]
   *   given zioEffect: Effect[AppIO] =
   *     spoonbill.zio.zioEffectInstance[Any, MyError](Runtime.default) {
   *       case MyErrorException(error) => error
   *       case e                       => MyError.Unexpected(e)
   *     } {
   *       case MyError.Unexpected(e) => e
   *       case error                 => MyErrorException(error)
   *     }
   * }}}
   */
  final def zioEffectInstance[R, E](runtime: Runtime[R])(liftError: Throwable => E)(
    unliftError: E => Throwable
  ): Effect[ZIO[R, E, *]] =
    new ZioEffect[R, E](runtime, liftError, unliftError)
}
