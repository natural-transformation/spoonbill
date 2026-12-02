package spoonbill.security.jdbc

import java.sql.Connection
import java.time.Instant
import java.util.UUID

/**
 * Trusted, synchronous host authorization on the supplied transaction. Resolve
 * the current account/session policy and acquire all required host locks here,
 * before framework slot/view locks. The second invocation must reacquire only
 * those same locks and use the fresh supplied time. Never open another
 * connection, commit, roll back, close, or perform external IO.
 *
 * P must be an immutable value whose equality includes every security-relevant
 * identity/version field. Returning None denies authorization. A changed
 * principal between the two observations also denies it; an existing browser
 * session must never silently adopt a different host identity.
 */
private[jdbc] trait HostSessionAuthorization[P] {
  def authorize(connection: Connection, hostSessionId: UUID, now: Instant): Option[P]
}

/**
 * Server-owned view identity. Neither this fence nor a view ID authenticates a
 * browser: the binding, current session and host principal are checked with it.
 */
private[jdbc] final case class JdbcViewFence(viewId: String, ownerId: UUID, epoch: Long)

/**
 * Coherent observation, not a transferable permit for later domain writes.
 * Reauthorize inside the transaction which applies a protected mutation.
 */
private[jdbc] sealed trait JdbcBrowserAuthorization[+P] {
  def generation: Long
}

private[jdbc] object JdbcBrowserAuthorization {
  final case class Anonymous(generation: Long) extends JdbcBrowserAuthorization[Nothing]
  final case class Authenticated[P](session: ActiveBrowserSession, principal: P) extends JdbcBrowserAuthorization[P] {
    def generation: Long = session.generation
  }
}

/**
 * The outcome of one held shared-view check: the active session, the host
 * resolution held until settlement, the one durable instant that decided
 * every time rule, and the view's snapshot revision read under its lock. The
 * caller uses that instant for its renewals and the host's accepted hook, and
 * for nothing after the check.
 */
private[jdbc] final case class JdbcHeldAuthorization[P](
  session: ActiveBrowserSession,
  resolution: JdbcHeldResolution[P],
  at: Instant,
  snapshotRevision: Long
)
