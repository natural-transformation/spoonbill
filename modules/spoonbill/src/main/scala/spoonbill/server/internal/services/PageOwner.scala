package spoonbill.server.internal.services

import spoonbill.Qsid
import spoonbill.effect.Effect
import spoonbill.internal.Frontend
import spoonbill.state.ownership.{PageStore, StateRepository}
import spoonbill.state.ownership.StorageProtocol.{PageRef, Rejection}

/** A transport may resume one document, even when a session id is reused. */
private[spoonbill] final case class SessionPage(qsid: Qsid, reference: Option[PageRef])

/** Checks always name the original claim. A new service lease cannot make this view live again. */
private[services] final class PageOwner[F[_]](val page: PageRef, val view: PageStore.View[F])(using F: Effect[F])
    extends Frontend.OutputAdmission[F] {
  private val refusals = new StateRepository.OwnerRefusals
  override private[spoonbill] def lostOwner(error: Throwable): Boolean = refusals.lost(error)
  def apply[A](value: A): F[A] = F.flatMap(view.live) { live =>
    if (live) F.pure(value) else F.fail(refusals.reject(Rejection.Lost))
  }
}
