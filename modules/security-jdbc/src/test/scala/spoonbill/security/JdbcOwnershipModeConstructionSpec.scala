package spoonbill.security

import org.scalatest.flatspec.AnyFlatSpec
import spoonbill.security.jdbc.*

class JdbcOwnershipModeConstructionSpec extends AnyFlatSpec {
  "Shared ownership" should "require a held host to configure concurrent checks" in {
    assertCompiles("""
      def sharedHeld(host: JdbcHeldHostSessions[String], checks: JdbcConcurrentChecks) =
        JdbcOwnershipMode.SharedHeld(host, Some(checks))
    """)
    assertCompiles("""
      def exclusive(host: JdbcHostSessions[String], checks: JdbcConcurrentChecks) =
        JdbcOwnershipMode.Exclusive(host, Some(checks))
    """)
    assertDoesNotCompile("""
      def shared(host: JdbcHostSessions[String], checks: JdbcConcurrentChecks) =
        JdbcOwnershipMode.Shared(host, Some(checks))
    """)
    assertDoesNotCompile("""
      def sharedHeld(host: JdbcHostSessions[String], checks: JdbcConcurrentChecks) =
        JdbcOwnershipMode.SharedHeld(host, Some(checks))
    """)
  }

  it should "keep the session engine behind provider enrollment" in {
    assertDoesNotCompile("""
      new JdbcBrowserSessions("realm", "session", () => java.time.Instant.EPOCH, null)
    """)
  }

  it should "keep digest role types inside the JDBC implementation" in {
    assertCompiles("""
      def digest(text: String): spoonbill.core.security.Sha256Digest =
        spoonbill.core.security.Sha256Digest.ofUtf8(text)
    """)
    assertDoesNotCompile("""
      def binding(value: spoonbill.server.BrowserBindingSecret) = JdbcBindingDigest.from(value)
    """)
    assertDoesNotCompile("""
      def token(value: spoonbill.server.BrowserSessionToken) = JdbcTokenDigest.from(value)
    """)
  }

}
