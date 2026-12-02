package spoonbill.security.jdbc

import java.time.Instant
import javax.sql.DataSource
import scala.concurrent.{ExecutionContext, Future}
import spoonbill.security.CredentialVault
import spoonbill.core.auth.{BrowserOwnership, BrowserPersistenceLimits}

private[jdbc] object ReplacementSqlProvider {
  def create(source: DataSource, realm: String, clock: () => Instant, host: JdbcHostSessions[String],
    key: Array[Byte])(using ec: ExecutionContext): JdbcBrowserPersistence[Future, String] =
    new JdbcBrowserPersistence(source, ec, realm, "session", clock, host, CredentialVault.aesGcm(key), BrowserOwnership.ExclusiveScope,
      BrowserPersistenceLimits(maxDeliveries = 2))
}
