package zio.http.netty.server

import zio.UIO

/** Lets adapter tests control the driver's request lifetime without opening a socket. */
final class TestRequest {
  val scope = new ServerResponseScope
  def end: UIO[Unit] = scope.end
}
