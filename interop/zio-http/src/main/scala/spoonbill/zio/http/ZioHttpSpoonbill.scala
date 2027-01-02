package spoonbill.zio.http

import _root_.zio.{Chunk, Exit, Promise, RIO, Scope, Task, UIO, ZIO}
import _root_.zio.http.*
import _root_.zio.http.codec.PathCodec
import _root_.zio.http.netty.server.ServerResponseScope
import _root_.zio.stream.ZStream
import spoonbill.data.{Bytes, BytesLike}
import spoonbill.effect.{Queue, Reporter, Stream as KStream}
import spoonbill.internal.DownloadHandoff
import spoonbill.server.{
  HttpRequest as SpoonbillHttpRequest,
  ManagedSpoonbillService,
  SpoonbillService,
  SpoonbillServiceConfig,
  WebSocketRequest,
  WebSocketResponse
}
import spoonbill.server.internal.Cookies
import spoonbill.server.internal.services.RenderReference
import spoonbill.state.{StateDeserializer, StateSerializer}
import spoonbill.web.{PathAndQuery as PQ, Request as SpoonbillRequest, Response as SpoonbillResponse}
import spoonbill.web.WebSocketLimits
import spoonbill.zio.ChunkBytesLike
import spoonbill.zio.Zio2Effect
import spoonbill.zio.streams.*
import scala.concurrent.{ExecutionContext, Future}
import scala.concurrent.duration.*

object ZioHttpSpoonbill {
  /** One registration shared by all listeners in the application scope.
    * Readiness can recover after a local lease replacement. Termination is
    * permanent and fails with the underlying page service's error on loss.
    *
    * Streamed responses are single-use. The standard server withdraws
    * unread bodies registered during a request when its write ends, even
    * after middleware replaces the response or the routes' environment.
    * Forks, captured runtimes and copies of the handler's fiber-local
    * values inherit that request. Joining another fiber keeps the
    * joining request's lifetime.
    *
    * Start shared workers at application startup. A worker started on
    * first use in a handler can build another request's response while
    * the first request still owns it. If the first write ends before
    * consumption, the other client can receive headers and a closed
    * connection. A later reader gets "Response body already claimed or canceled".
    *
    * Direct callers outside a live request own their unread bodies.
    * This includes a route that outlives its request, WebSocket handlers,
    * finalizers of the request's own scope and calls the body stream
    * makes during the write. A fiber the handler forked stays inside
    * the request until the write ends, even if a timeout fired earlier.
    * Prefer acquiring resources on first pull. Arrange release if a
    * handler is interrupted before it returns its response.
    */
  final class ManagedRoutes[R] private[http] (
    val routes: Routes[R, Response],
    val isReady: Task[Boolean],
    val awaitTermination: Task[Unit]
  )
}

class ZioHttpSpoonbill[R] {

  type ZEffect = Zio2Effect[R, Throwable]

  /** Acquire the default service once in the application scope. Borrow
    * its routes and observe termination just as for managedService.
    * The application still owns any browser authentication coordinator.
    */
  def service[S: StateSerializer: StateDeserializer, M](
    config: SpoonbillServiceConfig[RIO[R, *], S, M],
    wsSetupTimeout: FiniteDuration = 30.seconds,
    wsMaxMessageBytes: Int = WebSocketLimits.DefaultMaxMessageBytes,
    wsMaxQueuedMessages: Int = 16
  )(implicit eff: ZEffect): ZIO[Scope, Throwable, ZioHttpSpoonbill.ManagedRoutes[R]] =
    managedService(config, wsSetupTimeout, wsMaxMessageBytes, wsMaxQueuedMessages)(spoonbill.server.spoonbillService(_))

