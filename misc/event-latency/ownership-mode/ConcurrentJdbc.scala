package bench

import java.time.Instant
import javax.sql.DataSource
import scala.concurrent.{ExecutionContext, Future}
import spoonbill.security.jdbc.*

def concurrentJdbc(setup: GuardedMain.JdbcSetup, checks: JdbcConcurrentChecks): JdbcBrowserPersistence[Future, String] =
  new JdbcBrowserPersistence(setup.source, setup.blocking, GuardedMain.scope.realm, GuardedMain.scope.cookieNamespace,
    () => Instant.now(), JdbcOwnershipMode.Exclusive(setup.host, Some(checks)), setup.vault)

def sharedJdbc(source: DataSource, blocking: ExecutionContext, host: SharedHost, vault: BenchCredentialVault,
  clockSource: DataSource, cap: Int): JdbcBrowserPersistence[Future, String] = {
  val mode = host match {
    case held: SharedHeldHost => JdbcOwnershipMode.SharedHeld(held, Option.when(cap > 0)(JdbcConcurrentChecks(clockSource, cap)))
    case ordinary             => JdbcOwnershipMode.Shared(ordinary)
  }
  new JdbcBrowserPersistence(source, blocking, GuardedMain.scope.realm, GuardedMain.scope.cookieNamespace,
    () => Instant.now(), mode, vault, clockSource = Some(clockSource))
}
