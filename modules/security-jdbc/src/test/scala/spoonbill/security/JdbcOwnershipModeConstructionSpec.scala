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
}