  /** Open a fresh page service once per application scope. Wait for registration
    * before lending the routes to listeners. Provide the Server layer outside
    * that scope so page retirement starts before listener shutdown. Race the
    * serving effect against awaitTermination with raceFirst to surface loss.
    */
  def managedService[S, M](
    config: SpoonbillServiceConfig[RIO[R, *], S, M],
    wsSetupTimeout: FiniteDuration = 30.seconds,
    wsMaxMessageBytes: Int = WebSocketLimits.DefaultMaxMessageBytes,
    wsMaxQueuedMessages: Int = 16
  )(open: SpoonbillServiceConfig[RIO[R, *], S, M] => ManagedSpoonbillService[RIO[R, *]])(implicit
    eff: ZEffect
  ): ZIO[Scope, Throwable, ZioHttpSpoonbill.ManagedRoutes[R]] = {
    def report(error: Throwable): UIO[Unit] =
      ZIO.attempt(config.reporter.error("ZIO HTTP page service cleanup failed", error)).ignore

    for {
      _ <- ZIO.attempt(validate(wsSetupTimeout, wsMaxMessageBytes, wsMaxQueuedMessages))
      stopped <- Promise.make[Nothing, Unit]
      // On failed startup close and detach the child immediately, even
      // when the caller recovers inside a longer-lived scope.
      owner <- ZIO.scope.flatMap(_.fork)
      handle <- owner.extend[Any] {
        for {
          registration <- ZIO.acquireRelease {
            ZIO.attempt(open(config)).flatMap { pages =>
              ZIO.attempt((pages, pages.termination)).onError(_ => ZIO.attempt(pages.close()).catchAll(report))
            }
          } { case (pages, done) =>
            // Stop admission before closing. Acknowledged retirement may
            // still need the caller's control worker after close returns.
            stopped.succeed(()) *> ZIO.attempt(pages.close()).catchAll(report) *> ZIO.fromFuture(_ => done).ignore
          }
          (pages, done) = registration
          // Only acquisition is masked. A pending remote registration must
          // remain interruptible, including when termination gets there first.
          started <- ZIO.attempt(pages.started)
          _ <- ZIO.fromFuture(_ => Future.firstCompletedOf(List(started, done))(ExecutionContext.parasitic))
          termination = ZIO.fromFuture(_ => done)
          // A readiness check can itself discover terminal lease loss.
          currentLease = ZIO.attempt(!done.isCompleted && pages.isReady && !done.isCompleted)
          ready = accepting(Some(stopped), currentLease)
          checkReady = ready.flatMap {
            case true => ZIO.unit
            case false =>
              ZIO.when(done.isCompleted)(termination) *> ZIO.fail(new IllegalStateException("Page service is not ready"))
          }
          _ <- checkReady
          _ <- (termination.exit *> stopped.succeed(())).interruptible.forkScoped
          borrowed <- ZIO.attempt {
            routes(config, pages.service, wsSetupTimeout, wsMaxMessageBytes, wsMaxQueuedMessages, Some(stopped), currentLease)
          }
          _ <- checkReady
        } yield new ZioHttpSpoonbill.ManagedRoutes(borrowed, ready, termination)
      }.onError(_ => owner.close(Exit.unit))
    } yield handle
  }

  private def accepting(stopped: Option[Promise[Nothing, Unit]], ready: Task[Boolean]): Task[Boolean] =
    stopped.fold(ready) { stop =>
      stop.isDone.flatMap {
        case true  => ZIO.succeed(false)
        case false => ready.zipWith(stop.isDone)((current, closing) => current && !closing)
      }
    }

  private def validate(wsSetupTimeout: FiniteDuration, wsMaxMessageBytes: Int, wsMaxQueuedMessages: Int): Unit = {
    require(wsSetupTimeout > Duration.Zero, "wsSetupTimeout must be positive")
    require(wsMaxMessageBytes > 0, "wsMaxMessageBytes must be positive")
    require(wsMaxQueuedMessages > 0, "wsMaxQueuedMessages must be positive")
    val runtime = _root_.zio.http.netty.SpoonbillWebSocketRuntime
    runtime.verify()
    // Older derived runtimes only checked WebSocket admission, or kept the
    // end of a request in the environment.
    require(runtime.getClass.getResource("server/ServerResponseScope$.class") != null,
      "Missing ZIO HTTP response support. Use matching spoonbill-zio-http and spoonbill-zio-http-runtime versions.")
  }

