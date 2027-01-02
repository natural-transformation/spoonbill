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

import java.io.Closeable
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger, AtomicReference}
import spoonbill.effect.syntax.*
import scala.collection.mutable
import scala.concurrent.ExecutionContext
import scala.concurrent.duration.FiniteDuration

abstract class Stream[F[_]: Effect, A] { self =>

  def pull(): F[Option[A]]

  /** Ask this stream to stop and release the resources it owns.
    *
    * A resource-owning source should clean up when its own pull fails or
    * reaches EOF. Some consumers stop pulling there. Others can call
    * `cancel()` after the failed pull, and composition can forward a cancel
    * to an already ended source. Make cleanup safe to repeat and keep it
    * prompt. A consumer may wait for cancellation before it can finish.
    */
  def cancel(): F[Unit]

  /**
   * @see
   *   concat
   */
  def ++(rhs: Stream[F, A]): Stream[F, A] =
    concat(rhs)

  /** Read the left stream to EOF, then the right one. Neither side is
    * pulled again after EOF. Cancellation still goes to both streams.
    */
  def concat(rhs: Stream[F, A]): Stream[F, A] =
    StreamConcat(self, rhs)

  def collect[B](f: PartialFunction[A, B]): Stream[F, B] = new Stream[F, B] {
    val liftedF: A => Option[B] = f.lift
    def cancel(): F[Unit]       = self.cancel()
    def pull(): F[Option[B]]    = self.pull().flatMap(value => select(value)(retry(new StreamLoop)))

    private inline def select(value: Option[A])(inline miss: => F[Option[B]]): F[Option[B]] =
      value match {
        case None => Effect[F].pure(None)
        case Some(a) =>
          val result = liftedF(a)
          if (result.isEmpty) miss else Effect[F].pure(result)
      }

    // One rejected value needs only one extra frame. A second miss starts
    // a private dispatcher, reused for the rest of this pull.
    private def retry(dispatcher: => StreamLoop): F[Option[B]] = {
      val item = self.pull()
      item.flatMap { value =>
        select(value) {
          val turns = dispatcher
          turns.again(item)(retry(turns))
        }
      }
    }
  }

  def map[B](f: A => B): Stream[F, B] = new Stream[F, B] {
    def cancel(): F[Unit] = self.cancel()
    def pull(): F[Option[B]] = Effect[F]
      .map(self.pull())(maybeValue => maybeValue.map(f))
  }

  def mapAsync[B](f: A => F[B]): Stream[F, B] = new Stream[F, B] {
    def pull(): F[Option[B]] = self.pull() flatMap {
      case Some(value) => f(value).map(Some(_))
      case None        => Effect[F].pure(None)
    }
    def cancel(): F[Unit] =
      self.cancel()
  }

  /** Rotate among children one pull at a time, as in `flatMapMergeAsync`.
    * At width two, children [1a, 1b] and [2a, 2b] yield 1a, 2a, 1b, 2b.
    * Construct each child on demand. Cancellation delegates to the outer stream.
    * @param concurrency positive number of child slots
    */
  def flatMapMerge[B](concurrency: Int)(f: A => Stream[F, B]): Stream[F, B] =
    flatMapMergeAsync(concurrency)(value => Effect[F].delay(f(value)))

  def flatMapAsync[B](f: A => F[Stream[F, B]]): Stream[F, B] =
    flatMapMergeAsync(1)(f)

