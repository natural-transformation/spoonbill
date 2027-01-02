package spoonbill.standalone

import java.net.{InetSocketAddress, Socket}
import java.nio.charset.StandardCharsets.US_ASCII
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.concurrent.{Await, ExecutionContext, Future}
import scala.concurrent.duration.*
import scala.util.Using
import spoonbill.data.Bytes
import spoonbill.effect.Effect
import spoonbill.effect.io.FileIO
import spoonbill.server.{HttpRequest, HttpResponse, SpoonbillService, WebSocketRequest, WebSocketResponse}
import spoonbill.web.{Headers, Response}

final class StandaloneDownloadSpec extends AnyFlatSpec with Matchers {
  private given ExecutionContext = ExecutionContext.global
  private given Effect[Future]   = Effect.futureEffect

  // The same metadata as PostService.downloadFile when uploadFile has no size.
  private val downloadHeaders = Seq(Headers.ContentType -> "text/plain", "Accept-Ranges" -> "none")

  /** Count requests actually dispatched, including any already buffered on the socket. */
  private def withDownload(fileHeaders: Seq[(String, String)])(run: Socket => Unit): Int = {
    val dispatched = new AtomicInteger()
    val file       = Files.createTempFile("spoonbill-download-", ".txt")
    try {
      Files.writeString(file, "hello")
      val service = new SpoonbillService[Future] {
        def http(request: HttpRequest[Future]): Future[HttpResponse[Future]] = {
          dispatched.incrementAndGet()
          if (request.pq.asPath.mkString == "/next") HttpResponse.ok("next")
          else FileIO.readBytes[Future, Bytes](file).map { body =>
            Response(Response.Status.Ok, body, fileHeaders, None)
          }
        }
        def ws(request: WebSocketRequest[Future]): Future[WebSocketResponse[Future]] =
          Future.failed(new IllegalStateException("Unused WebSocket"))
      }
      val server = Await.result(buildServer[Future, Array[Byte]](
        service, new InetSocketAddress("127.0.0.1", 0), gracefulShutdown = false
      ), 5.seconds)
      try Using.resource(new Socket()) { socket =>
        socket.connect(server.localAddress, 3000)
        socket.setSoTimeout(5000)
        run(socket)
      } finally Await.result(server.stopServingRequests(), 5.seconds)
      dispatched.get()
    } finally Files.deleteIfExists(file)
  }

  private def send(socket: Socket, requests: String*): Unit = {
    val wire = requests.map(request => s"$request\r\nHost: localhost\r\n\r\n").mkString
    socket.getOutputStream.write(wire.getBytes(US_ASCII))
    socket.getOutputStream.flush()
  }

  private def headers(socket: Socket): String = {
    val head = new StringBuilder
    while (!head.endsWith("\r\n\r\n") && head.length < 4096) {
      val next = socket.getInputStream.read()
      if (next < 0) fail("Connection closed before the response headers arrived")
      head.append(next.toChar)
    }
    head.toString should endWith("\r\n\r\n")
    head.toString
  }

  private def checkChunkedFile(socket: Socket): Unit = {
    send(socket, "GET /file HTTP/1.1")
    val first = headers(socket)
    first should startWith("HTTP/1.1 200 OK\r\n")
    first.split("\r\n").count(_.equalsIgnoreCase("Transfer-Encoding: chunked")) shouldBe 1
    first should not include "Content-Length:"
    val expected = "5\r\nhello\r\n0\r\n\r\n"
    new String(socket.getInputStream.readNBytes(expected.length), US_ASCII) shouldBe expected

    // A second read from the ended file fails *after* the final chunk went out.
    checkNext(socket)
  }

  private def checkNext(socket: Socket): Unit = {
    send(socket, "GET /next HTTP/1.1")
    val second = withClue("Second request: ") { headers(socket) }
    second should startWith("HTTP/1.1 200 OK\r\n")
    second should include("\r\nContent-Length: 4\r\n")
    new String(socket.getInputStream.readNBytes(4), US_ASCII) shouldBe "next"
  }

  "An explicitly chunked file" should "allow another request on the same connection" in {
    withDownload(Seq(Headers.TransferEncodingChunked))(checkChunkedFile) shouldBe 2
  }

  "A download without a size" should "use chunked framing on a persistent HTTP/1.1 connection" in {
    withDownload(downloadHeaders)(checkChunkedFile) shouldBe 2
  }

  it should "send only headers for HEAD, with the next response starting immediately after them" in {
    withDownload(downloadHeaders) { socket =>
      send(socket, "HEAD /file HTTP/1.1")
      val head = headers(socket)
      head should startWith("HTTP/1.1 200 OK\r\n")
      head should include("\r\nContent-Type: text/plain\r\n")
      head should not include "Transfer-Encoding:"
      head should not include "Content-Length:"
      checkNext(socket)
    } shouldBe 2
  }

  it should "measure an HTTP/1.0 body and close without processing a pipelined request" in {
    withDownload(downloadHeaders) { socket =>
      send(socket, "GET /file HTTP/1.0\r\nConnection: keep-alive", "GET /next HTTP/1.1")
      val head = headers(socket)
      head should startWith("HTTP/1.0 200 OK\r\n")
      head should include("\r\nConnection: close\r\n")
      head should not include "Transfer-Encoding:"
      head should include("\r\nContent-Length: 5\r\n")
      new String(socket.getInputStream.readNBytes(5), US_ASCII) shouldBe "hello"
      socket.getInputStream.read() shouldBe -1
    } shouldBe 1
  }
}
