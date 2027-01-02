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

package spoonbill

import spoonbill.web.WebSocketLimits
import spoonbill.data.{Bytes, BytesLike}
import spoonbill.effect.{Effect, Reporter, Stream, StreamOperation}
import spoonbill.effect.syntax.*
import spoonbill.pekko.util.{LoggingReporter, SpoonbillStreamPublisher}
import spoonbill.server.{HttpRequest as SpoonbillHttpRequest, SpoonbillService, SpoonbillServiceConfig}
import spoonbill.server.{WebSocketRequest as SpoonbillWebSocketRequest, WebSocketResponse as SpoonbillWebSocketResponse}
import spoonbill.server.internal.BadRequestException
import spoonbill.server.{ManagedHttpRoutes, ManagedSpoonbillService}
import spoonbill.server.internal.services.{HttpResponseSource, ManagedHttpService}
import spoonbill.server.internal.services.HttpConnection.Invocation
import spoonbill.effect.io.ExactLength
import spoonbill.state.{StateDeserializer, StateSerializer}
import spoonbill.web.{PathAndQuery, Request as SpoonbillRequest, Response as SpoonbillResponse}
import org.apache.pekko.actor.{ActorSystem, Cancellable}
import org.apache.pekko.http.scaladsl.model._
import org.apache.pekko.http.scaladsl.model.headers.{RawHeader, `Timeout-Access`}
import org.apache.pekko.http.scaladsl.model.ws.{BinaryMessage, Message, TextMessage, WebSocketUpgrade}
import org.apache.pekko.http.scaladsl.server.Directives._
import org.apache.pekko.http.scaladsl.server.Route
import org.apache.pekko.stream.Materializer
import org.apache.pekko.stream.scaladsl.{Flow, Keep, Sink, Source}
import org.apache.pekko.util.ByteString
import java.util.concurrent.TimeoutException
import scala.concurrent.duration.*
import scala.concurrent.{ExecutionContext, Future}
import scala.util.{Failure, Success}
import scala.util.control.NonFatal

