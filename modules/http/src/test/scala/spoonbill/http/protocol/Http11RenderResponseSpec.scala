package spoonbill.http.protocol

import java.io.IOException
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.concurrent.{Await, Future, Promise}
import scala.concurrent.duration.*
import spoonbill.data.{Bytes, BytesLike}
import spoonbill.effect.{Decoder, Effect, Stream}
import spoonbill.web.{Headers, Request, Response}
import ResponseFramingMachine.Version

final class Http11RenderResponseSpec extends AnyFlatSpec with Matchers {
  private val http = new Http11[Bytes]
  private def await[A](future: Future[A]): A = Await.result(future, 5.seconds)
  private def bytes(text: String): Bytes = BytesLike[Bytes].utf8(text)
  private def wire(stream: Stream[Future, Bytes]): String = await(stream.fold(Bytes.empty)(_ ++ _)).asUtf8String

  // An output such as a file cannot be pulled again once EOF has closed it.
  private final class Source(chunks: String*) extends Stream[Future, Bytes] {
    private val replies = chunks.iterator.map(text => Some(bytes(text))) ++ Iterator.single(None)
    var pulls = 0
    var cancels = 0
    def pull(): Future[Option[Bytes]] = { pulls += 1; Future.successful(replies.next()) }
    def cancel(): Future[Unit] = { cancels += 1; Future.unit }
  }

  private def render(
    body: Stream[Future, Bytes],
    status: Response.Status = Response.Status.Ok,
    length: Option[Long] = None,
    fields: Seq[(String, String)] = Nil,
    method: Request.Method = Request.Method.Get,
    version: Version = Version.Http11,
    close: Boolean = false
  ) = await(http.renderFor(Response(status, body, fields, length), method, version, close))

  "Response output" should "send unsized data in byte-counted chunks with exactly one end marker" in {
    for (fields <- List(Nil, Seq("tRaNsFeR-eNcOdInG" -> " ChUnKeD "))) {
      val source = new Source("", "日本", "", "0123456789", "")
      val result = render(source, fields = fields)
      source.pulls shouldBe 0
      result.last shouldBe false
      wire(result.bytes) shouldBe
        "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n6\r\n日本\r\na\r\n0123456789\r\n0\r\n\r\n"
      await(result.bytes.pull()) shouldBe None
      await(result.bytes.cancel())
      source.pulls shouldBe 6
      source.cancels shouldBe 0
    }
  }

  it should "keep the public request decoder, parser and response header hooks in the call path" in {
    val customized = new Http11[Bytes] {
      override def parseRequest(all: Bytes, end: Long): (Bytes, Request[Unit]) = {
        val (tail, request) = super.parseRequest(all, end)
        (tail, request.withHeader("X-Parsed", "yes"))
      }
      override def decodeRequest(buffer: Bytes, input: Bytes): (Bytes, Decoder.Action[Bytes, Request[Unit]]) = {
        val (pending, action) = super.decodeRequest(buffer, input)
        action match {
          case Decoder.Action.Fork(req, tail) => (pending, Decoder.Action.Fork(req.withHeader("X-Decoded", "yes"), tail))
          case _ => (pending, action)
        }
      }
      override def renderResponseHeader(status: Response.Status, fields: Seq[(String, String)]): String =
        super.renderResponseHeader(status, fields :+ ("X-Rendered" -> "yes"))
    }
    val raw = await(Stream(bytes("GET / HTTP/1.1\r\n\r\n")).mat[Future]())
    val request = await(customized.decodeRequest(Decoder(raw)).pull()).get
    request.header("X-Parsed") shouldBe Some("yes")
    request.header("X-Decoded") shouldBe Some("yes")
    val response = Response[Stream[Future, Bytes]](Response.Status.Ok, new Source(), Nil, Some(0L))
    wire(await(customized.renderResponse(response))) should include("X-Rendered: yes\r\n")
  }

  it should "render an empty body and a long run of empty values without recursive pulls" in {
    for (count <- Seq(0, 50000)) {
      val source = await(Stream.emits(Vector.fill(count)(Bytes.empty)).mat[Future]())
      val output = await(http.renderResponse(Response(Response.Status.Ok, source, Nil, None)))
      val expected = "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n0\r\n\r\n"
      await(output.fold(0L)(_ + _.length)) shouldBe expected.length.toLong
    }
    wire(render(new Source()).bytes) shouldBe "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n0\r\n\r\n"
  }

