package spoonbill.server.internal.services

import scala.concurrent.{ExecutionContext, Future}
import scala.util.control.NonFatal
import spoonbill.effect.{Effect, Reporter, Stream}

/** Akka and Pekko discard a zero-length body before materialization.
  * For a running response the winning publisher terminal event owns cleanup.
  */
private[spoonbill] final class HttpResponseSource[F[_]: Effect, A](val stream: Stream[F, A], reporter: Reporter) {
  def cancel(primary: Option[Throwable] = None): Future[Unit] = {
    def report(error: Throwable): Unit =
      if (!primary.exists(_ eq error)) SessionReporter(reporter).error("HTTP response source cleanup failed", error)

    val book = Effect.bookkeeping(Effect[F])
    try book.toFuture(book.delayAsync(stream.cancel())).recover {
      case NonFatal(error) => report(error)
    }(ExecutionContext.parasitic)
    catch {
      case NonFatal(error) => report(error); Future.unit
    }
  }
}
