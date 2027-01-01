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

package spoonbill.pekko

import spoonbill.data.BytesLike
import spoonbill.effect.{Effect, Stream}
import spoonbill.pekko.util.{SpoonbillStreamPublisher, SpoonbillStreamSubscriber, PekkoByteStringBytesLike}
import org.apache.pekko.NotUsed
import org.apache.pekko.stream.OverflowStrategy
import org.apache.pekko.stream.scaladsl.{Sink, Source}
import org.apache.pekko.util.ByteString
import org.reactivestreams.Publisher
import scala.concurrent.ExecutionContext

object instances {

  implicit final class SinkCompanionOps(value: Sink.type) {
    def spoonbillStream[F[_]: Effect, T]: Sink[T, Stream[F, T]] = {
      val subscriber = new SpoonbillStreamSubscriber[F, T]()
      Sink
        .fromSubscriber(subscriber)
        .mapMaterializedValue(_ => subscriber)
    }
  }

  implicit final class StreamCompanionOps(value: Stream.type) {
    def fromPublisher[F[_]: Effect, T](publisher: Publisher[T]): Stream[F, T] = {
      val result = new SpoonbillStreamSubscriber[F, T]()
      publisher.subscribe(result)
      result
    }
  }

  implicit final class SpoonbillStreamsOps[F[_]: Effect, T](stream: Stream[F, T]) {

    /**
     * Converts a Spoonbill [[spoonbill.effect.Stream]] to a [[Publisher]].
     * The publisher does not call `stream.cancel()` when a pull fails.
     * The source must release its resources on failure.
     *
     * If `fanout` is `true`, the `Publisher` will support multiple
     * `Subscriber`s. Each subscriber has a lossless buffer of 128 elements;
     * a full buffer backpressures the shared upstream reader. Canceling one
     * subscriber detaches it without canceling the remaining subscribers.
     * After the shared stream terminates, a new subscriber receives an inert
     * subscription followed by an error; terminated streams do not replay values.
     *
     * If `fanout` is `false` then the `Publisher` will only support a single
     * `Subscriber` and reject any additional `Subscriber`s with
     * [[spoonbill.pekko.util.SpoonbillStreamPublisher.MultipleSubscribersProhibitedException]].
     */
    def asPublisher(fanout: Boolean = false)(implicit ec: ExecutionContext): Publisher[T] =
      new SpoonbillStreamPublisher(stream, fanout)

    /** A single-subscriber source. A failed pull ends the source without
      * calling `stream.cancel()`. The stream must clean up on failure.
      */
    def asPekkoSource(implicit ec: ExecutionContext): Source[T, NotUsed] = {
      val publisher = new SpoonbillStreamPublisher(stream, fanout = false)
      Source.fromPublisher(publisher)
    }
  }

  implicit final val pekkoByteStringBytesLike: BytesLike[ByteString] =
    new PekkoByteStringBytesLike()
}