  private[http] def routes[S, M](
    config: SpoonbillServiceConfig[RIO[R, *], S, M],
    spoonbillServer: SpoonbillService[RIO[R, *]],
    wsSetupTimeout: FiniteDuration,
    wsMaxMessageBytes: Int,
    wsMaxQueuedMessages: Int,
    stopped: Option[Promise[Nothing, Unit]],
    ready: Task[Boolean] = ZIO.succeed(true)
  )(implicit eff: ZEffect): Routes[R, Response] = {

    val rootPath = Path.decode(config.rootPath.mkString)
    val admit = accepting(stopped, ready)

    def dispatch(path: Path, req: Request): ZIO[R, Response, Response] = {
      val subPath = path.encode
      val isWebSocket = matchWebSocket(req)
      if (!isWebSocket && isWebSocketBridgePath(subPath)) {
        // Helpful to detect missing upgrade headers or proxy stripping.
        config.reporter.warning(
          s"WebSocket upgrade headers missing for $subPath (${upgradeHeaderSummary(req)})"
        )
      }
      val response =
        if (isWebSocket)
          routeWsRequest(
            req,
            subPath,
            spoonbillServer,
            config.reporter,
            config.webSocketProtocolsEnabled,
            wsSetupTimeout,
            wsMaxMessageBytes,
            wsMaxQueuedMessages,
            stopped,
            admit
          )
        else routeHttpRequest(subPath, req, spoonbillServer, config.reporter)
      response.mapError(Response.fromThrowable)
    }

    val handler = Handler.fromFunctionZIO[(Path, Request)] { case (path, req) =>
      stopped match {
        case None => dispatch(path, req)
        case Some(_) => admit.mapError(Response.fromThrowable).flatMap {
          case true  => dispatch(path, req)
          case false => ZIO.succeed(Response(status = Status.ServiceUnavailable))
        }
      }
    }
    Routes.singleton(handler).nest(prefixCodec(rootPath))
  }

  private def matchWebSocket(req: Request): Boolean =
    req.method == Method.GET && containsUpgradeHeader(req)

  private def routeHttpRequest(
    subPath: String,
    req: Request,
    spoonbillServer: SpoonbillService[RIO[R, *]],
    reporter: Reporter
  )(implicit eff: ZEffect): ZIO[R, Throwable, Response] = {
    req match {
      case req if req.method == Method.GET =>
        val body           = KStream.empty[RIO[R, *], Bytes]
        val spoonbillRequest = mkSpoonbillRequest(req, subPath, body)
        handleHttpResponse(spoonbillServer, spoonbillRequest, reporter)

      case req =>
        for {
          stream        <- toSpoonbillBody(req.body)
          spoonbillRequest = mkSpoonbillRequest(req, subPath, stream)
          response      <- handleHttpResponse(spoonbillServer, spoonbillRequest, reporter)
        } yield {
          response
        }
    }
  }

  // Build a literal prefix codec so this Routes only matches under rootPath.
  private def prefixCodec(prefix: Path): PathCodec[Unit] =
    prefix.segments.foldLeft(PathCodec.empty: PathCodec[Unit]) { (codec, segment) =>
      codec / PathCodec.literal(segment)
    }

  private def containsUpgradeHeader(req: Request): Boolean = {
    val found = for {
      _ <- req.rawHeader(Header.Connection).filter(_.toLowerCase.indexOf("upgrade") > -1)
      _ <- req.rawHeader(Header.Upgrade).filter(_.toLowerCase.indexOf("websocket") > -1)
    } yield {}
    found.isDefined
  }

  private def isWebSocketBridgePath(path: String): Boolean =
    path.contains("/bridge/web-socket/")

  private def upgradeHeaderSummary(req: Request): String = {
    val connection = req.rawHeader(Header.Connection).getOrElse("<missing>")
    val upgrade    = req.rawHeader(Header.Upgrade).getOrElse("<missing>")
    s"connection=$connection upgrade=$upgrade"
  }

  private def protocolSummary(protocols: Seq[String]): String =
    if (protocols.isEmpty) "<none>" else protocols.mkString(",")

  private def hasDeviceIdCookie(req: Request): Boolean =
    req.rawHeader(Header.Cookie).exists(_.contains(s"${Cookies.DeviceId}="))

  private[http] def parseProtocols(req: Request): Seq[String] =
    parseProtocolsValues(req.headers.getAll(Header.SecWebSocketProtocol).map(_.renderedValue))

  private[http] def parseProtocolsValues(values: Seq[String]): Seq[String] =
    values
      .flatMap(_.split(',').iterator.map(_.trim))
      .filter(_.nonEmpty)

