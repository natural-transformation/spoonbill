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

import java.util.concurrent.atomic.AtomicReference
import scala.annotation.tailrec
import spoonbill.effect.AsyncTable.{AlreadyContainsKeyException, RemovedBeforePutException}
import spoonbill.effect.Effect.Promise
import spoonbill.effect.syntax._

final class AsyncTable[F[_]: Effect, K, V](elems: Seq[(K, V)]) {

  private type Callbacks = List[Promise[V]]
  private type Result    = Either[Throwable, V]

  private enum Slot {
    case Waiting(callbacks: Callbacks)
    case Settled(result: Result)
  }
  import Slot.*

  private val state = new AtomicReference[Map[K, Slot]](
    elems.toVector.map { case (k, v) => (k, Settled(Right(v))) }.toMap
  )

  def get(key: K): F[V] = Effect[F].promise[V] { cb =>
    @tailrec
    def aux(): Unit = {
      val ref = state.get
      ref.get(key) match {
        case Some(Settled(value)) => cb(value)
        case Some(Waiting(xs)) =>
          val newValue = ref.updated(key, Waiting(cb :: xs))
          if (!state.compareAndSet(ref, newValue)) {
            aux()
          }
        case None =>
          val newValue = ref.updated(key, Waiting(cb :: Nil))
          if (!state.compareAndSet(ref, newValue)) {
            aux()
          }
      }
    }
    aux()
  }

  /** The caller that creates the entry runs the factory and publishes its
    * result during [[Effect.promiseF]] registration. On Cats Effect 3 and ZIO
    * an external cancellation of that caller waits for this work. On Cats
    * Effect 2 and Monix it continues after the caller leaves. Bound the
    * factory itself if its completion depends on another service.
    */
  def getFill(key: K)(f: => F[V]): F[V] = Effect[F].promiseF[V] { cb =>
    @tailrec
    def aux(): F[Unit] = {
      val ref = state.get
      ref.get(key) match {
        case Some(Settled(value)) =>
          Effect[F].delay(cb(value))
        case Some(Waiting(xs)) =>
          val newValue = ref.updated(key, Waiting(cb :: xs))
          if (state.compareAndSet(ref, newValue)) {
            Effect[F].unit
          } else {
            aux()
          }
        case None =>
          val newValue = ref.updated(key, Waiting(cb :: Nil))
          if (state.compareAndSet(ref, newValue)) {
            // Capture only the factory outcome. Publication conflicts must not
            // be mistaken for another factory failure and published again.
            Effect[F]
              .delayAsync(f)
              .map[Result](Right(_))
              .recover { case error => Left(error) }
              .flatMap {
                case Right(value) => put(key, value)
                case Left(error)  =>
                  // A factory may already publish its failure (or race an
                  // explicit value). Preserve that entry and the factory error.
                  putEither(key, Left(error), silent = true).flatMap(_ => Effect[F].fail[Unit](error))
              }
          } else {
            aux()
          }
      }
    }
    aux()
  }

  /**
   * Completes when nobody fills `key` any more: the key has a value or a
   * failure, or it is absent. Unlike [[get]] it never adds the key.
   */
  def settled(key: K): F[Unit] = Effect[F].promise[Unit] { cb =>
    @tailrec
    def aux(): Unit = {
      val ref = state.get
      ref.get(key) match {
        case Some(Waiting(xs)) =>
          // Called with the value, the failure, or the removal of the key.
          val waiter: Promise[V] = _ => cb(Right(()))
          if (!state.compareAndSet(ref, ref.updated(key, Waiting(waiter :: xs)))) aux()
        case _ => cb(Right(()))
      }
    }
    aux()
  }

  def getImmediately(key: K): F[Option[V]] =
    Effect[F].delay {
      state.get.get(key) match {
        case Some(Settled(result)) => result.toOption
        case _                     => None
      }
    }

  def put(key: K, value: V): F[Unit] =
    putEither(key, Right(value))

  def fail(key: K, error: Throwable): F[Unit] =
    putEither(key, Left(error))

  def putEither(key: K, errorOrValue: Either[Throwable, V], silent: Boolean = false): F[Unit] =
    Effect[F].delay {
      @tailrec
      def aux(): Unit = {
        val ref = state.get
        ref.get(key) match {
          case Some(Settled(_)) if silent => () // Do nothing
          case Some(Settled(_)) =>
            throw AlreadyContainsKeyException(key)
          case Some(Waiting(callbacks)) =>
            val newValue = ref.updated(key, Settled(errorOrValue))
            if (state.compareAndSet(ref, newValue)) {
              callbacks.foreach(_(errorOrValue))
            } else {
              aux()
            }
          case None =>
            val newValue = ref.updated(key, Settled(errorOrValue))
            if (!state.compareAndSet(ref, newValue)) {
              aux()
            }
        }
      }
      aux()
    }

  def remove(key: K): F[Unit] = Effect[F].delay {
    @tailrec
    def aux(): Unit = {
      val ref        = state.get
      val value      = ref.get(key)
      val updatedRef = ref - key
      if (state.compareAndSet(ref, updatedRef)) {
        value match {
          case Some(Waiting(callbacks)) =>
            val result = Left(RemovedBeforePutException(key))
            callbacks.foreach(_(result))
          case _ => ()
        }
      } else {
        aux()
      }
    }
    aux()
  }
}

object AsyncTable {

  final case class RemovedBeforePutException(key: Any) extends Exception(s"Key '$key' removed before value was added.")

  final case class AlreadyContainsKeyException(key: Any) extends Exception(s"Already contains value for '$key'.")

  def apply[F[_]: Effect, K, V](elems: (K, V)*) =
    new AsyncTable[F, K, V](elems)

  def unsafeCreateEmpty[F[_]: Effect, K, V] =
    new AsyncTable[F, K, V](Nil)

  def empty[F[_]: Effect, K, V]: F[AsyncTable[F, K, V]] =
    Effect[F].delay(new AsyncTable[F, K, V](Nil))
}
