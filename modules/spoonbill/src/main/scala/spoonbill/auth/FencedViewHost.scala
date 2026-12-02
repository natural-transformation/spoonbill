package spoonbill.auth

import java.time.Instant
import spoonbill.Qsid

/**
 * Internal atomic hosting hook for in-memory capabilities such as
 * [[spoonbill.recovery.InMemorySnapshotReferences]]. Operations execute under
 * the provider's monitor so capability records serialize with view ownership
 * and reclamation sweeps.
 */
private[spoonbill] trait FencedViewHost[F[_], P] {
  private[spoonbill] def fenced[A](view: BrowserView[P])(body: Instant => A): F[Either[BrowserFailure, A]]
  private[spoonbill] def bookkeeping[A](body: Instant => A): F[Either[BrowserFailure, A]]
  private[spoonbill] def onViewsReclaimed(listener: (Set[Qsid], Instant) => Unit): Unit
}
