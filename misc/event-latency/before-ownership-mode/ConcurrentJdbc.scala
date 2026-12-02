package bench

import java.time.Instant
import javax.sql.DataSource
import scala.concurrent.{ExecutionContext, Future}
import spoonbill.security.jdbc.*
import spoonbill.core.auth.BrowserOwnership

def concurrentJdbc(setup: GuardedMain.JdbcSetup, checks: JdbcConcurrentChecks): JdbcBrowserPersistence[Future, String] =
  new JdbcBrowserPersistence(setup.source, setup.blocking, GuardedMain.scope.realm, GuardedMain.scope.cookieNamespace,
    () => Instant.now(), setup.host, setup.vault, BrowserOwnership.ExclusiveScope, concurrentChecks = Some(checks))

def sharedJdbc(source: DataSource, blocking: ExecutionContext, host: SharedHost, vault: BenchCredentialVault,
  clockSource: DataSource, cap: Int): JdbcBrowserPersistence[Future, String] = {
  host match {
    case held: SharedHeldHost if cap > 0 =>
      JdbcBrowserPersistence.sharedViewsWithConcurrentChecks(source, blocking, GuardedMain.scope.realm,
        GuardedMain.scope.cookieNamespace, () => Instant.now(), held, vault, JdbcConcurrentChecks(clockSource, cap))
    case _ =>
      new JdbcBrowserPersistence(source, blocking, GuardedMain.scope.realm, GuardedMain.scope.cookieNamespace,
        () => Instant.now(), host, vault, BrowserOwnership.SharedViews, clockSource = Some(clockSource))
  }
}
