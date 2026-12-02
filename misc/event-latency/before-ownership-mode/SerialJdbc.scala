package bench

import java.time.Instant
import javax.sql.DataSource
import scala.concurrent.{ExecutionContext, Future}
import spoonbill.security.jdbc.*
import spoonbill.core.auth.BrowserOwnership

/** The serial exclusive workload also builds against the released 8.0.1 API. */
def serialJdbc(source: DataSource, blocking: ExecutionContext, host: JdbcHostSessions[String],
  vault: BenchCredentialVault): JdbcBrowserPersistence[Future, String] =
  new JdbcBrowserPersistence(source, blocking, GuardedMain.scope.realm, GuardedMain.scope.cookieNamespace,
    () => Instant.now(), host, vault, BrowserOwnership.ExclusiveScope)
