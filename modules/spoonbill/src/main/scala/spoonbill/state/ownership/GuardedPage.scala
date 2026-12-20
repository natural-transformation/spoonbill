package spoonbill.state.ownership

import spoonbill.state.StateManager
import StorageProtocol.{PageRef, Rejection}

/**
 * One attach's observation before opening its guard. It grants no access to
 * the payload. Install this handle in the attachment before acquisition so
 * cancellation can seal it even if the manager never reaches the caller.
 */
private[spoonbill] trait GuardedPage[F[_]] {
  def page: PageRef
  def recovering: Boolean
  /** A remote owner can be revoked while the application awaits input. */
  def onLoss(stop: () => Unit): Unit = ()
  /** Reconstructed roots cannot survive release or lease loss before confirmation. */
  def acquire(reconstruct: Boolean = false): F[Either[Rejection, StateManager[F]]]
  /** Claim the marker provisionally and start a new, empty, view-local manager. */
  def acquireProjected(): F[Either[Rejection, StateManager[F]]]
  def confirmReconstruction(): F[Boolean]
  def live: F[Boolean]
  def release(): F[Unit]
}
