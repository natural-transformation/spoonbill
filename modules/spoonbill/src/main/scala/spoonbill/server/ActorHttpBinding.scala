package spoonbill.server

import java.net.InetSocketAddress
import scala.concurrent.Future
import scala.concurrent.duration.FiniteDuration

/** An HTTP/1 listener owned by a simple Akka or Pekko app.
  * The listener is independent of page retirement and borrowed listeners.
  */
trait ActorHttpBinding {
  def localAddress: InetSocketAddress

  /** Stop accepting TCP connections. Existing connections may still serve requests. */
  def unbind(): Future[Unit]

  /** Stop admission and allow accepted work to finish. At the deadline
    * force outstanding transports closed and fail this wait with TimeoutException.
    * A later wait can still observe the actual end of late routes and cleanups.
    */
  def terminate(deadline: FiniteDuration): Future[Unit]

  /** All sockets closed and all admitted operations settled. Bytes accepted
    * by the local kernel are not an application-level receipt from the peer.
    */
  def whenTerminated: Future[Unit]
}
