package spoonbill.state.ownership

import spoonbill.core.security.ViewKey
import StorageProtocol.*

/** One evaluation of a render. Retain the identity needed for cancellation,
  * never the encoded state or the buffered response. Only the worker which
  * records a submission may commit it. Cleanup never submits a render.
  */
private[ownership] object RemoteRenderMachine {
  enum Cleanup {
    case CancelReserve(lease: Lease, key: ViewKey, id: OperationId)
    case Abort(token: RenderToken)
    case CancelPublish(token: RenderToken, id: OperationId)
  }

  enum State {
    case Empty
    case Started(lease: Lease, key: ViewKey)
    case Reserving(lease: Lease, key: ViewKey, id: OperationId)
    case Held(token: RenderToken)
    case Publishing(token: RenderToken, id: OperationId)
    case Confirmed(token: RenderToken)
    case Closed(reason: Rejection)

    def start(lease: Lease, key: ViewKey, full: Boolean): State = this match {
      case Empty if full => Closed(Rejection.Capacity)
      case Empty         => Started(lease, key)
      case _             => this
    }

    def refusal: Option[Rejection] = this match {
      case Closed(reason) => Some(reason)
      case _              => None
    }

    /** A mismatched id or answer is a protocol failure. The interpreter
      * stops the epoch and cleans up using only the last trusted state.
      */
    def submit(id: OperationId): Option[State] = this match {
      case Started(lease, key) if id != null && id.store == lease.store && id.value > lease.epoch =>
        Some(Reserving(lease, key, id))
      case Held(token) if id != null && id.store == token.page.store && id.value > token.reservation.value =>
        Some(Publishing(token, id))
      case _ => None
    }

    def answer(result: Result): Option[State] = (this, result) match {
      case (Reserving(lease, key, id), Result.Reserved(token)) if matches(token, lease, key, id) =>
        Some(Held(token))
      case (Publishing(token, _), Result.Published(page)) if page == token.page =>
        Some(Confirmed(token))
      case (Reserving(lease, key, _), Result.Rejected(reason)) if reason != null => Some(Started(lease, key))
      case (Publishing(token, _), Result.Rejected(reason)) if reason != null    => Some(Held(token))
      case _ => None
    }

    def close(reason: Rejection): (State, Option[Cleanup]) = this match {
      case Closed(_) => (this, None)
      case _ =>
        val work = this match {
          case Reserving(lease, key, id) => Some(Cleanup.CancelReserve(lease, key, id))
          case Held(token)               => Some(Cleanup.Abort(token))
          case Publishing(token, id)     => Some(Cleanup.CancelPublish(token, id))
          case _                         => None
        }
        (Closed(reason), work)
    }
  }

  def matches(token: RenderToken, lease: Lease, key: ViewKey, id: OperationId): Boolean =
    token != null && token.reservation == id && token.lease == lease && token.page.key == key
}