package object pekko {

  /** Direct application lends a route to an external listener. Our listener
    * instead supplies one fresh invocation for each accepted request.
    */
  trait PekkoHttpService {
    /** Lend to a host. An external host can discard an answer before
      * subscribing. Use bind for connection-owned Spoonbill responses.
      */
    def apply(config: PekkoHttpServerConfig): Route

    /** Bind HTTP/1.x while borrowing this service. The caller owns the
      * returned binding and must terminate it before stopping the actor
      * system. Custom routes remain responsible for their own resources.
      */
    final def bind(
      host: String,
      port: Int,
      config: PekkoHttpServerConfig = PekkoHttpServerConfig()
    )(using ActorSystem): Future[spoonbill.server.ActorHttpBinding] =
      OwnedHttpListener.bind(this, config, host, port)

    /** Compose native middleware around Spoonbill while preserving the
      * owned listener's one invocation.
      * {{{
      *   handle.routes.mapRoute(base => own ~ base)
      * }}}
      * The transformation builds a route for each request. Delegate to
      * the supplied route at most once and keep it within this request.
      * Calling handle.routes(config) separately borrows an untracked
      * native route for an external listener.
      */
    final def mapRoute(wrap: Route => Route): PekkoHttpService = {
      val service = this
      new PekkoHttpService {
        def apply(config: PekkoHttpServerConfig): Route = wrap(service(config))
        override private[pekko] def prepare(config: PekkoHttpServerConfig): Invocation => Route =
          service.prepare(config).andThen(wrap)
      }
    }

    private[pekko] def prepare(config: PekkoHttpServerConfig): Invocation => Route = {
      val route = apply(config)
      _ => route
    }
  }

  import instances._

  private val SupportedProtocols = Set("json", "json-deflate")

  private[pekko] def acceptsProtocols(protocols: Seq[String]): Boolean =
    protocols.exists(SupportedProtocols.contains)

  /** Open one service per application. Lend its routes to listeners and close
    * the handle on shutdown or failed startup. A simple app owns it for you.
    */
  def pekkoHttpService[F[_]: Effect, S: StateSerializer: StateDeserializer, M](
    config: SpoonbillServiceConfig[F, S, M],
    wsLoggingEnabled: Boolean = false
  )(implicit actorSystem: ActorSystem, materializer: Materializer, ec: ExecutionContext): ManagedHttpRoutes[PekkoHttpService] =
    managedPekkoHttpService(config, wsLoggingEnabled)(actual => spoonbill.server.spoonbillService(actual))

  /** Open once per application with managedPekkoHttpService(config)(storage.open(_, timer)).
    * The opener must create a fresh service with the supplied configuration.
    * Applying routes to a listener only borrows that service.
    */
  def managedPekkoHttpService[F[_]: Effect, S, M](
    config: SpoonbillServiceConfig[F, S, M],
    wsLoggingEnabled: Boolean = false
  )(open: SpoonbillServiceConfig[F, S, M] => ManagedSpoonbillService[F])(implicit
    actorSystem: ActorSystem, materializer: Materializer, ec: ExecutionContext
  ): ManagedHttpRoutes[PekkoHttpService] = {
    val actual = withReporter(config)(actorSystem, config.executionContext)
    ManagedHttpService(open(actual)) { (server, sockets) =>
      new PekkoHttpService {
        def apply(httpConfig: PekkoHttpServerConfig): Route =
          routes(server, actual, httpConfig, wsLoggingEnabled, Some(sockets))
        override private[pekko] def prepare(httpConfig: PekkoHttpServerConfig): Invocation => Route =
          invocation => routes(server, actual, httpConfig, wsLoggingEnabled, Some(sockets), Some(invocation))
      }
    }
  }

  private def withReporter[F[_], S, M](config: SpoonbillServiceConfig[F, S, M])(implicit
    actorSystem: ActorSystem, ec: ExecutionContext
  ): SpoonbillServiceConfig[F, S, M] =
    if (config.reporter != Reporter.PrintReporter) config
    else config.copy(reporter = new LoggingReporter(actorSystem))

  private def routes[F[_]: Effect, S, M](
    spoonbillServer: SpoonbillService[F],
    actualConfig: SpoonbillServiceConfig[F, S, M],
    pekkoHttpConfig: PekkoHttpServerConfig,
    wsLoggingEnabled: Boolean,
    sockets: Option[ManagedHttpService.Sockets] = None,
    invocation: Option[Invocation] = None
  )(implicit materializer: Materializer, ec: ExecutionContext): Route = {
    // A long poll waits on the server for its frame; its request outlasts
    // that wait, so that a quiet poll gets its 204 and not the 503 of the
    // request timeout (20 s by default).
    val pollRequestTimeout = spoonbill.server.internal.services.PollAdmissionMachine
      .pollWaitMillis(actualConfig.longPollingWait.toMillis, actualConfig.sessionIdleTimeout.toMillis)
      .millis + 10.seconds
    val wsRouter      = configureWsRoute(spoonbillServer, pekkoHttpConfig, actualConfig.reporter, wsLoggingEnabled, sockets, invocation)
    val httpRoute     = configureHttpRoute(spoonbillServer, pollRequestTimeout, actualConfig.reporter, invocation)

    val route = wsRouter ~ httpRoute
    sockets.fold(route) { gate =>
      extractRequest { request =>
        if (gate.accepting) route
        else {
          request.discardEntityBytes()
          complete(StatusCodes.ServiceUnavailable)
        }
      }
    }
  }

  private[pekko] def configureWsRoute[F[_]: Effect](
    spoonbillServer: SpoonbillService[F],
    pekkoHttpConfig: PekkoHttpServerConfig,
    reporter: Reporter,
    wsLoggingEnabled: Boolean,
    sockets: Option[ManagedHttpService.Sockets] = None,
    invocation: Option[Invocation] = None
  )(implicit materializer: Materializer, ec: ExecutionContext): Route =
    extractRequest { request =>
      extractUnmatchedPath { path =>
        extractWebSocketUpgrade { upgrade =>
          val requestedProtocols = upgrade.requestedProtocols
          if (!acceptsProtocols(requestedProtocols)) {
            // Reject non-Spoonbill WebSocket clients early for cost and security.
            complete(HttpResponse(StatusCodes.BadRequest, entity = HttpEntity("Unsupported websocket subprotocol.")))
          } else {
            // inSink - consume messages from the client
            // outSource - push messages to the client
            val (inStream, inSink) = Sink.spoonbillStream[F, Bytes]
              .withAttributes(org.apache.pekko.stream.Attributes.inputBuffer(1, 1))
              .preMaterialize()
            val spoonbillRequest     = mkSpoonbillRequest(request, path.toString, inStream)
            val ownership          = new UpgradeOwnership[F](
              request, inStream, pekkoHttpConfig.wsSetupTimeout, materializer.scheduleOnce
            )

            complete {
              val spoonbillWsRequest = SpoonbillWebSocketRequest(spoonbillRequest, requestedProtocols)
              Effect[F]
                .toFuture(Effect[F].delayAsync(StreamOperation.protect(spoonbillServer.ws(spoonbillWsRequest))))
                .transformWith {
                  case Failure(error) =>
                    Effect[F].toFuture(ownership.abort()).flatMap(_ => rejectedWebSocket(inStream, error))
                  case Success(response) =>
                    ownership.finish(response)(
                      acceptedWebSocket(
                        upgrade,
                        inStream,
                        inSink,
                        response,
                        pekkoHttpConfig,
                        reporter,
                        wsLoggingEnabled,
                        (done, released) => ownership.handoff(done, released, sockets, invocation)
                      ).map { reply =>
                        if (!invocation.forall(_.offer(() => Effect[F].toFuture(ownership.abort()), upgrade = true)))
                          throw new IllegalStateException("HTTP invocation already answered")
                        reply
                      }
                    )
                }
            }
          }
        }
      }
    }

  /** Failure stays a rejection. The pre-materialized input is released through
    * the effect so a lazy `F` cannot drop the finalizer.
    */
  private def rejectedWebSocket[F[_]: Effect](inStream: Stream[F, Bytes], error: Throwable)(implicit
    ec: ExecutionContext
  ): Future[HttpResponse] =
    Effect[F].toFuture(inStream.cancel().recover { case NonFatal(_) => () }).flatMap { _ =>
      error match {
        case BadRequestException(message) =>
          Future.successful(HttpResponse(StatusCodes.BadRequest, entity = HttpEntity(message)))
        case other => Future.failed(other)
      }
    }

  /** Pekko HTTP 2.0 negotiates `permessage-deflate` by default and inflates
    * each compressed message up to its own `max-allocation` (256 KiB by
    * default) before the adapter sees any of it. That cap would silently
    * override `wsMaxMessageBytes` in both directions: larger permitted messages
    * are dropped, and smaller limits no longer bound the inflated allocation.
    * Declining compression keeps the uncompressed wire contract of Pekko HTTP
    * 1.x, so `wsMaxMessageBytes` stays the only message-size limit.
    */
  private val WebSocketCompressionEnabled = false

  /** Choose the transport once from the public variant. `SendThenClose` keeps
    * the already-canceled application sink out of the graph and drains the
    * peer on a fresh sink. Output completion still closes that coupled flow.
    */
  private def acceptedWebSocket[F[_]: Effect](
    upgrade: WebSocketUpgrade,
    inStream: Stream[F, Bytes],
    inSink: Sink[Bytes, _],
    response: SpoonbillWebSocketResponse[F],
    httpConfig: PekkoHttpServerConfig,
    reporter: Reporter,
    wsLoggingEnabled: Boolean,
    onAttached: (Future[?], Future[Unit]) => Unit
  )(implicit materializer: Materializer, ec: ExecutionContext): Future[HttpResponse] = {
    response match {
      case SpoonbillWebSocketResponse.SendThenClose(outStream, selectedProtocol, release) =>
        Effect[F].toFuture(inStream.cancel().recover { case NonFatal(_) => () }).flatMap { _ =>
          Future.successful(
            upgrade.handleMessages(
              terminalFlow(outStream, httpConfig, wsLoggingEnabled, release, onAttached),
              Some(selectedProtocol),
              WebSocketCompressionEnabled
            )
          )
        }
      case SpoonbillWebSocketResponse.Duplex(outStream, selectedProtocol, release) =>
        Future.successful(
          upgrade.handleMessages(
            duplexFlow(inSink, outStream, httpConfig, reporter, wsLoggingEnabled, release, onAttached),
            Some(selectedProtocol),
            WebSocketCompressionEnabled
          )
        )
    }
  }

  private def logFrames[Mat](flow: Flow[Message, Message, Mat], enabled: Boolean): Flow[Message, Message, Mat] =
    if (enabled) flow.log("spoonbill-ws", (_: Message) => "frame")
    else flow

  private def duplexFlow[F[_]: Effect](
    inSink: Sink[Bytes, _],
    outStream: Stream[F, Bytes],
    httpConfig: PekkoHttpServerConfig,
    reporter: Reporter,
    wsLoggingEnabled: Boolean,
    release: () => F[Unit],
    onAttached: (Future[?], Future[Unit]) => Unit
  )(implicit materializer: Materializer, ec: ExecutionContext): Flow[Message, Message, _] = {
    val source = outStream.asPekkoSource.map(text => BinaryMessage.Strict(text.as[ByteString]))
    val sink = Flow[Message]
      .mapAsync(httpConfig.wsStreamedParallelism)(message =>
        boundedMessage(message, httpConfig).map(bytes => Option(bytes))
      )
      .recover { case ex =>
        reporter.error("WebSocket input stream failed; shutting down output stream")
        Effect[F].runAsync(outStream.cancel().recover { case NonFatal(_) => () })(_ => ())
        None
      }
      .collect { case Some(message) =>
        message
      }
      .to(inSink)
    whenTerminated(logFrames(Flow.fromSinkAndSourceCoupled(sink, source), wsLoggingEnabled), release, onAttached)
  }

  /** Validate each chunk before it becomes part of a retained message. */
  private[pekko] def boundedMessage(message: Message, config: PekkoHttpServerConfig)(implicit
    materializer: Materializer,
    ec: ExecutionContext
  ): Future[Bytes] = message match {
    case TextMessage.Strict(text) =>
      Future.fromTry(
        scala.util.Try(
          BytesLike[Bytes].utf8(
            new WebSocketLimits.TextAccumulator(config.wsMaxMessageBytes).append(text).result()
          )
        )
      )
    case TextMessage.Streamed(stream) =>
      stream
        .completionTimeout(config.wsStreamedCompletionTimeout)
        .runFold(new WebSocketLimits.TextAccumulator(config.wsMaxMessageBytes))(_.append(_))
        .map(acc => BytesLike[Bytes].utf8(acc.result()))
    case BinaryMessage.Strict(data) =>
      Future.fromTry(scala.util.Try {
        WebSocketLimits.check(data.length.toLong, config.wsMaxMessageBytes)
        Bytes.wrap(data)
      })
    case BinaryMessage.Streamed(stream) =>
      stream
        .completionTimeout(config.wsStreamedCompletionTimeout)
        .runFold(ByteString.empty) { (acc, chunk) =>
          WebSocketLimits.check(acc.length.toLong + chunk.length, config.wsMaxMessageBytes)
          acc ++ chunk
        }
        .map(Bytes.wrap(_))
  }

  /** Release application resources after the output flow terminates. Emitted
    * frames are already owned by the transport; terminal input is detached.
    */
  private def whenTerminated[F[_]: Effect, Mat](
    flow: Flow[Message, Message, Mat],
    release: () => F[Unit],
    onAttached: (Future[?], Future[Unit]) => Unit
  )(implicit ec: ExecutionContext): Flow[Message, Message, Mat] =
    flow.watchTermination { (mat, done) =>
      // Materialization is the handoff. Before this, timeout still owns cleanup.
      val released = scala.concurrent.Promise[Unit]()
      onAttached(done, released.future)
      done.onComplete { _ =>
        try StreamOperation.protect {
          released.completeWith(Effect[F].toFuture(Effect[F].delayAsync(StreamOperation.protect(release()))))
        }
        catch { case NonFatal(error) => released.tryFailure(error) }
      }(ExecutionContext.parasitic)
      mat
    }

  /** Drain discarded streamed bodies incrementally under the existing limit. */
  private def terminalFlow[F[_]: Effect](
    outStream: Stream[F, Bytes],
    httpConfig: PekkoHttpServerConfig,
    wsLoggingEnabled: Boolean,
    release: () => F[Unit],
    onAttached: (Future[?], Future[Unit]) => Unit
  )(implicit materializer: Materializer, ec: ExecutionContext): Flow[Message, Message, _] = {
    val source = outStream.asPekkoSource.map(text => BinaryMessage.Strict(text.as[ByteString]))
    val drain = Flow[Message]
      .mapAsync(httpConfig.wsStreamedParallelism)(message => boundedMessage(message, httpConfig).map(_ => ()))
      .to(Sink.ignore)
    whenTerminated(logFrames(Flow.fromSinkAndSourceCoupled(drain, source), wsLoggingEnabled), release, onAttached)
  }

  /** The routing API has no pre-upgrade peer-disconnect notification. Keep
    * setup ownership bounded even when HTTP request timeouts are disabled, and
    * never replace the caller's timeout handler or inspect its implementation.
    * All synchronization is confined to setup/termination, never frame pulls.
    */
  private[pekko] final class UpgradeOwnership[F[_]: Effect](
    request: HttpRequest,
    input: Stream[F, Bytes],
    setupTimeout: FiniteDuration,
    schedule: (FiniteDuration, Runnable) => Cancellable
  )(implicit ec: ExecutionContext) {
    import spoonbill.internal.SetupOwnershipMachine
    import SetupOwnershipMachine.{Command, Event, State}
    private type Release = () => F[Unit]
    private final case class Held(state: State, prepared: Option[Release])
    private var held = Held(State.Waiting, None)

    /** Called under this ownership monitor; response handles follow the pure transition. */
    private def advance(event: Event, incoming: Option[Release] = None): (Vector[Command], Option[Release]) = {
      val before = held
      val (next, commands) = SetupOwnershipMachine.step(before.state, event)
      val prepared =
        if (commands.contains(Command.RetainPrepared)) incoming
        else if (next == State.Prepared) before.prepared
        else None
      held = Held(next, prepared)
      (commands, before.prepared)
    }
    private var cancelTimer: () => Unit = () => ()
    private val releaseInput = SpoonbillWebSocketResponse.releaseOnce[F](() => input.cancel())
    private val deadline: FiniteDuration = request.header[`Timeout-Access`].map(_.timeoutAccess.timeout) match {
      case Some(value: FiniteDuration) if value > Duration.Zero => if (value < setupTimeout) value else setupTimeout
      case _ => setupTimeout
    }
    // A disconnect and the setup timer can observe the same failed
    // upgrade. Whichever starts release, both must wait for it.
    private val abandon = SpoonbillWebSocketResponse.releaseOnce[F](() => abandonSetup())
    def abort(): F[Unit] = abandon()

    // A timer may fire before its registration returns.
    private val scheduled = schedule(deadline, new Runnable {
      def run(): Unit = Effect[F].runAsync(abort())(_ => ())
    })
    synchronized {
      if (held.state == State.Abandoned) scheduled.cancel()
      else cancelTimer = () => { scheduled.cancel(); () }
    }

    /** The service tracks the attached socket. The connection tracks
      * the finalizer separately through completion, including a failed
      * transfer. A release must never block the socket gate indefinitely.
      */
    def handoff(
      done: Future[?],
      released: Future[Unit],
      sockets: Option[ManagedHttpService.Sockets],
      invocation: Option[Invocation]
    ): Unit = {
      if (!invocation.forall(_.claim())) throw new IllegalStateException("WebSocket connection closed")
      def settle(after: Future[?]): Unit =
        after.onComplete(_ => invocation.foreach(_.settled()))(ExecutionContext.parasitic)
      try {
        attached(done, sockets)
        settle(released)
      } catch {
        case NonFatal(error) =>
          settle(Effect[F].toFuture(abort()))
          throw error
      }
    }

    def attached(done: Future[?], sockets: Option[ManagedHttpService.Sockets]): Unit = sockets match {
      case None => attached()
      case Some(active) =>
        if (!active.attach(done)(attached())) {
          Effect[F].runAsync(abort())(_ => ())
          throw new IllegalStateException("HTTP host stopped before WebSocket materialization")
        }
    }

    def attached(): Unit = synchronized {
      if (advance(Event.Attach)._1.contains(Command.Transfer)) cancelTimer()
      else throw new TimeoutException("WebSocket setup ended before materialization")
    }

    private def abandonSetup(): F[Unit] = Effect[F].delay {
      synchronized {
        val (commands, prepared) = advance(Event.Abandon)
        val cleanup = commands.headOption match {
          case Some(Command.ReleaseInput) => releaseInput
          case Some(Command.ReleasePrepared) =>
            val release = prepared.get
            () => releaseInput() *> Effect[F].delayAsync(StreamOperation.protect(release())).recover { case NonFatal(_) => () }
          case _ => () => Effect[F].unit
        }
        cancelTimer()
        cleanup
      }
    }.flatMap(cleanup => cleanup())

    def finish(response: SpoonbillWebSocketResponse[F])(http: => Future[HttpResponse]): Future[HttpResponse] = {
      val accepted = synchronized {
        advance(Event.Prepare, Some(response.release))._1.contains(Command.RetainPrepared)
      }
      if (!accepted)
        Effect[F].toFuture(Effect[F].delayAsync(StreamOperation.protect(response.release())).recover { case NonFatal(_) => () })
          .flatMap(_ => Future.failed(new TimeoutException("WebSocket setup expired")))
      else {
        val built = try http catch { case NonFatal(error) => Future.failed(error) }
        built.recoverWith { case NonFatal(error) =>
          Effect[F].toFuture(abort()).flatMap(_ => Future.failed(error))
        }
      }
    }
  }

  private def configureHttpRoute[F[_]](
    spoonbillServer: SpoonbillService[F],
    pollRequestTimeout: FiniteDuration,
    reporter: Reporter,
    invocation: Option[Invocation]
  )(implicit mat: Materializer, async: Effect[F], ec: ExecutionContext): Route =
    extractUnmatchedPath { path =>
      // A long-polling subscribe waits on the server for its frame.
      val polls = spoonbill.server.internal.services.PollAdmissionMachine.subscribePath(path.toString)
      (if (polls) withRequestTimeout(pollRequestTimeout) else pass) {
        extractRequest { request =>
          val sink = Sink.spoonbillStream[F, Bytes]
          val body =
            if (request.method == HttpMethods.GET) {
              Stream.empty[F, Bytes]
            } else {
              request.entity.dataBytes
                .map(Bytes.wrap(_))
                .toMat(sink)(Keep.right)
                .run()
            }
          val spoonbillRequest = mkSpoonbillRequest(request, path.toString, body)
          val responseF        = handleHttpResponse(spoonbillServer, spoonbillRequest, reporter, invocation)
          complete(responseF)
        }
      }
    }

  private def mkSpoonbillRequest[F[_], Body](request: HttpRequest, path: String, body: Body): SpoonbillRequest[Body] = {
    val cookies = request.headers.filter(_.is("cookie")).map(_.value())
    SpoonbillRequest(
      pq = PathAndQuery.fromString(path).withParams(request.uri.rawQueryString),
      method = SpoonbillRequest.Method.fromString(request.method.value),
      contentLength = request.entity.contentLengthOption,
      renderedCookie = Option.when(cookies.nonEmpty)(cookies.mkString("; ")),
      headers = {
        val contentType = request.entity.contentType
        val contentTypeHeaders =
          if (contentType != ContentTypes.NoContentType) Seq("content-type" -> contentType.toString) else Seq.empty
        request.headers.map(h => (h.name(), h.value())) ++ contentTypeHeaders
      },
      body = body
    )
  }

  private def handleHttpResponse[F[_]: Effect](
    spoonbillServer: SpoonbillService[F],
    spoonbillRequest: SpoonbillHttpRequest[F],
    reporter: Reporter,
    invocation: Option[Invocation]
  )(implicit ec: ExecutionContext): Future[HttpResponse] =
    Effect[F].toFuture(StreamOperation.protect(spoonbillServer.http(spoonbillRequest))).flatMap {
      case SpoonbillResponse(status, body, responseHeaders, length) =>
        import HttpResponseSource.Delivery
        val sourceBody = length.filter(_ > 0).fold(body)(n => ExactLength(body, n))
        val response = new HttpResponseSource(sourceBody, reporter, invocation)
        response.prepareFinal(status.code) {
          val (contentTypeOpt, headers) = getContentTypeAndResponseHeaders(responseHeaders)
          val contentType = contentTypeOpt.getOrElse(ContentTypes.NoContentType)
          val code = StatusCode.int2StatusCode(status.code)
          if (length.contains(0L) || !code.allowsEntity) {
            Delivery.Empty(HttpResponse(code, headers, HttpEntity(contentType, ByteString.empty)))
          } else {
            val source = Source.fromPublisher(SpoonbillStreamPublisher.response(response)).map(_.as[ByteString])
            val entity = length match {
              case Some(n) => HttpEntity(contentType, n, source)
              case None    => HttpEntity(contentType, source)
            }
            Delivery.Streamed(HttpResponse(code, headers, entity))
          }
        }
    }(ExecutionContext.parasitic) // Allow a late offer even after the dispatcher has stopped.

  private def getContentTypeAndResponseHeaders(
    responseHeaders: Seq[(String, String)]
  ): (Option[ContentType], List[HttpHeader]) = {
    val headers = responseHeaders.map { case (name, value) =>
      HttpHeader.parse(name, value) match {
        case HttpHeader.ParsingResult.Ok(header, _) => header
        case _                                      => RawHeader(name, value)
      }
    }
    val (contentTypeHeaders, otherHeaders) = headers.partition(_.lowercaseName() == "content-type")
    val contentTypeOpt                     = contentTypeHeaders.headOption.flatMap(h => ContentType.parse(h.value()).toOption)
    (contentTypeOpt, otherHeaders.toList)
  }
}
