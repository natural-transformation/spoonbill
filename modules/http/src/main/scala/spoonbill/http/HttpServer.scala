package spoonbill.http

import java.net.SocketAddress
import java.nio.channels.AsynchronousChannelGroup
import java.util.concurrent.{CancellationException, TimeoutException}
import java.util.concurrent.atomic.AtomicReference
import spoonbill.data.BytesLike
import spoonbill.data.syntax._
import spoonbill.effect.{Decoder, Effect, Stream, StreamOpeningException}
import spoonbill.http.io.{RawDataSocket, ServerSocket, SocketCloseDispatcher}
import spoonbill.effect.syntax._
import spoonbill.http.protocol.{Http11, ResponseFramingMachine}
import spoonbill.web.{Request, Response, ResponseCommitment, ResponseRefused}
import scala.concurrent.ExecutionContext
import scala.concurrent.duration._
import scala.util.control.NonFatal

object HttpServer {

  /** Shared by all concurrent unsized HTTP/1.0 responses of one listener. */
  def defaultHttp10StagingBytes: Long = Runtime.getRuntime.maxMemory() / 4

  /** Only the upgrade adapter, after a successful claim, can authorize
    * a protocol switch. A status code alone cannot transfer the socket.
    */
  private[spoonbill] enum Reply[A](val response: Response[A]) {
    case Ordinary(value: Response[A]) extends Reply[A](value)
    case Upgrade(value: Response[A]) extends Reply[A](value)

    def accepted: Boolean = this match {
      case Ordinary(value) => ResponseCommitment.isFinal(value.status.code)
      case Upgrade(value) => value.status == Response.Status.SwitchingProtocols
    }
  }

  /**
   * Unsized HTTP/1.0 responses are buffered up to maxHttp10ResponseBytes,
   * for at most http10ResponseTimeout, before writing a header. Source
   * failure or exceeding either bound produces 500 and closes the socket.
   * maxHttp10StagingBytes caps staging arrays for all such responses of
   * this listener, including pending writes. A response that cannot obtain
   * capacity gets a 500. For large or live responses use HTTP/1.1 or an
   * exact length.
   *
   * @see
   *   [[ServerSocket.bind]]
   */
  def apply[F[_]: Effect, B: BytesLike](
    address: SocketAddress,
    backlog: Int = 0,
    bufferSize: Int = 8096,
    group: Option[AsynchronousChannelGroup] = None,
    gracefulShutdown: Boolean = false,
    maxRequestHeaderBytes: Int = 16 * 1024,
    requestHeaderTimeout: FiniteDuration = 30.seconds,
    requestBodyTimeout: FiniteDuration = 30.seconds,
    maxChunkLineBytes: Int = 1024,
    maxTrailerBytes: Int = 16 * 1024,
    maxConnections: Int = 1024,
    closeNotificationWorkers: Int = 2,
    maxHttp10ResponseBytes: Int = 8 * 1024 * 1024,
    http10ResponseTimeout: FiniteDuration = 30.seconds,
    maxHttp10StagingBytes: Long = defaultHttp10StagingBytes
  )(
    f: Request[Stream[F, B]] => F[Response[Stream[F, B]]]
  )(implicit ec: ExecutionContext): F[ServerSocket.ServerSocketHandler[F]] = {
    withConnection[F, B](address, backlog, bufferSize, group, gracefulShutdown,
      maxRequestHeaderBytes, requestHeaderTimeout, requestBodyTimeout, maxChunkLineBytes, maxTrailerBytes,
      maxConnections, closeNotificationWorkers, maxHttp10ResponseBytes, http10ResponseTimeout, maxHttp10StagingBytes) { (request, client, transport) =>
      def dispatch(using owned: Effect[F]): F[Reply[Stream[F, B]]] = {
        val input = new HttpUpgradeInput[F, B](request.body, transport)
        owned.delayAsync(f(request.copy(body = input))).flatMap { response =>
          val claimed = input.seal()
          if (claimed && response.status != Response.Status.SwitchingProtocols)
            client.shutdown() *> owned.delayAsync(response.body.cancel()).recover { case NonFatal(_) => () } *>
              owned.fail[Reply[Stream[F, B]]](new IllegalStateException("Accepted WebSocket upgrade must return HTTP 101"))
          else if (claimed) owned.pure[Reply[Stream[F, B]]](Reply.Upgrade(response))
          else owned.pure[Reply[Stream[F, B]]](Reply.Ordinary(response))
        }.recoverF { case NonFatal(error) =>
          (if (input.seal()) client.shutdown() else owned.unit) *> owned.fail(error)
        }
      }
      dispatch(using Effect.bookkeeping(Effect[F]))
    }
  }

