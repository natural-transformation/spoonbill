package spoonbill.http

import java.io.IOException
import java.util.concurrent.{CancellationException, TimeoutException}
import scala.concurrent.{ExecutionContext, Promise}
import scala.concurrent.duration.FiniteDuration
import spoonbill.data.BytesLike
import spoonbill.effect.{Effect, Stream, StreamOperation}
import spoonbill.effect.syntax.*
import spoonbill.web.ResponseCommitment.*

/** HTTP/1.0 cannot distinguish a failed close-delimited transfer from EOF.
  * Withhold *all* bytes until the bounded body is complete, then send its
  * measured length. Sized responses and HTTP/1.1 never enter this path.
  */
private[http] object Http10Response {
  final class Rejected(cause: Throwable) extends IOException(cause)

  def prepare[F[_], B](
    source: Stream[F, B],
    maxBytes: Int,
    timeout: FiniteDuration,
    onClose: (() => Unit) => (() => Unit),
    buffer: Http10Staging#Buffer
  )(using F: Effect[F], bytes: BytesLike[B]): F[Int] = F.delayAsync {
    // One result owns the race. A late read cannot select another response.
    // The timer only publishes a signal. Writing and cancellation always run
    // on a different executor, even for an eager Future.
    val result = Promise[Either[Throwable, Int]]()
    def expire(): Unit = {
      result.trySuccess(Left(new TimeoutException(
        s"Unsized HTTP/1.0 response exceeded http10ResponseTimeout=$timeout. Declare the exact length or use HTTP/1.1 upstream.")))
      ()
    }
    val deadline = new RequestDeadline(timeout, () => expire())
    def stop(): Unit = {
      if (!result.isCompleted)
        result.trySuccess(Left(new CancellationException("HTTP transport closed")))
      ()
    }
    val detach = onClose(() => stop())

    def collect(): F[Int] = {
      // Staging is writer bookkeeping, even when the source was built
      // with a Future hook that can reject application continuations.
      def pull() = F.delayAsync {
        if (result.isCompleted) F.fail[Option[B]](new CancellationException("HTTP response no longer needed"))
        else StreamOperation.protect(source.pull())
      }
      Stream.foldPull(pull(), Budget(maxBytes, 65536)) { (budget, chunk) =>
        if (result.isCompleted) F.fail(new CancellationException("HTTP response no longer needed"))
        else stage(budget, Some(StreamOperation.protect(bytes.length(chunk)))) match {
          case Staging.Append(next) => F.delay {
            val data = StreamOperation.protect(bytes.asBuffer(chunk).duplicate())
            if (data.remaining() != budget.bytes - next.bytes) throw new IOException("Incorrect HTTP/1.0 piece size")
            buffer.append(data, budget.bytes)
            next
          }
          case Staging.TooLarge => F.fail(new IOException(
            s"Unsized HTTP/1.0 response exceeds maxHttp10ResponseBytes=$maxBytes. Declare the exact length or use HTTP/1.1 upstream."))
          case Staging.TooManyEmpty => F.fail(new IOException("Too many empty HTTP/1.0 response pieces"))
          case Staging.Commit => F.fail(new IllegalStateException("Only EOF can commit an HTTP/1.0 body"))
        }
      }.flatMap { budget =>
        stage(budget, None) match {
          case Staging.Commit => F.delay { buffer.seal(); maxBytes - budget.bytes }
          case _ => F.fail(new IllegalStateException("Expected HTTP/1.0 EOF"))
        }
      }
    }

    def consume: F[Unit] = F.delayAsync {
      if (result.isCompleted) F.unit
      else F.delayAsync(collect()).map(value => Right(value): Either[Throwable, Int]).recover {
        case error => Left(error)
      }.flatMap(answer => F.delay {
        if (deadline.complete()) result.trySuccess(answer) else expire()
        ()
      })
    }

    F.guarantee(
      F.delay(deadline.start()) *>
        F.start(consume)(ExecutionContext.global) *>
        F.promise[Int] { resume =>
          result.future.foreach(resume)(ExecutionContext.global)
        }
    )(F.delay { deadline.close(); detach(); stop() })
  }.recoverF { case error =>
    buffer.release()
    F.fail(new Rejected(error))
  }
}