  /** Rotate among at most `concurrency` children, one pull at a time.
    * A finished child can be replaced on its turn. An empty replacement
    * yields to the next slot. Cancellation delegates to the outer stream.
    * @param concurrency positive number of child slots
    */
  def flatMapMergeAsync[B](concurrency: Int)(f: A => F[Stream[F, B]]): Stream[F, B] = new Stream[F, B] {
    import StreamMergeMachine.*
    private var slots   = Slots(concurrency)
    private var cursor  = 0
    private val streams = new Array[Stream[F, B]](concurrency)

    // Built-in Futures execute when constructed. Defer selection for other
    // instances so running a lazy pull twice selects two successive slots.
    def pull(): F[Option[B]] =
      if (Effect[F].isInstanceOf[Effect.BuiltinFutureEffect]) next(new StreamLoop)
      else Effect[F].delayAsync(next(new StreamLoop))

    private def next(dispatcher: => StreamLoop): F[Option[B]] = {
      def resume[T](item: F[T]): F[Option[B]] =
        if (slots.finished) Effect[F].pure(None)
        else {
          val turns = dispatcher
          turns.again(item)(next(turns))
        }

      def fill(slot: Int): F[Option[B]] = {
        val item = self.pull()
        item.flatMap {
          case Some(value) =>
            f(value).flatMap { child =>
              streams(slot) = child
              slots = slots.opened(slot)
              read(slot, Child.NewlyOpened)
            }
          case None =>
            slots = slots.exhausted
            resume(item)
        }
      }

      def read(slot: Int, child: Child): F[Option[B]] = {
        val item = streams(slot).pull()
        item.flatMap {
          case value @ Some(_) => Effect[F].pure(value)
          case None =>
            val (after, action) = slots.retired(slot, child)
            slots = after
            // Drop the reference. Only the model decides whether a slot is live.
            streams(slot) = null
            action match {
              case OnEnd.Refill  => fill(slot)
              case OnEnd.Advance => resume(item)
            }
        }
      }

      if (slots.finished) Effect[F].pure(None)
      else {
        val slot = slots.select(cursor)
        cursor = slots.following(slot)
        slots.action(slot) match {
          case Action.Fill => fill(slot)
          case Action.Read => read(slot, Child.Existing)
        }
      }
    }
    def cancel(): F[Unit] = self.cancel()
  }

  /**
   * @see
   *   flatMapConcat
   */
  def flatMap[B](f: A => Stream[F, B]): Stream[F, B] =
    flatMapMerge(1)(f)

  /** Finish each child before moving to the next outer value.
    * Children [1a, 1b] and [2a, 2b] yield 1a, 1b, 2a, 2b.
    */
  def flatMapConcat[B](f: A => Stream[F, B]): Stream[F, B] =
    flatMapMerge(1)(f)

  def foldAsync[B](default: B)(f: (B, A) => F[B]): F[B] =
    Stream.foldPull(pull(), default)(f)

  def fold[B](default: B)(f: (B, A) => B): F[B] = {
    val turns = new StreamLoop
    def aux(acc: B): F[B] = {
      val item = pull()
      Effect[F].flatMap(item) {
        case Some(value) =>
          val next = f(acc, value)
          turns.again(item)(aux(next))
        case None => Effect[F].pure(acc)
      }
    }
    aux(default)
  }

  /**
   * React on values of the stream keeping it the same. Useful when you want to
   * track progress of downloading.
   *
   * {{{
   *   file
   *     .over(0L) {
   *       case (acc, chunk) =>
   *         val loaded = chunk.fold(acc)(_.length.toLong + acc)
   *         showProgress(loaded, file.bytesLength)
   *     }
   *     .to(s3bucket("my-large-file"))
   * }}}
   */
  def over[B](default: B)(f: (B, Option[A]) => F[B]): Stream[F, A] = new Stream[F, A] {
    var state: B = default
    def pull(): F[Option[A]] = self
      .pull()
      .flatMap { maybeValue =>
        f(state, maybeValue) map { newState =>
          state = newState
          maybeValue
        }
      }
    def cancel(): F[Unit] = self.cancel()
  }

  def tap[U](f: A => F[U]): Stream[F, A] = new Stream[F, A] {
    def pull(): F[Option[A]] = self
      .pull()
      .flatMap {
        case None                     => Effect[F].none
        case maybeValue @ Some(value) => f(value).as(maybeValue)
      }
    def cancel(): F[Unit] = self.cancel()
  }

  def to[U](f: Stream[F, A] => F[U]): F[U] =
    f(this)

  /**
   * Sort elements of the stream between "racks".
   *
   * {{{
   *   val List(girls, boys, queers) = persons.sort(3) {
   *     case person if person.isFemale => 0
   *     case person if person.isMale => 1
   *     case person => 2
   *   }
   * }}}
   *
   * @param numRacks
   *   Number of racks.
   * @param f
   *   Takes element of the stream return number of rack.
   * @return
   *   List of streams appropriate to racks.
   */
  def sort(numRacks: Int)(f: A => Int): List[Stream[F, A]] = sort(numRacks, 128)(f)

  /** FIFO partitioning with a positive capacity per rack. Overflow fails every
    * rack with [[StreamSortOverflowException]], carrying only rack/capacity
    * metadata. Explicit or native pull cancellation stops the whole partition;
    * upstream cleanup starts without joining user finalizers.
    */
  def sort(numRacks: Int, capacityPerRack: Int)(f: A => Int): List[Stream[F, A]] = {
    require(numRacks >= 0, "Number of stream racks must not be negative")
    require(capacityPerRack > 0, "Stream rack capacity must be positive")
    if (numRacks == 0) Nil
    else {
      val lanes = Vector.fill(numRacks)(new StreamRoutingMachine.Lane)
      val runtime = StreamRoutingRuntime(self, StreamRoutingMachine.Mode.Partition, capacityPerRack, lanes, Some(f))
      lanes.map(runtime.stream).toList
    }
  }