  private val ProtocolJson        = "json"
  private val ProtocolJsonDeflate = "json-deflate"
  private val SupportedProtocols  = Set(ProtocolJson, ProtocolJsonDeflate)

  private[http] def sanitizeProtocols(protocols: Seq[String]): Seq[String] =
    protocols.filter(SupportedProtocols.contains)

  private[http] def acceptsProtocols(protocols: Seq[String]): Boolean =
    sanitizeProtocols(protocols).nonEmpty

  private def routeWsRequest(
    req: Request,
    fullPath: String,
    spoonbillServer: SpoonbillService[RIO[R, *]],
    reporter: Reporter,
    webSocketProtocolsEnabled: Boolean,
    wsSetupTimeout: FiniteDuration,
    wsMaxMessageBytes: Int,
    wsMaxQueuedMessages: Int,
    stopped: Option[Promise[Nothing, Unit]],
    accepting: Task[Boolean]
  )(implicit eff: ZEffect): ZIO[R, Throwable, Response] = {

    // The retained payload budget is maxQueuedMessages * maxMessageBytes.
    val fromClientKQueue = Queue[RIO[R, *], Bytes](wsMaxQueuedMessages)
    val protocols = parseProtocols(req)
    // When protocol negotiation is disabled, force JSON to keep codecs aligned.
    val sanitizedProtocols =
      if (webSocketProtocolsEnabled) sanitizeProtocols(protocols) else Seq(ProtocolJson)
    if (webSocketProtocolsEnabled && sanitizedProtocols.isEmpty) {
      reporter.warning(
        s"Reject WebSocket upgrade for $fullPath: protocols=${protocolSummary(protocols)} " +
          s"deviceIdCookie=${hasDeviceIdCookie(req)}"
      )
      ZIO.succeed(Response(status = Status.BadRequest))
    } else {
      for {
        inputCancelled <- Promise.make[Nothing, Unit]
        input = new KStream[RIO[R, *], Bytes] {
                  def pull(): RIO[R, Option[Bytes]] = fromClientKQueue.stream.pull()
                  def cancel(): RIO[R, Unit] =
                    fromClientKQueue.stream.cancel() *> fromClientKQueue.dequeueAll().unit *> inputCancelled.succeed(()).unit
                }
        spoonbillRequest = mkSpoonbillRequest[KStream[RIO[R, *], Bytes]](req, fullPath, input)
        setup <- WebSocketSetup.make(input.cancel(), wsSetupTimeout, stopped)
        route <- ZIO.uninterruptibleMask { restore =>
          restore(spoonbillServer.ws(WebSocketRequest(spoonbillRequest, sanitizedProtocols))).flatMap { response =>
            // Shutdown may already be visible before the deadline fiber abandons setup.
            setup.prepare(response.release).zip(accepting).flatMap {
              case (_, false) => setup.abandon.ignore.as(Response(status = Status.ServiceUnavailable))
              case (false, true) => ZIO.fail(new java.util.concurrent.TimeoutException("WebSocket setup expired"))
              case (true, true) => restore {
                for {
                  // Cancel the unused application input without coupling it to terminal output.
                  discardInbound <- response match {
                                      case WebSocketResponse.SendThenClose(_, _, _) => input.cancel().as(true)
                                      case WebSocketResponse.Duplex(_, _, _)        => ZIO.succeed(false)
                                    }
                  toClient = response.output.map(out => WebSocketFrame.Binary(out.as[Chunk[Byte]])).toZStream
                  effectiveProtocol = if (webSocketProtocolsEnabled) Some(response.selectedProtocol) else None
                  route <- buildSocket(
                             toClient,
                             fromClientKQueue,
                             reporter,
                             effectiveProtocol,
                             discardInbound = discardInbound,
                             release = response.release,
                             inputCancelled = Some(inputCancelled),
                             attach = accepting.orElseSucceed(false).flatMap {
                               case true  => setup.attach
                               case false => setup.abandon.ignore.as(false)
                             },
                             stopped = stopped,
                             maxMessageBytes = wsMaxMessageBytes
                           )
                } yield {
                  reporter.debug(
                    s"WebSocket upgrade accepted for $fullPath: selectedProtocol=${response.selectedProtocol} " +
                      s"protocols=${protocolSummary(protocols)} deviceIdCookie=${hasDeviceIdCookie(req)}"
                  )
                  route
                }
              }
            }
          }
        }.onError(_ => setup.abandon.ignore)
      } yield route
    }
  }

