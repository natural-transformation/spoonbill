package spoonbill.security.jdbc

import java.sql.Connection
import java.time.Instant
import java.util.UUID
import spoonbill.core.auth.BrowserSlot

/** Test adapter for the session characterization suite after the runtime split. */
private[jdbc] final class JdbcBrowserSessions(realm: String, namespace: String, clock: () => Instant, host: HostSessionHooks) {
  private val rows = new JdbcBrowserContext.SessionRows(realm, namespace, clock, host)
  private val authority = new JdbcBrowserViewAuthority.SessionAuthority(rows)
  private val preparation = new JdbcCeremonyStore.SessionPreparation(rows)
  def initialize(connection: Connection): Unit = JdbcBrowserPersistence.initializeSessions(connection)
  def prepareNew(connection: Connection, value: PreparedBrowserSession): PreparedReceipt = preparation.prepareNew(connection, value)
  def activateIn(connection: Connection, token: JdbcTokenDigest, binding: JdbcBindingDigest): ActiveBrowserSession = authority.activateIn(connection, token, binding)
  def logoutIn(connection: Connection, binding: JdbcBindingDigest): Long = authority.logoutIn(connection, binding)
  def slot(connection: Connection, binding: JdbcBindingDigest): Option[BrowserSlot] = rows.slot(connection, binding)
  def authorizeObservedIn[P](connection: Connection, bindingHash: JdbcBindingDigest, tokenHash: Option[JdbcTokenDigest],
    authorization: HostSessionAuthorization[P], expectedGeneration: Option[Long], viewFence: Option[JdbcViewFence],
    allowPending: Boolean): (JdbcBrowserAuthorization[P], Option[Long]) =
    authority.authorizeObservedIn(connection, bindingHash, tokenHash, authorization, expectedGeneration, viewFence, allowPending)
  def authorizeHeldIn[P](connection: Connection, bindingHash: JdbcBindingDigest, tokenHash: JdbcTokenDigest, expectedGeneration: Long,
    fence: JdbcViewFence, lockHost: UUID => Option[JdbcHeldResolution[P]], checkpoint: () => Instant): JdbcHeldAuthorization[P] =
    authority.authorizeHeldIn(connection, bindingHash, tokenHash, expectedGeneration, fence, lockHost, checkpoint)
}
