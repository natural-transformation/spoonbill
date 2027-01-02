package spoonbill.pekko

import org.apache.pekko.actor.ActorSystem
import org.apache.pekko.http.scaladsl.Http
import org.apache.pekko.http.scaladsl.model.{HttpEntity, HttpRequest, HttpResponse, StatusCodes}
import org.apache.pekko.http.scaladsl.model.headers.Connection
import org.apache.pekko.http.scaladsl.server.Route
import org.apache.pekko.http.scaladsl.settings.ServerSettings
import org.apache.pekko.stream.{KillSwitches, OverflowStrategy, TLSClosing}
import org.apache.pekko.stream.TLSProtocol.{SslTlsInbound, SslTlsOutbound}
import org.apache.pekko.stream.scaladsl.{BidiFlow, Flow, Keep, Sink, Source, TLS, TLSPlacebo}
import org.apache.pekko.util.ByteString
import java.net.InetSocketAddress
import scala.concurrent.{ExecutionContext, Future}
import scala.concurrent.duration.{Duration, FiniteDuration}
import scala.util.control.NonFatal
import spoonbill.effect.StreamOperation
import spoonbill.server.ActorHttpBinding
import spoonbill.server.internal.services.{ActorTcpListener, HttpConnection}

/** The HTTP/1 codec owns parsing, request timeouts, framing and upgrades.
  * The listener owns the socket through completion of its last write.
  */
private[pekko] object OwnedHttpListener {
  def bind(
    service: PekkoHttpService,
    config: PekkoHttpServerConfig,
    host: String,
    port: Int
  )(using system: ActorSystem): Future[ActorHttpBinding] = {
    val settings = ServerSettings(system)
    val route = service.prepare(config)
    val address = new InetSocketAddress(host,
      if (port >= 0) port else if (config.tlsEngine.isDefined) settings.defaultHttpsPort else settings.defaultHttpPort)
    val binding = ActorTcpListener.bind(address, settings.backlog, settings.maxConnections,
      socket => settings.socketOptions.foreach(_.beforeServerSocketBind(socket)),
      socket => settings.socketOptions.foreach(_.afterConnect(socket)),
      Some(settings.idleTimeout).collect { case duration: FiniteDuration => duration }
    ) { peer =>
      val owner = peer.connection
      def serve(request: HttpRequest): Future[HttpResponse] = owner.admit(!request.entity.isStrict,
          config.maxOutstandingRequestsPerConnection) match {
        case None =>
          request.discardEntityBytes()
          Future.successful(HttpResponse(StatusCodes.ServiceUnavailable, List(Connection("close"))))
        case Some(call) =>
          val answer =
            try StreamOperation.protect(Route.toFunction(route(call))(system)(watched(request, call)))
            catch { case NonFatal(error) => Future.failed(error) }
          answer.transform { result =>
            call.finish(result.toOption.exists(_.status == StatusCodes.SwitchingProtocols))
            result
          }(ExecutionContext.parasitic)
      }

      val abort = KillSwitches.shared("transport")
      peer.aborted.foreach(abort.abort)(ExecutionContext.parasitic)
      val stop = KillSwitches.shared("http-input")
      owner.endInput.foreach(_ => stop.shutdown())(ExecutionContext.parasitic)

      // End only the inbound plaintext. A TLS record, a pending socket
      // write, or the next pipelined response may still be outstanding.
      val input = BidiFlow.fromFlows(Flow[SslTlsOutbound], Flow[SslTlsInbound].via(stop.flow))
      val http = Http().serverLayer(settings, Some(peer.remoteAddress), system.log, config.tlsEngine.isDefined).atop(input)
      val engine = config.tlsEngine.map(create => StreamOperation.protect(create()))
      val protocol = engine match {
        case Some(ssl) =>
          import HttpConnection.{Handshake, Signal, TlsSetup}
          val setup = new TlsSetup
          owner.endInput.foreach { _ =>
            if (setup.advance(Signal.Stop) == Handshake.Abandoned) abort.shutdown()
          }(ExecutionContext.parasitic)
          require(!ssl.getUseClientMode, "HTTP server TLS engines must use server mode")
          require(ssl.getSSLParameters.getApplicationProtocols.forall(_ == "http/1.1"),
            "Owned HTTP/1 listeners support only http/1.1 via ALPN")
          // A custom handshake selector can bypass the advertised list.
          http.atop(TLS(() => ssl, _ => scala.util.Try {
            require(Option(ssl.getApplicationProtocol).forall(p => p.isEmpty || p == "http/1.1"),
              "TLS selected a protocol other than http/1.1")
            require(setup.advance(Signal.Verify) == Handshake.Verified, "TLS setup ended during shutdown")
          }, TLSClosing.ignoreCancel))
        case None         => http.atop(TLSPlacebo())
      }
      // After wrapping its final record the engine can otherwise wait for
      // close_notify indefinitely. At that point stop receiving ciphertext,
      // but allow every buffered output record to finish its socket write.
      val ciphertext = KillSwitches.shared("tls-input")
      // Keep at most one read ahead while the codec waits for a route.
      // An actual socket error also aborts outbound demand. Clean FIN
      // merely completes input and never steals a queued response.
      val read = Source.unfoldAsync(()) { _ =>
        val next = peer.read()
        next.failed.foreach(abort.abort)(ExecutionContext.parasitic)
        next.map(_.map(bytes => () -> ByteString.fromByteBuffer(bytes)))(ExecutionContext.parasitic)
      }.buffer(1, OverflowStrategy.backpressure).via(abort.flow).via(ciphertext.flow)
      val write = Flow[ByteString].via(abort.flow).toMat(
        Sink.foreachAsync(1) { (bytes: ByteString) =>
          val written = peer.write(bytes.asByteBuffer)
          if (engine.exists(_.isOutboundDone)) ciphertext.shutdown()
          written
        }
      )(Keep.right)
      val socket = Flow.fromSinkAndSourceMat(write, read)(Keep.left)
      // A client FIN is not the end of the output. Only the HTTP layer
      // can decide when it has finished sending every selected answer.
      val application = Flow[HttpRequest].mapAsync(1)(serve).concat(Source.maybe[HttpResponse])
      application.joinMat(protocol.joinMat(socket)(Keep.right))(Keep.right).run()
        .map(_ => ())(ExecutionContext.parasitic)
    }
    // A caller can disable coordinated shutdown. In that case the JVM
    // listener must still stop when the actor system ceases to exist.
    // Once drained this callback no longer retains the listener.
    binding.foreach { live =>
      Future.firstCompletedOf(Seq(system.whenTerminated, live.whenTerminated))(ExecutionContext.parasitic)
        .onComplete { _ =>
          if (!live.whenTerminated.isCompleted) live.terminate(Duration.Zero)
        }(ExecutionContext.parasitic)
    }(ExecutionContext.parasitic)
    binding
  }

  private def watched(request: HttpRequest, call: HttpConnection.Invocation): HttpRequest = {
    import HttpEntity.{Chunked, ChunkStreamPart, Default}
    def watch[A] = Flow[A].watchTermination { (_, done) =>
      done.onComplete(_ => call.uploaded())(ExecutionContext.parasitic)
    }
    request.entity match {
      case body: Default => request.withEntity(body.copy(data = body.data.via(watch[ByteString])))
      case body: Chunked => request.withEntity(body.copy(chunks = body.chunks.via(watch[ChunkStreamPart])))
      case _             => request
    }
  }
}