  it should "cancel an unused body once without pulling or emitting a terminator" in {
    for ((method, status, expected) <- Seq(
      (Request.Method.Head, Response.Status.Ok, "200 OK"),
      (Request.Method.Get, Response.Status(103, "Early Hints"), "103 Early Hints"),
      (Request.Method.Get, Response.Status(204, "No Content"), "204 No Content"),
      (Request.Method.Get, Response.Status.ResetContent, "205 Reset Content\r\nContent-Length: 0"),
      (Request.Method.Get, Response.Status(304, "Not Modified"), "304 Not Modified")
    )) {
      val source = new Source("must not be pulled")
      val output = render(source, status, fields = Seq(Headers.TransferEncodingChunked), method = method).bytes
      wire(output) shouldBe s"HTTP/1.1 $expected\r\n\r\n"
      await(output.cancel())
      await(output.pull()) shouldBe None
      source.pulls shouldBe 0
      source.cancels shouldBe 1
    }
  }

  it should "retain representation lengths only for HEAD and 304" in {
    wire(render(new Source(), method = Request.Method.Head, length = Some(10)).bytes) shouldBe
      "HTTP/1.1 200 OK\r\nContent-Length: 10\r\n\r\n"
    wire(render(new Source(), Response.Status(304, "Not Modified"), Some(10)).bytes) shouldBe
      "HTTP/1.1 304 Not Modified\r\nContent-Length: 10\r\n\r\n"
    wire(render(new Source(), Response.Status(204, "No Content"), Some(0)).bytes) shouldBe
      "HTTP/1.1 204 No Content\r\n\r\n"
  }

  it should "leave protocol switches and successful CONNECT tunnels unframed" in {
    val switching = render(new Source("frames"), Response.Status.SwitchingProtocols, Some(0),
      Seq(Headers.ConnectionUpgrade, Headers.UpgradeWebSocket))
    switching.last shouldBe true
    wire(switching.bytes) shouldBe "HTTP/1.1 101 Switching Protocols\r\nConnection: Upgrade\r\nUpgrade: websocket\r\n\r\nframes"
    val tunnel = render(new Source("raw"), method = Request.Method.Connect)
    tunnel.last shouldBe true
    wire(tunnel.bytes) shouldBe "HTTP/1.1 200 OK\r\n\r\nraw"
  }

  it should "retain the request version per decoded head without exposing synthetic fields" in {
    val input = await(Stream(bytes("GET / HTTP/1.1\r\n\r\nHEAD / HTTP/1."), bytes("0\r\n\r\n")).mat[Future]())
    val requests = http.decodeIncoming(Decoder(input), () => (), () => ())
    await(requests.pull()).get.version shouldBe Version.Http11
    val second = await(requests.pull()).get
    second.version shouldBe Version.Http10
    second.request.method shouldBe Request.Method.Head
    second.request.headers shouldBe empty
  }

  it should "measure HTTP/1.0 before writing bytes and still honor an HTTP/1.1 close request" in {
    val old = render(new Source("one", "", "two"), version = Version.Http10,
      fields = Seq(Headers.TransferEncodingChunked, Headers.Connection -> "keep-alive"))
    old.last shouldBe true
    wire(old.bytes) shouldBe "HTTP/1.0 200 OK\r\nContent-Length: 6\r\nConnection: close\r\n\r\nonetwo"
    val last = render(new Source("ok"), length = Some(2), close = true)
    last.last shouldBe true
    wire(last.bytes) shouldBe "HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nok"
  }

