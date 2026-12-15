package zio.http

import zio.{Promise, Task, Trace, UIO, ZIO}

/** Run the actual handler in ZIO HTTP's package-private upgrade body.
  * The peer completes the handshake and stays connected until the server aborts.
  */
object TestWebSocket {
  def run(response: Response, closed: Promise[Nothing, Unit]): Task[Unit] = {
    val channel = new WebSocketChannel {
      def awaitShutdown(implicit trace: Trace): UIO[Unit] = closed.await
      def shutdown(implicit trace: Trace): UIO[Unit] = closed.succeed(()).unit
      def receive(implicit trace: Trace): Task[WebSocketChannelEvent] = ZIO.never
      def receiveAll[R, E](f: WebSocketChannelEvent => ZIO[R, E, Any])(implicit trace: Trace): ZIO[R, E, Unit] =
        f(ChannelEvent.UserEventTriggered(ChannelEvent.UserEvent.HandshakeComplete)) *> ZIO.never
      def send(in: WebSocketChannelEvent)(implicit trace: Trace): Task[Unit] = ZIO.dieMessage("Unexpected frame")
      def sendAll(in: Iterable[WebSocketChannelEvent])(implicit trace: Trace): Task[Unit] = ZIO.dieMessage("Unexpected frames")
    }
    response.body match {
      case Body.WebsocketBody(app) => ZIO.scoped(app.handler.runZIO(channel)).unit
      case _ => ZIO.fail(new IllegalStateException(s"Expected a WebSocket upgrade, got ${response.status}"))
    }
  }
}
