package spoonbill.server.internal.services

import scala.concurrent.{ExecutionContext, Future}
import scala.util.{Failure, Success, Try}
import scala.util.control.NonFatal
import spoonbill.effect.{Effect, Reporter, Stream}

private[spoonbill] object HttpResponseSource {
  enum Delivery[+Reply] {
    case Empty(reply: Reply)
    case Streamed(reply: Reply)
  }
}

/** The route owns the source until it builds a response for the publisher.
  * After subscription the winning publisher terminal event owns cleanup.
  */
private[spoonbill] final class HttpResponseSource[F[_]: Effect, A](val stream: Stream[F, A], reporter: Reporter) {
  /** Ordinary routes supply exactly one final response. A rejected or
    * empty response has no subscriber to release its input. Decide before
    * starting cleanup so a failure cannot trigger a second cancellation.
    */
  def prepareFinal[Reply](status: Int)(build: => HttpResponseSource.Delivery[Reply]): Future[Reply] = {
    import HttpResponseSource.Delivery.*
    val prepared = Try {
      require(status >= 200, s"Expected a final HTTP status of at least 200, got $status")
      build
    }
    prepared match {
      case Success(Streamed(reply)) => Future.successful(reply)
      case Success(Empty(reply))    => cancel().map(_ => reply)(ExecutionContext.parasitic)
      case Failure(error)           => cancel(Some(error)).flatMap(_ => Future.failed(error))(ExecutionContext.parasitic)
    }
  }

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
