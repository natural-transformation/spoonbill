package spoonbill.server

import scala.concurrent.Future
import spoonbill.server.internal.services.ManagedHttpService

/** One application's HTTP and WebSocket routes. Open once, install cleanup
  * before awaiting registration and lend routes to any number of listeners.
  * A simple actor HTTP app takes ownership of a handle returned by service.
  */
final class ManagedHttpRoutes[+A] private[spoonbill] (owner: ManagedHttpService[A]) extends AutoCloseable {
  def routes: A = owner.routes

  /** Initial registration result. Check isReady again before publishing a listener. */
  def started: Future[Unit] = owner.started
  def isReady: Boolean = owner.isReady

  /** Stop admission and initiate page retirement. Borrowed listeners remain
    * the caller's responsibility. Safe during startup and on repeated calls.
    */
  def close(): Unit = owner.close()

  /** The page service's shutdown result, including terminal lease loss.
    * Keep the timer and workers alive through this result. Listener and
    * application callbacks may still be draining.
    */
  def termination: Future[Unit] = owner.termination

  private[spoonbill] def bind[B](install: ManagedHttpService.Shutdown => Unit)(
    listen: A => Future[B]
  )(terminate: B => Future[Unit]): Future[B] = owner.bind(install)(listen)(terminate)
}
