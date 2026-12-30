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

import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicReference
import scala.annotation.tailrec
import spoonbill.effect.AsyncTable.{AlreadyContainsKeyException, RemovedBeforePutException}
import spoonbill.effect.Effect.Promise
import spoonbill.effect.syntax._

final class AsyncTable[F[_]: Effect, K, V](elems: Seq[(K, V)]) {

  private type Callbacks = List[Promise[V]]
  private type Result    = Either[Throwable, V]

  private final class Fill
  private enum Slot {
    case Waiting(callbacks: Callbacks, owner: Option[Fill])
    // An explicit publication can beat a factory. Only that factory
    // should see a conflict. An older, removed fill has no claim here.
    case Settled(result: Result, displaced: Option[Fill] = None)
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
        case Some(Settled(value, _)) => cb(value)
        case Some(Waiting(xs, owner)) =>
          val newValue = ref.updated(key, Waiting(cb :: xs, owner))
          if (!state.compareAndSet(ref, newValue)) {
            aux()
          }
        case None =>
          val newValue = ref.updated(key, Waiting(cb :: Nil, None))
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
    *
    * If the factory exits without publishing, pending and later readers
    * receive the same cancellation failure until the key is removed.
    * Removal revokes this fill. A late completion cannot recreate the key
    * or answer a replacement's readers.
    *
    * An explicit publication wins over a concurrent fill. Registration
    * then fails with a conflict on factory success or keeps the factory's
    * own failure. On Cats Effect 2 and Monix the explicit answer may
    * already have reached the caller.
    */
  def getFill(key: K)(f: => F[V]): F[V] = Effect[F].promiseF[V] { cb =>
    @tailrec
    def aux(): F[Unit] = {
      val ref = state.get
      ref.get(key) match {
        case Some(Settled(value, _)) =>
          Effect[F].delay(cb(value))
        case Some(Waiting(xs, owner)) =>
          val newValue = ref.updated(key, Waiting(cb :: xs, owner))
          if (state.compareAndSet(ref, newValue)) {
            Effect[F].unit
          } else {
            aux()
          }
        case None =>
          val owner = new Fill
          val next  = ref.updated(key, Waiting(cb :: Nil, Some(owner)))
          if (state.compareAndSet(ref, next)) fill(key, owner)(f)
          else aux()
      }
    }
    aux()
  }

  private def fill(key: K, owner: Fill)(factory: => F[V]): F[Unit] = {
    val claim = Some(owner)
    val book  = Effect.bookkeeping(Effect[F])
    // Install cleanup inside promiseF registration. A canceled caller on
    // CE2 or Monix can leave while this factory is still working.
    book.guarantee {
      val work = book.map(Effect[F].delayAsync(factory))(value => Right(value): Result)
      book.flatMap(book.recover(work) { case error => Left(error) }) { result =>
        // Publication conflicts are not factory failures.
        val sent = book.delay(publish(key, result, claim, silent = result.isLeft))
        book.flatMap(sent)(_ => result.fold(book.fail[Unit], _ => book.unit))
      }
    }(book.delay {
      // Native interruption can bypass recovery. Only an outstanding
      // claim may publish a fallback, even if the key has been reused.
      publish(key, Left(new CancellationException("AsyncTable fill canceled")), claim, silent = true)
    })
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
        case Some(Waiting(xs, owner)) =>
          // Called with the value, the failure, or the removal of the key.
          val waiter: Promise[V] = _ => cb(Right(()))
          if (!state.compareAndSet(ref, ref.updated(key, Waiting(waiter :: xs, owner)))) aux()
        case _ => cb(Right(()))
      }
    }
    aux()
  }

  def getImmediately(key: K): F[Option[V]] =
    Effect[F].delay {
      state.get.get(key) match {
        case Some(Settled(result, _)) => result.toOption
        case _                     => None
      }
    }

  def put(key: K, value: V): F[Unit] =
    putEither(key, Right(value))

  def fail(key: K, error: Throwable): F[Unit] =
    putEither(key, Left(error))

  def putEither(key: K, errorOrValue: Either[Throwable, V], silent: Boolean = false): F[Unit] =
    Effect[F].delay(publish(key, errorOrValue, None, silent))

  // An explicit put can settle any current entry. A factory and its
  // finalizer can settle only the exact entry that granted the fill.
  @tailrec private def publish(key: K, result: => Result, claim: Option[Fill], silent: Boolean): Unit = {
    val ref = state.get()
    ref.get(key) match {
      case Some(Waiting(callbacks, owner)) if claim.isEmpty || owner == claim =>
        val answer = result
        val next   = ref.updated(key, Settled(answer, if (claim.isEmpty) owner else None))
        if (state.compareAndSet(ref, next)) callbacks.foreach(_(answer))
        else publish(key, answer, claim, silent)
      case Some(Settled(answer, displaced)) if claim.isDefined && displaced == claim =>
        // The displaced factory is now leaving. Forget its identity while
        // preserving the winner, even on an interrupted factory.
        if (!state.compareAndSet(ref, ref.updated(key, Settled(answer)))) publish(key, result, claim, silent)
        else if (!silent) throw AlreadyContainsKeyException(key)
      case Some(Settled(_, _)) if claim.isEmpty && !silent => throw AlreadyContainsKeyException(key)
      case None if claim.isEmpty =>
        if (!state.compareAndSet(ref, ref.updated(key, Settled(result)))) publish(key, result, claim, silent)
      case _ => ()
    }
  }

  def remove(key: K): F[Unit] = Effect[F].delay {
    @tailrec
    def aux(): Unit = {
      val ref        = state.get
      val value      = ref.get(key)
      val updatedRef = ref - key
      if (state.compareAndSet(ref, updatedRef)) {
        value match {
          case Some(Waiting(callbacks, _)) =>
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
