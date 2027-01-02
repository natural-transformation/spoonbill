package spoonbill.server.internal.services

import scala.concurrent.{ExecutionContext, Future}
import scala.util.{Failure, Success, Try}
import scala.util.control.NonFatal
import spoonbill.effect.{Effect, Reporter, Stream, StreamOperation}
import spoonbill.web.ResponseCommitment

private[spoonbill] object HttpResponseSource {
  enum Delivery[+Reply] {
    case Empty(reply: Reply)
    case Streamed(reply: Reply)
  }
}

/** The route owns the source until it builds a response for the publisher.
  * After subscription the winning publisher terminal event owns cleanup.
  */
private[spoonbill] final class HttpResponseSource[F[_]: Effect, A](
  val stream: Stream[F, A],
  reporter: Reporter,
  invocation: Option[HttpConnection.Invocation] = None
) {
  def claim(): Boolean = invocation.forall(_.claim())
  def settled(): Unit = invocation.foreach(_.settled())

  // The host logs pull failures. Only distinct release failures are
  // reported here. Settlement follows the actual release callback.
  def publisherCancel(primary: Option[Throwable] = None): Unit =
    cancel(primary).onComplete(_ => settled())(ExecutionContext.parasitic)

  /** Ordinary routes supply exactly one final response. A rejected or
    * empty response has no subscriber to release its input. Decide before
    * starting cleanup so a failure cannot trigger a second cancellation.
    */
  def prepareFinal[Reply](status: Int)(build: => HttpResponseSource.Delivery[Reply]): Future[Reply] = {
    import HttpResponseSource.Delivery.*
    val prepared = Try {
      require(ResponseCommitment.isFinal(status), s"Expected a final HTTP status from 200 through 599, got $status")
      StreamOperation.protect(build)
    }
    prepared match {
      case Success(Streamed(reply)) =>
        if (invocation.forall(_.offer(() => cancel()))) Future.successful(reply)
        else {
          // A route wrapper invoked this service again. This second body
          // has no subscription right and must not claim the first slot.
          val error = new IllegalStateException("HTTP invocation already answered")
          cancel(Some(error)).flatMap(_ => Future.failed(error))(ExecutionContext.parasitic)
        }
      case Success(Empty(reply))    => cancel().map(_ => reply)(ExecutionContext.parasitic)
      case Failure(error)           => cancel(Some(error)).flatMap(_ => Future.failed(error))(ExecutionContext.parasitic)
    }
  }

  def cancel(primary: Option[Throwable] = None): Future[Unit] = {
    def report(error: Throwable): Unit =
      if (!primary.exists(_ eq error)) {
        try StreamOperation.protect(reporter.error("HTTP response source cleanup failed", error))
        catch { case NonFatal(_) => () }
      }

    val book = Effect.bookkeeping(Effect[F])
    try StreamOperation.protect(book.toFuture(book.delayAsync(StreamOperation.protect(stream.cancel())))).recover {
      case error => report(error)
    }(ExecutionContext.parasitic)
    catch {
      case NonFatal(error) => report(error); Future.unit
    }
  }
}
