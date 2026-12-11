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
   * Spoonbill recovers exceptions such as `java.util.concurrent.TimeoutException`
   * by class. For every exception except the wrapper reserved for application
   * errors, `unliftError(liftError(e))` must return `e` itself.
   *
   * Reserve `MyErrorException` for carrying application errors. When Spoonbill
   * catches one and raises it again after cleanup, `liftError` must unwrap it
   * so the application gets its original error back. The exception message
   * names the error without printing its fields.
   *
   * {{{
   *   import _root_.zio.{Runtime, ZIO}
   *   import spoonbill.effect.Effect
   *
   *   enum MyError {
   *     case UserNotFound(id: Long)
   *     case Unexpected(e: Throwable)
   *   }
   *   final case class MyErrorException(error: MyError) extends Exception(error.productPrefix)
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
