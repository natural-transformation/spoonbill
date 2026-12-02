package spoonbill.security.jdbc

import java.sql.Connection
import java.time.Instant
import java.util.UUID
import spoonbill.core.auth.HostPrincipalStamp
import spoonbill.core.security.Sha256Digest
import spoonbill.security.transaction.OperationError

private[jdbc] final case class PreparedBrowserSession(
  completionId: UUID,
  hostCompletionId: UUID,
  hostSessionId: UUID,
  bindingHash: Sha256Digest,
  tokenHash: Sha256Digest,
  expectedSlotGeneration: Long,
  sessionExpiresAt: Instant,
  completionExpiresAt: Instant
) {
  override def toString: String = "PreparedBrowserSession(<redacted>)"
}

private[jdbc] final case class PreparedReceipt(completionId: UUID, hostSessionId: UUID, expectedSlotGeneration: Long)
private[jdbc] final case class ActiveBrowserSession(hostSessionId: UUID, generation: Long, expiresAt: Instant)

/**
 * Safe exception used by the host's shared preparation transaction. It must
 * escape that transaction so rejected preparation also rolls back factor
 * consumption, host session/completion rows and audit writes.
 */
private[jdbc] final class JdbcAuthException(val error: OperationError, cause: Throwable)
    extends RuntimeException(s"Browser session operation rejected: $error", cause) {
  def this(error: OperationError) = this(error, null)
}

/**
 * Trusted host integration. These are blocking SQL hooks, not browser input.
 * isCurrent must validate the real host session/account policy on every call.
 * It runs before the framework slot lock; acquire necessary host row locks here
 * in the same order used by host preparation. acknowledge must be idempotent.
 * isCurrent is repeated after the slot lock with a fresh time, so those same
 * host locks must be reentrant; do not acquire a different lock set on retry.
 * Use only the supplied connection: never commit, roll back, close, await async
 * work or perform network IO. Host policy remains authoritative.
 */
private[jdbc] trait HostSessionHooks {
  def isCurrent(connection: Connection, hostSessionId: UUID, now: Instant): Boolean

  /**
   * Pending replacements additionally require the exact recorded successor
   * stamp. The provider compares it under the same host locks as isCurrent.
   */
  def isReplacementCurrent(
    connection: Connection,
    hostSessionId: UUID,
    expected: HostPrincipalStamp,
    now: Instant
  ): Boolean = false
  def acknowledge(connection: Connection, hostCompletionId: UUID, hostSessionId: UUID, now: Instant): Unit
}
