package spoonbill.security.jdbc

import spoonbill.core.auth.BrowserOwnership

/** The host contract, ownership and check concurrency for one JDBC deployment. */
sealed trait JdbcOwnershipMode[P] {
  def host: JdbcHostSessions[P]
  def concurrentChecks: Option[JdbcConcurrentChecks]
  private[jdbc] def ownership: BrowserOwnership
}

object JdbcOwnershipMode {
  /** One provider owns the scope. Concurrent checks renew its durable clock lease in the background. */
  final case class Exclusive[P](host: JdbcHostSessions[P], concurrentChecks: Option[JdbcConcurrentChecks] = None)
      extends JdbcOwnershipMode[P] {
    private[jdbc] def ownership = BrowserOwnership.ExclusiveScope
  }

  /** Multiple providers fence each view independently. Checks use ordinary resolve even for
    * a held-capable host. Select SharedHeld to preserve an idle refresh in onAcceptedAt.
    */
  final case class Shared[P](host: JdbcHostSessions[P]) extends JdbcOwnershipMode[P] {
    def concurrentChecks = None
    private[jdbc] def ownership = BrowserOwnership.SharedViews
  }

  /** Authenticated view checks resolve the host once and decide expiry at one durable clock checkpoint.
    * With concurrent checks, eligible reads share the realm lock after enrollment. Writers keep the
    * exclusive lock. A deadlocked check can retry once before the accepted hook starts.
    */
  final case class SharedHeld[P](heldHost: JdbcHeldHostSessions[P], concurrentChecks: Option[JdbcConcurrentChecks] = None)
      extends JdbcOwnershipMode[P] {
    def host: JdbcHostSessions[P] = heldHost
    private[jdbc] def ownership = BrowserOwnership.SharedViews
  }
}
