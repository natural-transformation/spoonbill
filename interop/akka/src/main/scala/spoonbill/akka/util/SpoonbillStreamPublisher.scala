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

package spoonbill.akka.util

import java.util.concurrent.atomic.AtomicBoolean
import java.util.Objects
import spoonbill.akka.util.SpoonbillStreamPublisher.MultipleSubscribersProhibitedException
import spoonbill.effect.{Effect, Hub, Reporter, StateCell, Stream, StreamOperation}
import spoonbill.internal.StreamPublisherMachine
import spoonbill.server.internal.services.HttpResponseSource
import spoonbill.effect.syntax._
import org.reactivestreams.{Publisher, Subscriber, Subscription}
import scala.annotation.tailrec
import scala.concurrent.ExecutionContext
import scala.util.control.NonFatal

final class SpoonbillStreamPublisher[F[_]: Effect, T](stream: Stream[F, T], fanout: Boolean)(implicit
  ec: ExecutionContext
) extends Publisher[T] {

  private implicit val reporter: Reporter = Reporter.PrintReporter

  private val hasActualSubscriber = new AtomicBoolean(false)

  private val hub =
    if (fanout) Hub(stream, 128)
    else null

  private final class StreamSubscription(
    stream: Stream[F, T],
    subscriber: Subscriber[_ >: T],
    response: Option[HttpResponseSource[F, T]] = None
  ) extends Subscription {

    private val countdown = new Countdown[F]()
    import StreamPublisherMachine.{Command, Event, Signal}
    private val lifecycle = new StateCell(StreamPublisherMachine.initial)
    @volatile private var signal = Signal.Idle
    private def live: Boolean = StreamPublisherMachine.live(lifecycle.get)
    private def decide(event: Event): Command =
      if (!live) Command.None else lifecycle.modify(StreamPublisherMachine.step(_, event))

    private def reportRejectedDemand(): Unit = {
      val observed = signal
      if (StreamPublisherMachine.canReportDemand(lifecycle.get, observed)) {
        val event = Event.ReportDemand(observed)
        if (lifecycle.modify(StreamPublisherMachine.step(_, event)) == Command.ReportDemand) {
          try subscriber.onError(new IllegalArgumentException("Reactive Streams demand must be positive"))
          catch { case NonFatal(error) => ec.reportFailure(error) }
        }
      }
    }

    private def emit(value: T): Unit = {
      // Publish intent before rereading lifecycle. A rejecting request either
      // sees this marker or fences the call before application code starts.
      signal = Signal.Entering
      try { if (live) subscriber.onNext(value) }
      finally { signal = Signal.Idle; reportRejectedDemand() }
    }

    private def cancelRejected(): Unit = {
      val claimed = new AtomicBoolean(false)
      val task = new Runnable {
        def run(): Unit = if (claimed.compareAndSet(false, true)) {
          try {
            try countdown.unsafeAdd(1)
            finally response match {
              case Some(source) => source.publisherCancel()
              case None         => Effect[F].delayAsync(stream.cancel()).runAsyncForget
            }
          } catch { case NonFatal(error) => ec.reportFailure(error) }
        }
      }
      // A request made inside onNext cannot wait for cleanup which may itself
      // await that signal's completion. Refused scheduling still releases once.
      try ec.execute(task)
      catch { case NonFatal(_) => task.run() }
    }

    // Return the recursive effect directly. A trailing map to Unit retains
    // one Future callback per frame and unwinds them all on disconnect.
    private def loop(): F[Unit] =
      countdown.decOrLock().flatMap { _ =>
        if (!live) Effect[F].unit
        else StreamOperation.protect(stream.pull()).flatMap {
          case _ if !live => Effect[F].unit
          case Some(item) =>
            emit(item)
            loop()
          case None =>
            if (decide(Event.Complete) == Command.Complete) {
              try subscriber.onComplete()
              finally response.foreach(_.settled())
            }
            Effect[F].unit
        }
      }

    private def failed(error: Throwable): Unit =
      if (decide(Event.Fail) == Command.Fail) {
        // The failure won against disconnect. Abort the HTTP body before
        // asking for cleanup, which can itself wait for the consumer.
        try subscriber.onError(error)
        finally response.foreach(_.publisherCancel(Some(error)))
      }

    /** Establish the subscription before starting any effect. A synchronous
      * launch failure must obey the same terminal race as a failed pull.
      */
    def start(): Unit = if (live) {
      try StreamOperation.protect {
        loop().runAsync {
          case Left(error) => failed(error)
          case _ => ()
        }
      } catch { case NonFatal(error) => failed(error) }
    }

    def request(n: Long): Unit =
      if (n > 0) { if (live) countdown.unsafeAdd(n) }
      else if (decide(Event.RejectDemand) == Command.RejectDemand) {
        try reportRejectedDemand()
        finally cancelRejected()
      }

    def cancel(): Unit =
      if (decide(Event.Cancel) == Command.CancelSource) {
        // Release a loop waiting for demand; it observes stopped before pulling.
        try countdown.unsafeAdd(1)
        finally response match {
          case Some(source) => source.publisherCancel()
          case None         => stream.cancel().runAsyncForget
        }
      }
  }

  private def rejectFanoutSubscriber(subscriber: Subscriber[_ >: T], error: Throwable): Unit = {
    // Even refusal must establish the subscription before its terminal signal.
    // No Hub lane was acquired, so requests/cancellation have no resource to own.
    val subscribed = try {
      subscriber.onSubscribe(SpoonbillStreamPublisher.RejectedSubscription)
      true
    } catch {
      case NonFatal(callbackError) => ec.reportFailure(callbackError); false
    }
    if (subscribed) {
      try subscriber.onError(error)
      catch { case NonFatal(callbackError) => ec.reportFailure(callbackError) }
    }
  }

  def subscribe(subscriber: Subscriber[_ >: T]): Unit = subscribe(subscriber, None)

  private def subscribe(subscriber: Subscriber[_ >: T], response: Option[HttpResponseSource[F, T]]): Unit = {
    Objects.requireNonNull(subscriber, "subscriber")
    if (hub != null) {
      hub.newStream().runAsync {
        case Right(newStream) =>
          val subscription = new StreamSubscription(newStream, subscriber)
          subscriber.onSubscribe(subscription)
          subscription.start()
        case Left(error) => rejectFanoutSubscriber(subscriber, error)
      }
    } else {
      // Claim before application code can reenter subscribe, and atomically
      // against another thread attempting the same single-subscriber slot.
      if (!hasActualSubscriber.compareAndSet(false, true))
        throw MultipleSubscribersProhibitedException()
      val subscription = new StreamSubscription(stream, subscriber, response)
      try StreamOperation.protect(subscriber.onSubscribe(subscription))
      catch {
        case NonFatal(error) =>
          subscription.cancel()
          throw error
      }
      subscription.start()
    }
  }
}

object SpoonbillStreamPublisher {
  /** An ordinary HTTP response owns its single source through termination. */
  private[akka] def response[F[_]: Effect, T](body: HttpResponseSource[F, T])(using ExecutionContext): Publisher[T] = {
    val publisher = new SpoonbillStreamPublisher(body.stream, fanout = false)
    subscriber => {
      Objects.requireNonNull(subscriber, "subscriber")
      if (body.claim()) publisher.subscribe(subscriber, Some(body))
      else {
        subscriber.onSubscribe(RejectedSubscription)
        subscriber.onError(new IllegalStateException("Response body already claimed or released"))
      }
    }
  }

  private object RejectedSubscription extends Subscription {
    def request(n: Long): Unit = ()
    def cancel(): Unit = ()
  }

  final case class MultipleSubscribersProhibitedException()
      extends Exception("Multiple subscribers prohibited for this SpoonbillStreamPublisher")
}
