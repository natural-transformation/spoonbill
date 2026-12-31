package zio.http.netty.server

import zio.{Scope, UIO}

/** The Netty request ends after the writer finishes, even when middleware
  * replaced the handler's response. A handler's own scope may end earlier.
  */
final class ServerResponseScope private[server] (scope: Scope) {
  def onEnd(release: UIO[Unit]): UIO[Unit] = scope.addFinalizer(release)
}