  /**
   * Observe this wrapper's terminal outcome: EOF succeeds, a failed read fails,
   * and explicit cancellation fails with CancellationException. The first
   * outcome is replayed to every observer. Canceling an individual pull effect
   * does not by itself mean that the stream has been consumed.
   */
  def handleConsumed: (F[Unit], Stream[F, A]) = {
    case class Completion(
      state: CompletionLatchMachine.State,
      result: Option[Either[Throwable, Unit]] = None,
      callbacks: List[Effect.Promise[Unit]] = Nil
    )
    val monitor = new Object
    var completion = Completion(CompletionLatchMachine.State.Pending)
    def complete(result: Either[Throwable, Unit]): Unit = {
      val notify = monitor.synchronized {
        val current = completion
        val (next, command) = CompletionLatchMachine.step(current.state, CompletionLatchMachine.Event.Complete)
        if (command == CompletionLatchMachine.Command.Publish) {
          completion = Completion(next, Some(result))
          current.callbacks
        } else Nil
      }
      notify.foreach(_(result))
    }
    val handler = Effect[F].promise[Unit] { cb =>
      val ready = monitor.synchronized {
        val current = completion
        val (next, command) = CompletionLatchMachine.step(current.state, CompletionLatchMachine.Event.Observe)
        if (command == CompletionLatchMachine.Command.Register) {
          completion = current.copy(state = next, callbacks = cb :: current.callbacks)
          None
        } else current.result
      }
      ready.foreach(cb)
    }
    val downstream = new Stream[F, A] {
      def pull(): F[Option[A]] = Effect[F].delayAsync(self.pull()).recoverF { case error =>
        Effect[F].delay(complete(Left(error))).flatMap(_ => Effect[F].fail(error))
      }.map {
        case None =>
          complete(Right(()))
          None
        case maybeItem => maybeItem
      }
      def cancel(): F[Unit] =
        Effect[F].delay(complete(Left(new CancellationException("Stream canceled before consumption completed"))))
          .flatMap(_ => Effect[F].delayAsync(self.cancel()))
    }
    (handler, downstream)
  }

  def foreach(f: A => F[Unit]): F[Unit] =
    Stream.foreachPull(pull())(f)

  /** Eager bounded batching. Accepted data drains before EOF/failure. Any
    * explicit or native pull cancellation stops the whole operator, settles
    * pending batches and starts upstream cleanup without joining it.
    */
  def buffer(duration: FiniteDuration, maxSize: Int = 16)(implicit
    scheduler: Scheduler[F], ec: ExecutionContext, reporter: Reporter
  ): Stream[F, Seq[A]] =
    new StreamBufferRuntime(self, duration, maxSize, job => scheduler.unsafeScheduleOnce(duration)(job()))
}

object Stream {

  /** Construct one source, on the first executed pull. Put the entire
    * acquisition here, including creation of an eager effect such as Future.
    * A failed factory is never retried. Pulls see [[StreamOpeningException]]
    * with the original cause. The inner stream retains responsibility for
    * closing on EOF and read failure and defines whether reads may overlap.
    *
    * Cancel before the first pull prevents acquisition. Later cancellation
    * waits for any pending opening, calls the inner cancel at most once and
    * replays its outcome. A read that loses to cancellation fails with
    * `CancellationException`, even if the inner source returned EOF.
    *
    * Interrupting a caller does not cancel the stream. Its owner must still
    * run `cancel()`. Bound the factory and release themselves. Neither may
    * await cancellation of this same stream. A factory must clean up any
    * resource it cannot hand over. Custom workers must return failures
    * through the effect, including linkage and stack errors from codecs.
    * A synchronous InterruptedException becomes InterruptedIOException.
    * Native cancellation of the calling fiber remains a separate signal.
    */
  def onFirstPull[F[_]: Effect, A](open: => F[Stream[F, A]]): Stream[F, A] =
    new FirstPullStream(() => open)