  private[http] def buildSocket(
    toClientStream: ZStream[R, Throwable, WebSocketFrame],
    fromClientKQueue: Queue[RIO[R, *], Bytes],
    reporter: Reporter,
    selectedProtocol: Option[String] = None,
    discardInbound: Boolean = false,
    release: () => RIO[R, Unit] = () => ZIO.unit,
    inputCancelled: Option[Promise[Nothing, Unit]] = None,
    attach: RIO[R, Boolean] = ZIO.succeed(true),
    stopped: Option[Promise[Nothing, Unit]] = None,
    maxMessageBytes: Int = WebSocketLimits.DefaultMaxMessageBytes
  ): RIO[R, Response] = {
    val socket =
      Handler.webSocket { channel =>
        ZIO.acquireReleaseWith(attach) { attached =>
          if (attached)
            fromClientKQueue.close().ignore *> fromClientKQueue.dequeueAll().ignore *> ZIO
              .suspendSucceed(release())
              .ignore
          else ZIO.unit
        } {
          case false => channel.shutdown
          case true =>
            runSocket(
              channel.send,
              channel.receiveAll,
              toClientStream,
              fromClientKQueue,
              reporter,
              // Close only after the data frames; shutdown would discard an unflushed last frame.
              onOutputComplete = channel.send(ChannelEvent.Read(WebSocketFrame.close(1000, None))).ignore,
              discardInbound = discardInbound,
              inputCancelled = inputCancelled,
              stopped = stopped,
              onAbort = channel.shutdown,
              maxMessageBytes = maxMessageBytes
            )
        }
      }

    // Apply WebSocketConfig with subprotocol if one was selected.
    // This is required for the Sec-WebSocket-Protocol header to be included in the
    // WebSocket upgrade response - using Response.addHeader() does not work because
    // Netty's WebSocketServerProtocolHandler builds its own response from the config.
    val configuredSocket = socket.withConfig(socketConfig(selectedProtocol, maxMessageBytes))

    Response.fromSocketApp(configuredSocket)
  }

  private[http] def socketConfig(protocol: Option[String], maxMessageBytes: Int): WebSocketConfig =
    WebSocketConfig.default
      .subProtocol(protocol)
      .forceCloseTimeout(_root_.zio.Duration.fromSeconds(1))
      .decoderConfig(
        // Validation stays enabled; the bounded runtime owns abort/cleanup.
        // Avoid racing a decoder-emitted Close with protocol-handler shutdown.
        SocketDecoder.default.copy(closeOnProtocolViolation = false).maxFramePayloadLength(maxMessageBytes)
      )