  it should "normalize a single length and refuse conflicting or unsupported framing before sending the head" in {
    wire(render(new Source("ok"), fields = Seq("content-length" -> "2"), length = Some(2)).bytes) shouldBe
      "HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok"
    for (fields <- Seq(
      Seq(Headers.TransferEncodingChunked),
      Seq("content-length" -> "3"),
      Seq("content-length" -> "2", Headers.ContentLength -> "2"),
      Seq("content-length" -> "2\r\n")
    )) {
      val source = new Source("ok")
      an[IllegalArgumentException] should be thrownBy render(source, fields = fields, length = Some(2))
      source.pulls shouldBe 0
    }
    an[IllegalArgumentException] should be thrownBy render(new Source(), length = Some(-1))
    // Without a length, so that only the unknown coding can be the reason.
    an[IllegalArgumentException] should be thrownBy render(new Source(), fields = Seq(Headers.TransferEncoding -> "gzip"))
    val overflow = intercept[Http11.InvalidFraming] {
      render(new Source(), fields = Seq(Headers.ContentLength -> "9223372036854775808"))
    }
    overflow.getMessage shouldBe "Invalid response Content-Length"
  }

  it should "validate original framing and connection fields before normalizing them" in {
    // These non-ASCII names compare equal under equalsIgnoreCase.
    for ((name, value) <- Seq("Transfer-Encod\u0130ng" -> "chunked", "Connect\u0131on" -> "close",
        Headers.Connection -> "close\r\n")) {
      an[IllegalArgumentException] should be thrownBy render(new Source(), fields = Seq(name -> value), close = true)
    }
  }

  it should "keep a mismatched fixed response visibly incomplete" in {
    for ((chunks, sent) <- Seq(Seq("a") -> "a", Seq("abc") -> "", Seq("ab", "c") -> "", Seq("a", "bcd", "e") -> "a")) {
      val source = new Source(chunks*)
      val output = render(source, length = Some(2)).bytes
      var bytes  = Bytes.empty
      an[Http11.InvalidFraming] should be thrownBy await(output.foreach { chunk => bytes = bytes ++ chunk; Future.unit })
      bytes.asUtf8String shouldBe s"HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\n$sent"
      await(output.cancel())
      // A short body has already ended. A longer one still owns its source.
      source.cancels shouldBe (if (chunks == Seq("a")) 0 else 1)
    }
  }

  it should "suppress a declared zero length and release exactly once without pulling" in {
    val source = new Source("extra", "unread")
    val output = render(source, length = Some(0L)).bytes
    await(output.pull()).get.asUtf8String shouldBe "HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n"
    await(output.pull()) shouldBe None
    await(output.cancel())
    await(output.pull()) shouldBe None
    await(output.cancel())
    source.pulls shouldBe 0
    source.cancels shouldBe 1
  }

  it should "keep cleanup reachable after a built-in Future hook begins throwing" in {
    var refusing = false
    given Effect[Future] = Effect.future(Effect.FutureInstrumentation(
      continuation = Some(() => if (refusing) throw new IllegalStateException("refused"))))
    for (length <- List(None, Some(1L), Some(0L))) {
      refusing = false
      val source = new Source("x")
      val output = await(http.renderResponse[Future](Response(Response.Status.Ok, source, Nil, length)))
      await(output.pull())
      refusing = true
      if (length.contains(0L)) await(output.pull()) shouldBe None
      await(output.cancel())
      await(output.cancel())
      source.cancels shouldBe 1
    }
  }

  it should "cancel while a pull is pending without publishing a late final chunk" in {
    val pending = Promise[Option[Bytes]]()
    var canceled = 0
    val source = new Stream[Future, Bytes] {
      def pull(): Future[Option[Bytes]] = pending.future
      def cancel(): Future[Unit] = { canceled += 1; Future.unit }
    }
    val output = render(source).bytes
    await(output.pull()).get.asAsciiString should startWith("HTTP/1.1 200")
    val waiting = output.pull()
    waiting.isCompleted shouldBe false
    await(output.cancel())
    pending.success(None)
    await(waiting) shouldBe None
    await(output.pull()) shouldBe None
    canceled shouldBe 1
  }

  it should "carry a failed pull to the writer without producing a final chunk" in {
    val lost = new IOException("source failed")
    var canceled = 0
    val source = new Stream[Future, Bytes] {
      def pull(): Future[Option[Bytes]] = Future.failed(lost)
      def cancel(): Future[Unit] = { canceled += 1; Future.unit }
    }
    val output = render(source).bytes
    await(output.pull())
    await(output.pull().failed) should be theSameInstanceAs lost
    await(output.cancel())
    await(output.cancel())
    canceled shouldBe 1
  }
}