  /** The consumer supplies the effect that drives the loop. Each pull
    * still runs with the source's own effect and instrumentation.
    */
  private[spoonbill] def foldPull[F[_], A, B](pull: => F[Option[A]], default: B)(
    f: (B, A) => F[B]
  )(using F: Effect[F]): F[B] = {
    val turns = new StreamLoop
    def loop(acc: B): F[B] = {
      val item = pull
      F.flatMap(item) {
        case Some(value) => F.flatMap(f(acc, value))(next => turns.again(item)(loop(next)))
        case None        => F.pure(acc)
      }
    }
    loop(default)
  }

  // FileIO also uses this loop, with each pull suspended by the sink's effect.
  private[effect] def foreachPull[F[_], A](pull: => F[Option[A]])(f: A => F[Unit])(using F: Effect[F]): F[Unit] = {
    val turns = new StreamLoop
    def loop(): F[Unit] = {
      val item = pull
      F.flatMap(item) {
        case Some(value) => F.flatMap(f(value))(_ => turns.again(item)(loop()))
        case None        => F.unit
      }
    }
    loop()
  }

  implicit class SpoonbillUnchunkExtension[F[_]: Effect, A](stream: Stream[F, Seq[A]]) {

    /**
     * Flatten Stream of any collection to single elements
     * @return
     */
    def unchunk: Stream[F, A] = stream.flatMapAsync(chunk => Stream.emits(chunk).mat())

  }

  def endless[F[_]: Effect, T]: Stream[F, T] =
    new Stream[F, T] {
      def pull(): F[Option[T]] = Effect[F].never
      def cancel(): F[Unit]    = Effect[F].unit
    }

  def empty[F[_]: Effect, T]: Stream[F, T] =
    new Stream[F, T] {
      def pull(): F[Option[T]] = Effect[F].pure(Option.empty[T])
      def cancel(): F[Unit]    = Effect[F].unit
    }

  def apply[T](xs: T*): Template[T] = emits(xs)

  def emits[T](xs: Seq[T]): Stream.Template[T] = new Template[T] {
    def mat[F[_]: Effect](): F[Stream[F, T]] = Effect[F].delay {
      new Stream[F, T] {
        // Each materialization owns its cursor. Indexing and measuring a
        // linked sequence on every pull would repeatedly walk the prefix.
        private val items = xs.iterator
        private var canceled = false
        def pull(): F[Option[T]] = Effect[F].delay {
          if (canceled) None else items.nextOption()
        }
        def cancel(): F[Unit] = Effect[F].delay {
          canceled = true
        }
      }
    }
  }

//  TODO this implementation doesn't work properly
//  /**
//    * Immediately gives same stream as `eventuallyStream`.
//    */
//  def proxy[F[_]: Effect, T](eventuallyStream: F[Stream[F, T]]): Stream[F, T] = {
//    new Stream[F, T] {
//      def pull(): F[Option[T]] = Effect[F].flatMap(eventuallyStream)(_.pull())
//      def cancel(): F[Unit] = Effect[F].flatMap(eventuallyStream)(_.cancel())
//    }
//  }

  def unfold[F[_]: Effect, S, T](default: S, doCancel: Option[() => F[Unit]] = None)(
    loop: S => F[(S, Option[T])]
  ): Stream[F, T] =
    new Stream[F, T] {
      @volatile private var state = default
      def pull(): F[Option[T]] = loop(state).map {
        case (newState, None) =>
          state = newState
          None
        case (newState, maybeElem) =>
          state = newState
          maybeElem
      }
      def cancel(): F[Unit] =
        doCancel.fold(Effect[F].unit)(_.apply())
    }

  /** Acquisition starts with the returned effect. To defer it until a
    * consumer reads, pass the entire call by name to [[onFirstPull]].
    * The source calls `close()` at EOF and when it handles a failure of the
    * effect returned by `loop`. Cancellation calls `close()` again, even if
    * a failed pull has already closed the resource. Supply a `Closeable`
    * that tolerates another close.
    */
  def unfoldResource[F[_]: Effect, R <: Closeable, S, T](
    create: => F[R],
    default: S,
    loop: (R, S) => F[(S, Option[T])]
  ): F[Stream[F, T]] =
    create.map { resource =>
      new Stream[F, T] {
        @volatile private var state = default
        def pull(): F[Option[T]] = loop(resource, state).map {
          case (newState, None) =>
            state = newState
            resource.close()
            None
          case (newState, maybeElem) =>
            state = newState
            maybeElem
        }.recover { case error =>
          resource.close()
          throw error
        }

        def cancel(): F[Unit] = Effect[F].delay {
          resource.close()
        }
      }
    }

  trait Template[A] {
    def mat[F[_]: Effect](): F[Stream[F, A]]
  }
}
