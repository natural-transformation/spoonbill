package spoonbill.state.ownership

import spoonbill.core.security.ViewKey
import spoonbill.state.{StateManager, StateSerializer}
import StorageProtocol.*

/** A service renders a page and claims it once, for the entire logical
  * view. An unguarded browser can only attach to a fresh generation.
  */
private[spoonbill] trait PageStore[F[_]] extends AutoCloseable {
  def renderLoaded[S: StateSerializer, A](key: ViewKey, freshFor: Millis)(load: => F[S])(
    build: (PageRef, S) => F[A]
  ): F[Either[Rejection, A]]

  def attach(page: PageRef, setup: PageStore.Setup[F])(use: PageStore.View[F] => F[Unit]): F[Either[Rejection, Unit]]

  def onShutdown(stop: () => Unit): Boolean
  def removeShutdownListener(stop: () => Unit): Unit

  /** True once this store has permanently stopped. Local lease replacement is temporary. */
  def isStopped: Boolean
}

/** Only the guard may proceed from observing a source to taking ownership. */
private[spoonbill] trait GuardedPageStore[F[_]] extends PageStore[F] {
  def remote: Boolean
  def guarded(page: PageRef, retention: Retention): F[Option[GuardedPage[F]]]
}

private[spoonbill] object PageStore {
  trait View[F[_]] {
    def manager: StateManager[F]
    def attachedManager: StateManager[F]
    def live: F[Boolean]
  }

  trait Setup[F[_]] {
    /** Install the exact cancellation before dispatching remote work.
      * A setup that already timed out refuses the attachment.
      */
    def begin(cancel: () => F[Unit]): Boolean

    /** Wake a disconnected view even when no transport is pulling output. */
    def lost(): Unit
  }
}