  private[http] def runSocket(
    send: ChannelEvent[WebSocketFrame] => RIO[R, Unit],
    receiveAll: PartialFunction[ChannelEvent[WebSocketFrame], RIO[R, Unit]] => RIO[R, Unit],
    toClientStream: ZStream[R, Throwable, WebSocketFrame],
    fromClientKQueue: Queue[RIO[R, *], Bytes],
    reporter: Reporter,
    onOutputComplete: RIO[R, Unit] = ZIO.unit,
    discardInbound: Boolean = false,
    release: () => RIO[R, Unit] = () => ZIO.unit,
    inputCancelled: Option[Promise[Nothing, Unit]] = None,
    stopped: Option[Promise[Nothing, Unit]] = None,
    onAbort: RIO[R, Unit] = ZIO.unit,
    maxMessageBytes: Int = WebSocketLimits.DefaultMaxMessageBytes
  ): RIO[R, Unit] = {
    def admit(bytes: Bytes): RIO[R, Unit] =
      if (discardInbound) ZIO.unit
      else
        fromClientKQueue.offer(bytes).flatMap {
          case true  => ZIO.unit
          case false => ZIO.fail(new IllegalStateException("WebSocket ingress queue exhausted"))
        }
    val admitBinary: Chunk[Byte] => RIO[R, Unit] = bytes =>
      ZIO.attempt(WebSocketLimits.check(bytes.length.toLong, maxMessageBytes)) *> admit(Bytes.wrap(bytes))
    val admitText: String => RIO[R, Unit] = text =>
      ZIO
        .attempt(new WebSocketLimits.TextAccumulator(maxMessageBytes).append(text).result())
        .flatMap(value => admit(BytesLike[Bytes].utf8(value)))

    val handled =
      for {
        // Use a promise to gate sending until handshake completes.
        // zio-http 3.x will warn "WebSocket send before handshake completed" and may close the connection
        // if we try to send before the handshake is done.
        handshakeComplete <- zio.Promise.make[Nothing, Boolean]
        sender = handshakeComplete.await
                       .flatMap {
                         case true =>
                           toClientStream
                             .mapZIO(frame => send(ChannelEvent.Read(frame)))
                             .runDrain
                             .foldCauseZIO(
                               cause =>
                                 cause.failureOption.orElse(cause.dieOption) match {
                                   case Some(err) =>
                                     ZIO.succeed(reporter.error("WebSocket send failed", err)) *> onAbort
                                   case None => onAbort
                                 },
                               _ => onOutputComplete
                             )
                         case false =>
                           ZIO.unit
                       }
        // Acquisition is masked; explicitly restore cancellation in the child.
        _ <- ZIO.acquireReleaseWith(sender.interruptible.forkDaemon)(_.interrupt) { _ =>
             receiveAll {
               case ChannelEvent.UserEventTriggered(ChannelEvent.UserEvent.HandshakeComplete) =>
                 // Signal that handshake is done; the send fiber can now start sending.
                 handshakeComplete.succeed(true).unit
               case ChannelEvent.UserEventTriggered(ChannelEvent.UserEvent.HandshakeTimeout) =>
                 // Complete the promise so the send fiber can exit if handshake never happened.
                 handshakeComplete
                   .succeed(false)
                   .flatMap { completed =>
                     if (completed) fromClientKQueue.close() else ZIO.unit
                   }
               // This adapter does not assemble fragmented frames. Reject the
               // initial fragment too, before a partial command can be delivered.
               case ChannelEvent.Read(frame) if !frame.isFinal =>
                 ZIO.fail(new IllegalArgumentException("Fragmented WebSocket input is unsupported"))
               case ChannelEvent.Read(WebSocketFrame.Binary(bytes)) =>
                 handshakeComplete.succeed(true).unit *> admitBinary(bytes)
               case ChannelEvent.Read(WebSocketFrame.Text(t)) =>
                 handshakeComplete.succeed(true).unit *> admitText(t)
               case ChannelEvent.Read(WebSocketFrame.Close(_, _)) =>
                 handshakeComplete.succeed(false).unit *> fromClientKQueue.close()
               case ChannelEvent.ExceptionCaught(cause) =>
                 handshakeComplete.succeed(false).unit *> fromClientKQueue.close() *> ZIO.fail(cause)
               case ChannelEvent.Unregistered =>
                 // Unregistered can happen without a close frame; close the queue to unblock cleanup.
                 handshakeComplete.succeed(false).unit *> fromClientKQueue.close()
               case frame =>
                 ZIO.fail(new Exception(s"Invalid frame type ${frame.getClass.getName}"))
             }
             }
      } yield ()
    // Even SendThenClose, which ignores input cancellation, must honor host shutdown.
    // Check before starting a late handler, then race both signals against the socket
    // with one abort action when page teardown and host shutdown coincide.
    val signals = stopped.toList ++ inputCancelled.filterNot(_ => discardInbound).toList
    val coupled = signals match {
      case Nil => handled
      case first :: rest =>
        ZIO.exists(signals)(_.isDone).flatMap {
          case true => onAbort
          case false =>
            val cancelled = rest.foldLeft(first.await)((wait, signal) => wait.raceFirst(signal.await))
            handled.raceFirst(cancelled *> onAbort)
        }
    }
    coupled
      .onError(_ => onAbort.ignore)
      .ensuring(fromClientKQueue.close().ignore *> fromClientKQueue.dequeueAll().ignore *> release().ignore)
  }

