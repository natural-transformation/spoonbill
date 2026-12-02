package spoonbill.security.jdbc

import java.sql.Connection
import java.time.Instant
import java.util.UUID
import spoonbill.core.auth.BrowserSlot
import spoonbill.core.security.Sha256Digest

/** Test adapter for the session characterization suite after the runtime split. */
private[jdbc] final class JdbcBrowserSessions(realm: String, namespace: String, clock: () => Instant, host: HostSessionHooks) {
  private val rows = new JdbcBrowserContext.SessionRows(realm, namespace, clock, host)
  private val authority = new JdbcBrowserViewAuthority.SessionAuthority(rows)
  private val preparation = new JdbcCeremonyStore.SessionPreparation(rows)
  def initialize(connection: Connection): Unit = JdbcBrowserPersistence.initializeSessions(connection)
  def prepareNew(connection: Connection, value: PreparedBrowserSession): PreparedReceipt = preparation.prepareNew(connection, value)
  def activateIn(connection: Connection, token: Sha256Digest, binding: Sha256Digest): ActiveBrowserSession = authority.activateIn(connection, token, binding)
  def logoutIn(connection: Connection, binding: Sha256Digest): Long = authority.logoutIn(connection, binding)
  def slot(connection: Connection, binding: Sha256Digest): Option[BrowserSlot] = rows.slot(connection, binding)
  def authorizeObservedIn[P](connection: Connection, bindingHash: Sha256Digest, tokenHash: Option[Sha256Digest],
    authorization: HostSessionAuthorization[P], expectedGeneration: Option[Long], viewFence: Option[JdbcViewFence],
    allowPending: Boolean): (JdbcBrowserAuthorization[P], Option[Long]) =
    authority.authorizeObservedIn(connection, bindingHash, tokenHash, authorization, expectedGeneration, viewFence, allowPending)
  def authorizeHeldIn[P](connection: Connection, bindingHash: Sha256Digest, tokenHash: Sha256Digest, expectedGeneration: Long,
    fence: JdbcViewFence, lockHost: UUID => Option[JdbcHeldResolution[P]], checkpoint: () => Instant): JdbcHeldAuthorization[P] =
    authority.authorizeHeldIn(connection, bindingHash, tokenHash, expectedGeneration, fence, lockHost, checkpoint)
}
