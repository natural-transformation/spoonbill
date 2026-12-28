package spoonbill.zio

import _root_.zio.{Runtime, ZIO}
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets.US_ASCII
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import spoonbill.effect.{Effect, Stream}
import spoonbill.http.protocol.Http11
import spoonbill.web.Response

final class HttpResponseFramingSpec extends AnyFlatSpec with Matchers {
  private final case class WriteError(cause: Throwable)
  private type Write[A] = ZIO[Any, WriteError, A]
  private given effect: Effect[Write] = new ZioEffect[Any, WriteError](Runtime.default, WriteError.apply, _.cause)

  for ((issue, chunk, sent, cancels) <- List(("oversized", "abc", "ab", 1), ("short", "a", "a", 0))) {
    "The ZIO 1 response writer" should s"report a body that is $issue through the error channel and release it once" in {
      val source = Iterator(Some(chunk.getBytes(US_ASCII)), None)
      var canceled = 0
      val body = new Stream[Write, Array[Byte]] {
        def pull(): Write[Option[Array[Byte]]] = effect.delay(source.next())
        def cancel(): Write[Unit] = effect.delay { canceled += 1 }
      }
      val sentBytes = new ByteArrayOutputStream
      val response = Response[Stream[Write, Array[Byte]]](Response.Status.Ok, body, Nil, Some(2L))
      val transfer = new Http11[Array[Byte]].renderResponse(response).flatMap { output =>
        // As in HttpServer, recovery must see the failure to cancel a live source.
        // On ZIO 1 a defect thrown inside map bypasses this handler and either.
        effect.recoverF(output.foreach(bytes => effect.delay(sentBytes.write(bytes)))) {
          case error => output.cancel().flatMap(_ => effect.fail[Unit](error))
        }
      }
      effect.run(transfer.either) match {
        case Right(Left(WriteError(_: Http11.InvalidFraming))) => ()
        case other => fail(s"Expected a typed framing failure, got $other")
      }
      sentBytes.toString(US_ASCII) shouldBe s"HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\n$sent"
      source.hasNext shouldBe (cancels == 1) // Only the short body reached EOF.
      canceled shouldBe cancels
    }
  }
}