  /** Adapter boundary for observing and aborting an upgraded connection. */
  private[spoonbill] def withConnection[F[_]: Effect, B: BytesLike](
    address: SocketAddress,
    backlog: Int = 0,
    bufferSize: Int = 8096,
    group: Option[AsynchronousChannelGroup] = None,
    gracefulShutdown: Boolean = false,
    maxRequestHeaderBytes: Int = 16 * 1024,
    requestHeaderTimeout: FiniteDuration = 30.seconds,
    requestBodyTimeout: FiniteDuration = 30.seconds,
    maxChunkLineBytes: Int = 1024,
    maxTrailerBytes: Int = 16 * 1024,
    maxConnections: Int = 1024,
    closeNotificationWorkers: Int = 2,
    maxHttp10ResponseBytes: Int = 8 * 1024 * 1024,
    http10ResponseTimeout: FiniteDuration = 30.seconds,
    maxHttp10StagingBytes: Long = defaultHttp10StagingBytes
  )(
    f: (Request[Stream[F, B]], RawDataSocket[F, B], Stream[F, B]) => F[Reply[Stream[F, B]]]
  )(implicit ec: ExecutionContext): F[ServerSocket.ServerSocketHandler[F]] = {

    require(requestHeaderTimeout > Duration.Zero, "requestHeaderTimeout must be positive")
    require(requestBodyTimeout > Duration.Zero, "requestBodyTimeout must be positive")
    require(maxHttp10ResponseBytes >= 0, "maxHttp10ResponseBytes must be non-negative")
    require(http10ResponseTimeout > Duration.Zero, "http10ResponseTimeout must be positive")
    val application = Effect[F]
    // Refuse application dispatch through the selected effect as usual.
    // Once the server owns a socket, instrumented Future continuations
    // cannot veto close notification, response handoff or mandatory release.
    def listen(using internal: Effect[F]): F[ServerSocket.ServerSocketHandler[F]] = {
    val InternalServerErrorMessage = BytesLike[B].ascii("Internal server error")
    val http11                     = new Http11[B](maxRequestHeaderBytes, maxChunkLineBytes, maxTrailerBytes)
    val staging = new Http10Staging(maxHttp10StagingBytes)
    val closeDispatcher = new SocketCloseDispatcher(maxConnections, closeNotificationWorkers)

    ServerSocket.accept[F, B](address, backlog, bufferSize, group, gracefulShutdown) { client =>
      closeDispatcher.reserve() match {
        case None => client.shutdown()
        case Some(reservation) if !client.admitCloseNotifications(reservation) =>
          reservation.cancel()
          client.shutdown()
        case Some(reservation) =>
          // HTTP/1.0 always ends this connection. The buffer shares its
          // capacity with the listener until the write or shutdown ends.
          val buffer = staging.newBuffer()
          val deadline = new RequestDeadline(requestHeaderTimeout, () => client.shutdownFromDeadline())
          val bodyDeadline = new RequestDeadline(requestBodyTimeout, () => client.shutdownFromDeadline())
          val bodyLock = new Object
          var bodyState = HttpBodyOwnershipMachine.initial
          def bodyPending: Boolean = bodyLock.synchronized(HttpBodyOwnershipMachine.pending(bodyState))
          val detach = client.subscribeClose { _ => deadline.close(); bodyDeadline.close() }
          val input = Decoder(client.stream)
          val decoded = http11.decodeIncoming(input,
            () => bodyLock.synchronized {
              bodyState = HttpBodyOwnershipMachine.started(bodyState, new HttpBodyOwnershipMachine.Owner)
              bodyDeadline.start()
            },
            () => bodyLock.synchronized {
              if (!bodyDeadline.complete()) throw new RequestInputFailure.BodyDeadline
              bodyState = HttpBodyOwnershipMachine.completed(bodyState)
            })
          val requests = new Stream[F, Http11.Incoming[Stream[F, B]]] {
            def pull(): F[Option[Http11.Incoming[Stream[F, B]]]] = Effect[F].delayAsync {
              // Never reinterpret an unread/canceled body as the next request.
              if (bodyPending) client.shutdown().as(None)
              else {
                deadline.start()
                decoded.pull().map { request =>
                  if (!deadline.complete() && request.nonEmpty) throw new TimeoutException("HTTP request header assembly expired")
                  request.map { incoming =>
                    val value = incoming.request
                    val owner = bodyLock.synchronized(HttpBodyOwnershipMachine.owner(bodyState))
                    if (owner.isEmpty) incoming
                    else {
                      val input = value.body
                      @volatile var canceled = false
                      val inputFailure = new AtomicReference[Throwable]()
                      incoming.copy(request = value.copy(body = new Stream[F, B] with RequestInputFailure {
                        def causedByInput(error: Throwable): Boolean = inputFailure.get() eq error
                        def pull(): F[Option[B]] = Effect[F].delayAsync {
                          val previous = inputFailure.get()
                          if (canceled) Effect[F].none
                          else if (previous != null) Effect[F].fail(previous)
                          else input.pull().recoverF { case NonFatal(error) =>
                            val failure = if (RequestInputFailure.expected(error)) {
                              inputFailure.compareAndSet(null, error)
                              inputFailure.get()
                            } else error
                            client.shutdown() *> Effect[F].fail(failure)
                          }
                        }
                        // Retain transport ownership so an early refusal can still
                        // send its response, then close instead of reusing framing.
                        def cancel(): F[Unit] = Effect[F].delay {
                          bodyLock.synchronized {
                            bodyState = HttpBodyOwnershipMachine.canceled(bodyState, owner.get)
                            canceled = true
                          }
                        }
                      }))
                    }
                  }
                }.recoverF { case error: Http11.InvalidFraming =>
                  client.write(BytesLike[B].ascii("HTTP/1.1 400 Bad Request\r\nConnection: close\r\nContent-Length: 0\r\n\r\n")) *>
                    client.shutdown() *> Effect[F].fail(error)
                }
              }
            }
            def cancel(): F[Unit] = Effect[F].delay(deadline.close()) *> client.shutdown()
          }
          def finish(): F[Unit] = Effect[F].delay {
            deadline.close()
            bodyDeadline.close()
            detach()
          } *> client.shutdown()
          // A body finalizer may wait for physical closure. Preserve the
          // original failure even if either part of cleanup also fails.
          def release(body: Stream[F, B], error: Throwable, report: Boolean): F[Unit] = Effect[F].uncancelable {
            Effect[F].delayAsync(client.shutdown()).recover { case NonFatal(_) => () } *>
              Effect[F].delay(buffer.release()) *>
              // A custom reporter may itself fail. Cleanup and the original
              // framing error must survive that failure.
              (if (report) Effect[F].delay(ec.reportFailure(error)).recover { case NonFatal(_) => () }
               else Effect[F].unit) *>
              Effect[F].delayAsync(body.cancel()).recover { case _ => () }
          }
          def abort[A](body: Stream[F, B], error: Throwable, report: Boolean): F[A] =
            release(body, error, report) *> Effect[F].fail(error)
          def serve(): F[Unit] = requests.pull().flatMap {
            case None => Effect[F].unit
            case Some(incoming) =>
              val request = incoming.request
              def inputFailure(error: Throwable): Boolean = request.body match {
                case body: RequestInputFailure => body.causedByInput(error)
                case _ => false
              }
              val sent = for {
                reply <- application.delayAsync(f(request, client, input)).recoverF {
                            case NonFatal(error) if inputFailure(error) => Effect[F].fail(error)
                            case NonFatal(error) =>
                              ec.reportFailure(error)
                              Stream(InternalServerErrorMessage).mat() map { body =>
                                Reply.Ordinary(Response(
                                  Response.Status.InternalServerError,
                                  body,
                                  Nil,
                                  Some(InternalServerErrorMessage.length)
                                ))
                              }
                            }
                response = reply.response
                // Do not lose the source between timed preparation and
                // rejection cleanup. The actual writer stays interruptible.
                prepared <- Effect[F].uncancelable {
                  // No headers were committed. The source finalizer may
                  // itself wait for the client to observe the close.
                  def reject(reason: Throwable): F[Unit] = {
                    val report = reason match {
                      case _: CancellationException | _: ResponseRefused => false
                      case _ => !inputFailure(reason)
                    }
                    val rejection = BytesLike[B].ascii(
                      incoming.version.wire + " 500 Internal Server Error\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")
                    Effect[F].delayAsync(client.write(rejection)).recover { case NonFatal(_) => () } *>
                      release(response.body, reason, report)
                  }
                  if (!reply.accepted) {
                    val error = new Http11.InvalidFraming(s"Expected a final HTTP response, got ${response.status.code}")
                    reject(error) *> Effect[F].fail[Option[Http11.Rendered[F, B]]](error)
                  } else {
                    http11.renderFor(response, request.method, incoming.version,
                      ResponseFramingMachine.closes(request.headers), maxHttp10ResponseBytes, http10ResponseTimeout,
                      notify => client.subscribeClose(_ => notify()), buffer).map(Option(_)).recoverF {
                      case error: Http10Response.Rejected => reject(error.getCause).as(None)
                      case NonFatal(error) => abort(response.body, error, report = true)
                    }
                  }
                }
                last <- prepared match {
                  case None => Effect[F].pure(true) // Rejection has already closed the connection.
                  case Some(rendered) => rendered.bytes.foreach { bytes =>
                    if (bytes.isEmpty) Effect[F].unit else client.write(bytes)
                  }.recoverF { case NonFatal(error) =>
                    // A failed factory occurs after the route has returned.
                    // Leave ordinary source errors and disconnects to their owner.
                    val report = error.isInstanceOf[Http11.ResponseLengthError] || error.isInstanceOf[StreamOpeningException]
                    abort(rendered.bytes, error, report)
                  }.as(rendered.last)
                }
              } yield last
              // The decoder may already hold another request. Finish the
              // last response without dispatching anything after it.
              sent.flatMap(last => if (last) Effect[F].unit else serve())
          }
          val serving = buffer.use(Effect[F].guarantee(Effect[F].delayAsync(serve()))(finish()))
          def settled(): F[Unit] = Effect[F].delay(reservation.connectionFinished()) *> reservation.awaitReleased[F]()
          serving.recoverF { case NonFatal(error) => settled() *> Effect[F].fail(error) } *> settled()
      }
    }.map { server =>
      ServerSocket.ServerSocketHandler.beforeStop(server, () => Effect[F].delay(closeDispatcher.stopAdmission()))
    }.recoverF { case NonFatal(error) =>
      Effect[F].delay(closeDispatcher.stopAdmission()) *> Effect[F].fail(error)
    }
    }
    application.delayAsync(listen(using Effect.bookkeeping(application)))
  }
}