  private def mkSpoonbillRequest[B](request: Request, path: String, body: B): SpoonbillRequest[B] = {
    val cookies = request.headers.toList.filter(_.headerName.equalsIgnoreCase("cookie")).map(_.renderedValue)
    val target  = PQ.fromString(path)
    val bridge  = target.startsWith("bridge")
    // Keep ZIO's first-value convention except where the bridge must
    // distinguish an absent render reference from an empty or repeated one.
    val pq = request.url.queryParams.map.foldLeft(target) {
      case (current, (name, values)) if bridge && name == RenderReference.Parameter =>
        if (values.isEmpty) current.withParam(name, "")
        else values.foldLeft(current)((next, value) => next.withParam(name, value))
      case (current, (name, values)) =>
        if (values.isEmpty) current else current.withParam(name, values.head)
    }
    SpoonbillRequest(
      pq = pq,
      method = SpoonbillRequest.Method.fromString(request.method.name),
      renderedCookie = Option.when(cookies.nonEmpty)(cookies.mkString("; ")),
      contentLength = request.header(Header.ContentLength).map(_.length),
      headers = {
        val contentType = request.header(Header.ContentType)
        val contentTypeHeader = {
          contentType.map { ct =>
            if (ct.renderedValue.contains("multipart")) Headers(ct) else Headers.empty
          }.getOrElse(Headers.empty)
        }
        (request.headers.toList ++ contentTypeHeader).map(header => header.headerName -> header.renderedValue)
      },
      body = body
    )
  }

  private def handleHttpResponse(
    spoonbillServer: SpoonbillService[RIO[R, *]],
    spoonbillRequest: SpoonbillHttpRequest[RIO[R, *]],
    reporter: Reporter
  ): ZIO[R, Throwable, Response] =
    // Request processing stays interruptible. Once the response stream is received,
    // conversion runs masked, so a discarded stream cannot be abandoned on interruption.
    ZIO.uninterruptibleMask { restore =>
      val handoff = new DownloadHandoff[RIO[R, *]]
      def finish(body: Option[KStream[RIO[R, *], Bytes]]): ZIO[R, Nothing, Unit] =
        ZIO.suspend {
          handoff.finish(body).fold[RIO[R, Unit]](ZIO.unit)(stop => stop())
        }.catchAllCause { cause =>
          ZIO.attempt(reporter.error("Download withdrawal failed", cause.squash)).ignore
        }

      // Claim can precede the response by several interruptible steps.
      // Keep withdrawal outside restore so interruption cannot skip it.
      restore(ZIO.suspend(spoonbillServer.httpWithHandoff(spoonbillRequest, handoff))).onError { _ =>
        finish(None)
      }.flatMap {
        case SpoonbillResponse(status, stream, responseHeaders, contentLength) =>
          val owner = new ResponseSource(stream, reporter)
          val metadata = ZIO.attempt {
            val fields = ResponseBoundary.metadata(responseHeaders, contentLength)
            val delivery = fields.delivery(status.code, spoonbillRequest.method == SpoonbillRequest.Method.Head)
            val headers = Headers(fields.fields.map { case (name, value) => Header.Custom(name, value) })
            (headers, delivery)
          }.mapError(cause => new java.io.IOException("Invalid response metadata", cause))
          finish(Some(stream)) *> metadata.tapError(owner.invalid).flatMap { case (headers, delivery) =>
            def response(body: Body): Response =
              Response(status = HttpStatusConverter.fromSpoonbillStatus(status), headers = headers, body = body)

            import ResponseBoundary.Delivery
            delivery match {
              case Delivery.Empty => owner.discard.as(response(Body.empty))
              case Delivery.Representation(length) =>
                // Preserve an unknown representation length. A strict
                // empty body would invent Content-Length: 0.
                val empty = length match {
                  case Some(n) => Body.fromStream(ZStream.empty, n)
                  case None    => Body.fromStreamChunked(ZStream.empty)
                }
                owner.discard.as(response(empty))
              case Delivery.Streamed(length) =>
                // Resolve the transport lifetime here. The body owner never
                // infers request ownership from the application's environment.
                ServerResponseScope.get.flatMap(request => owner.body(length, request)).map(response)
            }
          }
      }
    }

  private def toSpoonbillBody(body: Body)(implicit eff: ZEffect): RIO[R, KStream[RIO[R, *], Bytes]] =
    ZStreamOps[R, Byte](body.asStream).toSpoonbill(eff).map { kStream =>
      kStream.map(bytes => Bytes.wrap(bytes.toArray))
    }

}
