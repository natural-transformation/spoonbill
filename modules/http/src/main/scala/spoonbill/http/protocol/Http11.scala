package spoonbill.http.protocol

import scala.collection.mutable
import scala.concurrent.ExecutionContext
import scala.concurrent.duration.*
import spoonbill.effect.io.ExactLength
import spoonbill.http.{Http10Response, Http10Staging, HttpServer}
import spoonbill.data.BytesLike
import spoonbill.data.syntax._
import spoonbill.effect.{Decoder, Effect, StateCell, Stream}
import spoonbill.effect.syntax._
import spoonbill.web.{Headers, PathAndQuery, Request, Response}
import spoonbill.web.Response.Status

class Http11[B: BytesLike](
  maxRequestHeaderBytes: Int = 16 * 1024,
  maxChunkLineBytes: Int = 1024,
  maxTrailerBytes: Int = 16 * 1024,
  maxResponseHeaderBytes: Int = 16 * 1024
) {

  require(maxRequestHeaderBytes >= 4, "maxRequestHeaderBytes must include the four-byte header delimiter")
  require(maxResponseHeaderBytes >= 4, "maxResponseHeaderBytes must include the four-byte header delimiter")
  require(maxChunkLineBytes >= 3 && maxTrailerBytes >= 2, "Invalid chunk framing limits")

  import Http11._
  import ResponseFramingMachine.{Body, Eof, Plan, Stage, Step, Value, Version}

  private final val NewLine         = "\r\n"
  private final val LastChunk       = BytesLike[B].ascii("0\r\n\r\n")
  private final val HeaderDelimiter = BytesLike[B].ascii("\r\n\r\n")
  private final val CRLF            = BytesLike[B].ascii("\r\n")

//  private def printDebug(bytes: ByteVector, prefix: String): Unit = println(
//    prefix + bytes
//      .utf8String
//      .replaceAll("\r", s"${Console.RESET}${Console.YELLOW_B}\\\\r${Console.RESET}${Console.YELLOW}")
//      .replaceAll("\n", s"${Console.RESET}${Console.YELLOW_B}\\\\n${Console.RESET}${Console.YELLOW}\n$prefix")
//  )

  def decodeRequest[F[_]: Effect](
    decoder: Decoder[F, B],
    onBodyStarted: () => Unit = () => (),
    onBodyCompleted: () => Unit = () => ()
  ): Stream[F, Request[Stream[F, B]]] = decoder
    .decode(BytesLike[B].empty)(decodeRequest)
    .map(request => withBody(request, decoder, onBodyStarted, onBodyCompleted))

  // Keep the wire version with this request, without adding transport fields
  // to the shared web.Request API or putting them into application headers.
  private[http] def decodeIncoming[F[_]: Effect](
    decoder: Decoder[F, B],
    onBodyStarted: () => Unit,
    onBodyCompleted: () => Unit
  ): Stream[F, Incoming[Stream[F, B]]] = decoder
    .decode(BytesLike[B].empty)((buffer, bytes) => decodeHead(buffer, bytes)(parseHead))
    .map { incoming =>
      Incoming(withBody(incoming.request, decoder, onBodyStarted, onBodyCompleted), incoming.version)
    }

  private def withBody[F[_]: Effect](
    request: Request[Unit], decoder: Decoder[F, B], onBodyStarted: () => Unit, onBodyCompleted: () => Unit
  ): Request[Stream[F, B]] = {
    def framed(make: (() => Unit) => Stream[F, B]): Stream[F, B] = {
      var completed = false
      var notified = false
      onBodyStarted()
      val body = make(() => { completed = true })
      new Stream[F, B] {
        def pull(): F[Option[B]] = body.pull().map { value =>
          if (value.isEmpty && !completed) throw new InvalidFraming("Incomplete HTTP request body")
          // Decoder has now installed its take-back tail. Only then can the
          // connection safely move on to a pipelined request.
          if (completed && !notified) { onBodyCompleted(); notified = true }
          value
        }
        def cancel(): F[Unit] = body.cancel()
      }
    }
    val body = request.contentLength match {
        case Some(0) =>
          Stream.empty
        case Some(contentLength) =>
          framed { complete => decoder.decode(0L) { (count, incoming) =>
            val result = decodeLimitedBody(count, incoming, contentLength)
            result._2 match {
              case _: Decoder.Action.PushFinish[?] | _: Decoder.Action.ForkFinish[?, ?] => complete()
              case _ => ()
            }
            result
          } }
        case None if request.header(Headers.TransferEncoding).contains("chunked") =>
          framed(complete => decodeChunkedBody(decoder, complete))
        case None => Stream.empty
    }
    request.copy(body = body)
  }

  def decodeRequest(buffer: B, incoming: B): (B, Decoder.Action[B, Request[Unit]]) =
    decodeHead(buffer, incoming)(parseRequest)

  private def decodeHead[A](buffer: B, incoming: B)(parse: (B, Long) => (B, A)): (B, Decoder.Action[B, A]) = {
    // Inspect only the remaining header budget before concatenating. A socket
    // read may also contain a large body, which is not part of this limit.
    require(buffer.length < maxRequestHeaderBytes, "HTTP request header too large")
    val accepted = math.min(incoming.length, maxRequestHeaderBytes.toLong - buffer.length)
    val allBytes = buffer ++ incoming.slice(0, accepted)
    findLastHeaderEnd(allBytes) match {
      case -1 =>
        require(allBytes.length < maxRequestHeaderBytes, "HTTP request header too large")
        (allBytes, Decoder.Action.TakeNext)
      case lastByteOfHeader =>
        val (bodyBytes, request) = parse(allBytes, lastByteOfHeader)
        (BytesLike[B].empty, Decoder.Action.Fork(request, bodyBytes ++ incoming.slice(accepted)))
    }
  }

  def decodeResponse[F[_]: Effect](
    decoder: Decoder[F, B],
    requestMethod: Request.Method = Request.Method.Get
  ): Stream[F, Response[Stream[F, B]]] = finalResponseHeaders(decoder.decode(BytesLike[B].empty)(decodeResponse))
    .map { response =>
      response.copy(
        body = if (response.status.code == 101) decoder
        else if (isBodylessResponse(requestMethod, response.status)) Stream.empty
        else response.contentLength match {
          case Some(0) => Stream.empty
          case Some(contentLength) =>
            decoder.decode(0L)(decodeLimitedBody(_, _, contentLength))
          case None if response.header(Headers.TransferEncoding).contains("chunked") =>
            decodeChunkedBody(decoder)
          case None =>
            decoder
        }
      )
    }

  private def finalResponseHeaders[F[_]: Effect](headers: Stream[F, Response[Unit]]): Stream[F, Response[Unit]] =
    new Stream[F, Response[Unit]] {
      def pull(): F[Option[Response[Unit]]] = Effect[F].fork {
        headers.pull().flatMap {
          case Some(response) if response.status.code >= 100 && response.status.code < 200 && response.status.code != 101 =>
            // Eager Future continuations need a trampoline at each skipped
            // response. Keep the whole step inside fork, including flatMap.
            pull()
          // Return 101 immediately; its unread bytes remain in the decoder.
          case result => Effect[F].pure(result)
        }
      }(ExecutionContext.parasitic)
      def cancel(): F[Unit] = headers.cancel()
    }

  def decodeResponse(buffer: B, incoming: B): (B, Decoder.Action[B, Response[Unit]]) = {
    require(buffer.length < maxResponseHeaderBytes, "HTTP response header too large")
    val accepted = math.min(incoming.length, maxResponseHeaderBytes.toLong - buffer.length)
    val allBytes = buffer ++ incoming.slice(0, accepted)
    findLastHeaderEnd(allBytes) match {
      case -1 =>
        require(allBytes.length < maxResponseHeaderBytes, "HTTP response header too large")
        (allBytes, Decoder.Action.TakeNext)
      case lastByteOfHeader =>
        val (bodyBytes, response) = parseResponse(allBytes, lastByteOfHeader)
        (BytesLike[B].empty, Decoder.Action.Fork(response, bodyBytes ++ incoming.slice(accepted)))
    }
  }

  def decodeLimitedBody[F[_]: Effect](
    prevBytesTotal: Long,
    incoming: B,
    contentLength: Long
  ): (Long, Decoder.Action[B, B]) =
    prevBytesTotal + incoming.length match {
      case `contentLength` =>
        (contentLength, Decoder.Action.PushFinish(incoming))
      case total if total > contentLength =>
        val pos      = contentLength - prevBytesTotal
        val value    = incoming.slice(0, pos)
        val takeBack = incoming.slice(pos)
        // Push left slice to a downstream
        // and take back right slice to the upstream
        (total, Decoder.Action.ForkFinish(value, takeBack))
      case total =>
        (total, Decoder.Action.Push(incoming))
    }

  def decodeChunkedBody[F[_]: Effect](decoder: Decoder[F, B], complete: () => Unit = () => ()): Stream[F, B] = {
    val framing = new ChunkedBodyDecoder.Cell[B](maxChunkLineBytes, maxTrailerBytes)
    val stream = decoder.decode(()) { (_, incoming) =>
      val result = framing.decode(incoming)
      if (framing.completed) complete()
      ((), result)
    }
    new Stream[F, B] {
      def pull(): F[Option[B]] = stream.pull().map { value =>
        if (value.isEmpty && !framing.completed) throw new InvalidFraming("Incomplete chunked HTTP body")
        value
      }
      def cancel(): F[Unit] = stream.cancel()
    }
  }

  def parseRequest(allBytes: B, lastByteOfHeader: Long): (B, Request[Unit]) = {
    val (remaining, incoming) = parseHead(allBytes, lastByteOfHeader)
    (remaining, incoming.request)
  }

  private def parseHead(allBytes: B, lastByteOfHeader: Long): (B, Incoming[Unit]) = {
    require(lastByteOfHeader >= 0 && lastByteOfHeader <= allBytes.length - 4 &&
      allBytes(lastByteOfHeader) == '\r' && allBytes(lastByteOfHeader + 1) == '\n' &&
      allBytes(lastByteOfHeader + 2) == '\r' && allBytes(lastByteOfHeader + 3) == '\n',
      "Malformed HTTP header delimiter")
    val protocolVersionEnd = allBytes.indexOf('\r')
    require(protocolVersionEnd > 0 && protocolVersionEnd <= lastByteOfHeader &&
      allBytes(protocolVersionEnd + 1) == '\n', "Malformed HTTP request line")
    val line = allBytes.slice(0, protocolVersionEnd).asAsciiString
    val methodEnd = line.indexOf(' ')
    val pathEnd = line.indexOf(' ', methodEnd + 1)
    require(methodEnd > 0 && pathEnd > methodEnd + 1 && pathEnd < line.length - 1,
      "Malformed HTTP request line")
    val method = line.substring(0, methodEnd)
    Headers.validate(method, "") // HTTP methods use the same token syntax as field names.
    val target = line.substring(methodEnd + 1, pathEnd)
    require(target.forall(c => c > ' ' && c < 127), "Malformed HTTP request target")
    val version = line.substring(pathEnd + 1)
    require(version == "HTTP/1.1" || version == "HTTP/1.0", "Unsupported HTTP request version")
    val paramsStart = target.indexOf('?')
    val path = if (paramsStart < 0) target else target.substring(0, paramsStart)
    val params = if (paramsStart < 0) null else target.substring(paramsStart + 1)
    // Parse headers.
    val headers               = mutable.Buffer.empty[(String, String)]
    var headerStart           = protocolVersionEnd + 2 // first line end plus \r\n chars
    var cookie: String        = null
    var contentLength: String = null
    var transferEncoding: String = null
    while (headerStart < lastByteOfHeader) {
      // Bound each field to its own CRLF before searching/slicing its value.
      // A missing colon must never send the parser back to the request line.
      val valueEnd = allBytes.indexOf('\r', headerStart)
      require(valueEnd >= headerStart && valueEnd <= lastByteOfHeader && allBytes(valueEnd + 1) == '\n',
        "Malformed HTTP header line")
      val nameEnd  = allBytes.indexOf(':', headerStart)
      require(nameEnd > headerStart && nameEnd < valueEnd, "Malformed HTTP header field")
      val name     = allBytes.slice(headerStart, nameEnd).asAsciiString
      val value =
        if (allBytes(nameEnd + 1) == ' ') allBytes.slice(nameEnd + 2, valueEnd).asAsciiString
        else allBytes.slice(nameEnd + 1, valueEnd).asAsciiString
      Headers.validate(name, value)
      name match {
        case _ if name.equalsIgnoreCase(Headers.Cookie)        => cookie = if (cookie == null) value else cookie + "; " + value
        case _ if name.equalsIgnoreCase(Headers.ContentLength) =>
          if (contentLength != null) throw new InvalidFraming("Repeated Content-Length")
          contentLength = value.trim
        case _ if name.equalsIgnoreCase(Headers.TransferEncoding) =>
          if (transferEncoding != null) throw new InvalidFraming("Repeated Transfer-Encoding")
          transferEncoding = value.trim.toLowerCase(java.util.Locale.ROOT)
        case _                                                 => headers += ((name, value))
      }
      val nextHeader = valueEnd + 2
      require(nextHeader > headerStart, "HTTP header parser made no progress")
      headerStart = nextHeader
    }
    require(headerStart == lastByteOfHeader + 2, "Malformed HTTP header boundary")
    if (transferEncoding != null) {
      if (contentLength != null || transferEncoding != "chunked" || version != "HTTP/1.1")
        throw new InvalidFraming("Ambiguous or unsupported HTTP transfer framing")
      headers += Headers.TransferEncoding -> "chunked"
    }
    val length = Option(contentLength).map { value =>
      if (value.isEmpty || !value.forall(c => c >= '0' && c <= '9'))
        throw new InvalidFraming("Invalid Content-Length")
      value.toLongOption.getOrElse(throw new InvalidFraming("Content-Length overflow"))
    }
    val request = Request(
      method = Request.Method.fromString(method),
      pq = PathAndQuery.fromString(path).withParams(Option(params)),
      renderedCookie = Option(cookie),
      headers = headers.toVector,
      body = (),
      contentLength = length
    )
    val bodyBytes = allBytes.slice(lastByteOfHeader + 4, allBytes.length)
    (bodyBytes, Incoming(request, if (version == "HTTP/1.0") Version.Http10 else Version.Http11))
  }

  def findLastHeaderEnd(bytes: B): Long =
    bytes.indexOfSlice(HeaderDelimiter)

  def parseResponse(bytes: B, lastHeaderEnd: Long): (B, Response[Unit]) = {
    // First line
    val protocolVersionEnd = bytes.indexOf(' ')
    val statusCodeStart    = protocolVersionEnd + 1
    val statusCodeEnd      = bytes.indexOf(' ', statusCodeStart)
    val statusPhraseStart  = statusCodeEnd + 1
    val statusPhraseEnd    = bytes.indexOf('\r', statusPhraseStart)
    require(protocolVersionEnd > 0 && statusCodeEnd == statusCodeStart + 3 &&
      statusPhraseEnd >= statusPhraseStart && statusPhraseEnd <= lastHeaderEnd &&
      bytes(statusPhraseEnd + 1) == '\n', "Malformed HTTP response line")
    val version = bytes.slice(0, protocolVersionEnd).asAsciiString
    require(version == "HTTP/1.1" || version == "HTTP/1.0", "Unsupported HTTP response version")
    val statusCode         = bytes.slice(statusCodeStart, statusCodeEnd)
    val statusPhrase       = bytes.slice(statusPhraseStart, statusPhraseEnd)
    // Headers
    var headerStart           = statusPhraseEnd + 2
    val headers               = mutable.Buffer.empty[(String, String)]
    var cookie: String        = null
    var contentLength: String = null
    var transferEncoding: String = null
    while (headerStart < lastHeaderEnd) {
      val valueEnd = bytes.indexOf('\r', headerStart)
      require(valueEnd >= headerStart && valueEnd <= lastHeaderEnd && bytes(valueEnd + 1) == '\n',
        "Malformed HTTP response header line")
      val nameEnd  = bytes.indexOf(':', headerStart)
      require(nameEnd > headerStart && nameEnd < valueEnd, "Malformed HTTP response header field")
      val name     = bytes.slice(headerStart, nameEnd).asAsciiString
      val value =
        if (bytes(nameEnd + 1) == ' ') bytes.slice(nameEnd + 2, valueEnd).asAsciiString
        else bytes.slice(nameEnd + 1, valueEnd).asAsciiString
      Headers.validate(name, value)
      name match {
        case _ if name.equalsIgnoreCase(Headers.Cookie) =>
          cookie = value
          headers += ((name, value))
        case _ if name.equalsIgnoreCase(Headers.ContentLength) =>
          require(contentLength == null, "Repeated response Content-Length")
          contentLength = value.trim
          require(contentLength.nonEmpty && contentLength.forall(c => c >= '0' && c <= '9'),
            "Invalid response Content-Length")
        case _ if name.equalsIgnoreCase(Headers.TransferEncoding) =>
          require(transferEncoding == null && value.trim.equalsIgnoreCase("chunked"),
            "Unsupported response Transfer-Encoding")
          transferEncoding = "chunked"
          headers += ((Headers.TransferEncoding, transferEncoding))
        case _ =>
          headers += ((name, value))
      }
      headerStart = valueEnd + 2
    }
    require(contentLength == null || transferEncoding == null, "Ambiguous HTTP response framing")
    val response = Response(
      status = Status(statusCode.asAsciiString.toInt, statusPhrase.asAsciiString),
      headers = headers.toVector,
      contentLength =
        if (contentLength == null) None
        else Some(contentLength.toLong),
      body = ()
    )
    val bodyBytes = bytes.slice(lastHeaderEnd + 4, bytes.length)
    (bodyBytes, response)
  }

  def renderResponseHeader(status: Status, headers: Seq[(String, String)]): String =
    responseHeader(Version.Http11, status, headers)

  private def responseHeader(version: Version, status: Status, headers: Seq[(String, String)]): String = {
    Headers.validateValue(status.phrase)
    headers.foreach { case (name, value) => Headers.validate(name, value) }
    val builder = new java.lang.StringBuilder()

    builder
      .append(version.wire)
      .append(' ')
      .append(status.codeAsString)
      .append(' ')
      .append(status.phrase)
      .append(NewLine)
    def putHeader(name: String, value: String) = builder
      .append(name)
      .append(':')
      .append(' ')
      .append(value)
      .append(NewLine)
    headers.foreach { case (name, value) =>
      putHeader(name, value)
    }

    builder
      .append(NewLine)
      .toString
  }

  def renderRequestHead[T](request: Request[T]): String = {
    val sb = new StringBuilder()
      .appendAll(request.method.value)
      .append(' ')
    request.pq.mkString(sb)
    sb
      .append(' ')
      .appendAll("HTTP/1.1")
      .newLine()
    request.renderedCookie.filter(_.nonEmpty).foreach { cookie =>
      sb
        .appendAll(Headers.Cookie)
        .appendAll(": ")
        .appendAll(cookie)
        .newLine()
    }
    request.contentLength match {
      case None => ()
      case Some(contentLength) =>
        sb
          .appendAll(Headers.ContentLength)
          .appendAll(": ")
          .append(contentLength)
          .newLine()
    }
    request.headers.foreach { case (k, v) =>
      sb
        .appendAll(k)
        .appendAll(": ")
        .appendAll(v)
        .newLine()
    }
    sb
      .newLine()
      .mkString
  }
  def renderRequest[F[_]: Effect](request: Request[Stream[F, B]]): F[Stream[F, B]] = {
    val head = renderRequestHead(request)
    Stream(BytesLike[B].ascii(head))
      .mat()
      .map(_ ++ request.body) // TODO add chunked encoding
  }

  /** Render a response to an HTTP/1.1 GET when no request context is available. */
  def renderResponse[F[_]: Effect](response: Response[Stream[F, B]]): F[Stream[F, B]] =
    renderFor(response, Request.Method.Get, Version.Http11, requestClose = false).map(_.bytes)

  private[http] def renderFor[F[_]: Effect](
    response: Response[Stream[F, B]],
    method: Request.Method,
    version: Version,
    requestClose: Boolean,
    maxHttp10ResponseBytes: Int = 8 * 1024 * 1024,
    http10ResponseTimeout: FiniteDuration = 30.seconds,
    onClose: (() => Unit) => (() => Unit) = _ => () => (),
    buffer: => Http10Staging#Buffer = new Http10Staging(HttpServer.defaultHttp10StagingBytes).newBuffer()
  ): F[Rendered[F, B]] = Effect[F].delayAsync {
    val book = Effect.bookkeeping(Effect[F])
    val (plan, fields) = framing(response, method, version, requestClose)
    def header(values: Seq[(String, String)]): B = BytesLike[B].ascii(version match {
      case Version.Http11 => renderResponseHeader(response.status, values)
      case Version.Http10 => responseHeader(version, response.status, values)
    })
    plan.body match {
      case Body.Staged =>
        // Validate metadata before the first source pull. No wire output is
        // possible until the entire source has succeeded.
        Headers.validateValue(response.status.phrase)
        val staged = buffer
        Http10Response.prepare(response.body, maxHttp10ResponseBytes, http10ResponseTimeout, onClose, staged)(
          using book, BytesLike[B]
        ).flatMap { length =>
          val head = header((Headers.ContentLength -> length.toString) +: fields)
          val pages = new Stream[F, B]()(using book) {
            def pull(): F[Option[B]] = book.delay(staged.next().map(BytesLike[B].wrapArray))
            def cancel(): F[Unit] = book.delay(staged.release())
          }
          book.pure(Rendered(new Output(head, Body.Staged, pages)(using book), last = true))
        }
      case body =>
        val source = body match {
          case Body.Fixed(n) => ExactLength(response.body, n,
            new ResponseLengthError("Incomplete HTTP response body"),
            new ResponseLengthError("Response body exceeds Content-Length"))
          case _ => response.body
        }
        Effect[F].pure(Rendered(new Output(header(fields), body, source)(using book), plan.last))
    }
  }

  private def framing(
    response: Response[?], method: Request.Method, version: Version, requestClose: Boolean
  ): (Plan, Seq[(String, String)]) = {
    // Normalize explicit framing fields before writing any bytes. Application
    // metadata and raw headers must agree on one unambiguous length or coding.
    val fields = Vector.newBuilder[(String, String)]
    var size = Option.empty[Long]
    var chunked = false
    val close = requestClose || closesConnection(response)
    response.headers.foreach { case field @ (name, value) =>
      Headers.validate(name, value)
      if (Headers.ContentLength.equalsIgnoreCase(name)) {
        val raw = value.trim
        require(size.isEmpty && raw.nonEmpty && raw.forall(c => c >= '0' && c <= '9'), "Invalid response Content-Length")
        // Keep rejected field values out of the server's diagnostic.
        size = Some(raw.toLongOption.getOrElse(throw new InvalidFraming("Invalid response Content-Length")))
      } else if (Headers.TransferEncoding.equalsIgnoreCase(name)) {
        require(!chunked && value.trim.equalsIgnoreCase("chunked"), "Unsupported response Transfer-Encoding")
        chunked = true
      } else fields += field
    }
    require(size.forall(length => response.contentLength.forall(_ == length)), "Conflicting response Content-Length")
    val length = response.contentLength.orElse(size)
    require(!chunked || length.isEmpty, "Ambiguous HTTP response framing")
    val plan = ResponseFramingMachine.plan(version, method, response.status.code, length, close)
    val framed = plan.body match {
      case Body.Fixed(n) => (Headers.ContentLength -> n.toString) +: fields.result()
      case Body.Suppress(Some(n)) => (Headers.ContentLength -> n.toString) +: fields.result()
      case Body.Chunked => fields.result() :+ Headers.TransferEncodingChunked
      case _ => fields.result()
    }
    if (plan.last && plan.body != Body.Switched) {
      val retained = framed.filterNot(_._1.equalsIgnoreCase(Headers.Connection))
      (plan, retained :+ (Headers.Connection -> "close"))
    } else (plan, framed)
  }

  /** Send a header, then each source value, and exactly one terminating
    * chunk on normal chunked EOF. Never ask a file stream to read past EOF.
    */
  private final class Output[F[_]](header: B, body: Body, source: Stream[F, B])(using F: Effect[F]) extends Stream[F, B] {
    private val stage = new StateCell[Stage](Stage.Header(body))

    def pull(): F[Option[B]] = F.delayAsync {
      stage.modify(ResponseFramingMachine.next) match {
        case Step.SendHeader => F.pure(Some(header))
        case Step.Cancel => cancel().as(None)
        case Step.End => F.none
        case Step.Pull =>
          // Keep framing failures in the typed error channel. A throw inside
          // map would be a defect for native ZIO callers of this stream.
          F.delayAsync(source.pull()).flatMap {
            case None =>
              stage.modify(ResponseFramingMachine.eof) match {
                case Eof.End => F.none
                case Eof.LastChunk => F.pure(Some(LastChunk))
              }
            case Some(chunk) => F.delay {
              val size = chunk.length
              stage.modify(ResponseFramingMachine.received(_, size)) match {
                case Value.Send => Some(chunk)
                case Value.Chunk => Some(BytesLike[B].ascii(size.toHexString + NewLine) ++ chunk ++ CRLF)
                case Value.Drop => None
              }
            }
          }
      }
    }

    def cancel(): F[Unit] = F.uncancelable {
      F.delayAsync {
        if (stage.modify(ResponseFramingMachine.release)) source.cancel() else F.unit
      }
    }
  }
}

object Http11 {

  private[http] final case class Incoming[A](request: Request[A], version: ResponseFramingMachine.Version)

  private[http] final case class Rendered[F[_], B](bytes: Stream[F, B], last: Boolean)

  sealed class InvalidFraming(message: String) extends IllegalArgumentException(message)

  // Distinguish the writer's diagnostic from a failure supplied by a source.
  private[http] final class ResponseLengthError(message: String) extends InvalidFraming(message)

  private[http] def closesConnection(response: Response[?]): Boolean =
    ResponseFramingMachine.closes(response.headers)

  // Content-Length on HEAD and 304 describes the representation, not bytes on
  // this connection (RFC 9112, section 6.3). 101 exposes the upgraded stream.
  def isBodylessResponse(method: Request.Method, status: Status): Boolean =
    status.code != 101 && (method == Request.Method.Head ||
      (status.code >= 100 && status.code < 200) || status.code == 204 || status.code == 304)

  private implicit final class StringBuilderOps(val builder: StringBuilder) extends AnyVal {
    def newLine(): StringBuilder = builder
      .append('\r')
      .append('\n')
  }
}
