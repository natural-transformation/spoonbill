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
  def acquire(): F[Either[Rejection, StateManager[F]]]
  def live: F[Boolean]
  def release(): F[Unit]
}
