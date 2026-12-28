package spoonbill.http

import java.net.SocketAddress
import java.nio.channels.AsynchronousChannelGroup
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicReference
import spoonbill.data.BytesLike
import spoonbill.data.syntax._
import spoonbill.effect.{Decoder, Effect, Stream}
import spoonbill.http.io.{RawDataSocket, ServerSocket, SocketCloseDispatcher}
import spoonbill.effect.syntax._
import spoonbill.http.protocol.{Http11, ResponseFramingMachine}
import spoonbill.web.{Request, Response}
import scala.concurrent.ExecutionContext
import scala.concurrent.duration._
import scala.util.control.NonFatal

object HttpServer {

  /**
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
    closeNotificationWorkers: Int = 2
  )(
    f: Request[Stream[F, B]] => F[Response[Stream[F, B]]]
  )(implicit ec: ExecutionContext): F[ServerSocket.ServerSocketHandler[F]] =
    withConnection[F, B](address, backlog, bufferSize, group, gracefulShutdown,
      maxRequestHeaderBytes, requestHeaderTimeout, requestBodyTimeout, maxChunkLineBytes, maxTrailerBytes,
      maxConnections, closeNotificationWorkers) { (request, client, transport) =>
      val input = new HttpUpgradeInput[F, B](request.body, transport)
      Effect[F].delayAsync(f(request.copy(body = input))).flatMap { response =>
        Effect[F].delay(input.seal()).flatMap { claimed =>
          if (claimed && response.status != Response.Status.SwitchingProtocols)
            client.shutdown() *> response.body.cancel().recover { case NonFatal(_) => () } *>
              Effect[F].fail(new IllegalStateException("Accepted WebSocket upgrade must return HTTP 101"))
          else Effect[F].pure(response)
        }
      }.recoverF { case NonFatal(error) =>
        Effect[F].delay(input.seal()).flatMap { claimed =>
          (if (claimed) client.shutdown() else Effect[F].unit) *> Effect[F].fail(error)
        }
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
    closeNotificationWorkers: Int = 2
  )(
    f: (Request[Stream[F, B]], RawDataSocket[F, B], Stream[F, B]) => F[Response[Stream[F, B]]]
  )(implicit ec: ExecutionContext): F[ServerSocket.ServerSocketHandler[F]] = {

    require(requestHeaderTimeout > Duration.Zero, "requestHeaderTimeout must be positive")
    require(requestBodyTimeout > Duration.Zero, "requestBodyTimeout must be positive")
    Effect[F].delayAsync {
    val InternalServerErrorMessage = BytesLike[B].ascii("Internal server error")
    val http11                     = new Http11[B](maxRequestHeaderBytes, maxChunkLineBytes, maxTrailerBytes)
    val closeDispatcher = new SocketCloseDispatcher(maxConnections, closeNotificationWorkers)

    ServerSocket.accept[F, B](address, backlog, bufferSize, group, gracefulShutdown) { client =>
      closeDispatcher.reserve() match {
        case None => client.shutdown()
        case Some(reservation) if !client.admitCloseNotifications(reservation) =>
          reservation.cancel()
          client.shutdown()
        case Some(reservation) =>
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
          def abort[A](body: Stream[F, B], error: Throwable, report: Boolean): F[A] =
            Effect[F].delayAsync(client.shutdown()).recover { case NonFatal(_) => () } *>
              // A custom reporter may itself fail. Cleanup and the original
              // framing error must survive that failure.
              (if (report) Effect[F].delay(ec.reportFailure(error)).recover { case NonFatal(_) => () }
               else Effect[F].unit) *>
              Effect[F].delayAsync(body.cancel()).recover { case NonFatal(_) => () } *>
              Effect[F].fail(error)
          def serve(): F[Unit] = requests.pull().flatMap {
            case None => Effect[F].unit
            case Some(incoming) =>
              val request = incoming.request
              val sent = for {
                response <- f(request, client, input).recoverF {
                            case NonFatal(error) if (request.body match {
                              case body: RequestInputFailure => body.causedByInput(error)
                              case _ => false
                            }) => Effect[F].fail(error)
                            case NonFatal(error) =>
                              ec.reportFailure(error)
                              Stream(InternalServerErrorMessage).mat() map { body =>
                                Response(
                                  Response.Status.InternalServerError,
                                  body,
                                  Nil,
                                  Some(InternalServerErrorMessage.length)
                                )
                              }
                            }
                // Ownership transfers to the rendered stream. Its cancellation
                // is inert after EOF or suppression of a bodyless response.
                rendered <- {
                  // This handler returns exactly one response. A provisional
                  // status would leave the peer waiting for a final response.
                  val output = if (ResponseFramingMachine.interim(response.status.code))
                    Effect[F].fail[Http11.Rendered[F, B]](new Http11.InvalidFraming("Expected a final HTTP response"))
                  else http11.renderFor(response, request.method, incoming.version, ResponseFramingMachine.closes(request.headers))
                  output.recoverF { case NonFatal(error) => abort(response.body, error, report = true) }
                }
                _ <- rendered.bytes.foreach { bytes =>
                  if (bytes.isEmpty) Effect[F].unit else client.write(bytes)
                }.recoverF { case NonFatal(error) =>
                  // Failed sources and lost clients stay silent.
                  abort(rendered.bytes, error, report = error.isInstanceOf[Http11.ResponseLengthError])
                }
              } yield rendered.last
              // The decoder may already hold another request. Finish the
              // last response without dispatching anything after it.
              sent.flatMap(last => if (last) Effect[F].unit else serve())
          }
          val serving = serve().recoverF { case NonFatal(error) => finish() *> Effect[F].fail(error) } *> finish()
          def settled(): F[Unit] = Effect[F].delay(reservation.connectionFinished()) *> reservation.awaitReleased[F]()
          serving.recoverF { case NonFatal(error) => settled() *> Effect[F].fail(error) } *> settled()
      }
    }.map { server =>
      ServerSocket.ServerSocketHandler.beforeStop(server, () => Effect[F].delay(closeDispatcher.stopAdmission()))
    }.recoverF { case NonFatal(error) =>
      Effect[F].delay(closeDispatcher.stopAdmission()) *> Effect[F].fail(error)
    }
    }
  }
}
