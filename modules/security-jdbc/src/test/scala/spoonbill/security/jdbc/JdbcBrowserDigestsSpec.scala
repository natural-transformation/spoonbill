package spoonbill.security.jdbc

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import spoonbill.core.security.{DigestError, Sha256Digest}
import spoonbill.server.{BrowserBindingSecret, BrowserSessionToken}

class JdbcBrowserDigestsSpec extends AnyFlatSpec with Matchers {
  "JDBC digest roles" should "reuse the bearer digest and retain core digest compatibility" in {
    val binding = BrowserBindingSecret.fromString("a" * 43).toOption.get
    val token = BrowserSessionToken.fromString("b" * 43).toOption.get
    val bindingDigest: Sha256Digest = JdbcBindingDigest.from(binding)
    val tokenDigest: Sha256Digest = JdbcTokenDigest.from(token)
    bindingDigest should be theSameInstanceAs binding.digest
    tokenDigest should be theSameInstanceAs token.digest
    JdbcBindingDigest.read(Array.emptyByteArray) shouldBe Left(DigestError.InvalidLength)
    JdbcTokenDigest.read(Array.emptyByteArray) shouldBe Left(DigestError.InvalidLength)
  }

  it should "accept only the matching bearer at ingress" in {
    assertCompiles("""
      def ingress(binding: BrowserBindingSecret, token: BrowserSessionToken) =
        (JdbcBindingDigest.from(binding), JdbcTokenDigest.from(token))
    """)
    assertDoesNotCompile("""
      def swapped(token: BrowserSessionToken) = JdbcBindingDigest.from(token)
    """)
    assertDoesNotCompile("""
      def swapped(binding: BrowserBindingSecret) = JdbcTokenDigest.from(binding)
    """)
  }

  it should "reject swapped activation and ordinary or held authorization arguments" in {
    assertCompiles("""
      def correct(authority: JdbcBrowserViewAuthority.SessionAuthority, connection: java.sql.Connection,
        token: JdbcTokenDigest, binding: JdbcBindingDigest) = {
        authority.activateIn(connection, token, binding)
        authority.authorizeObservedIn[String](connection, binding, Some(token), null, None, None, false)
        authority.authorizeHeldIn[String](connection, binding, token, 1L, null, _ => None, () => java.time.Instant.EPOCH)
      }
    """)
    assertDoesNotCompile("""
      def swapped(authority: JdbcBrowserViewAuthority.SessionAuthority, connection: java.sql.Connection,
        token: JdbcTokenDigest, binding: JdbcBindingDigest) = authority.activateIn(connection, binding, token)
    """)
    assertDoesNotCompile("""
      def swapped(authority: JdbcBrowserViewAuthority.SessionAuthority, connection: java.sql.Connection,
        token: JdbcTokenDigest, binding: JdbcBindingDigest) =
        authority.authorizeObservedIn[String](connection, token, Some(binding), null, None, None, false)
    """)
    assertDoesNotCompile("""
      def swapped(authority: JdbcBrowserViewAuthority.SessionAuthority, connection: java.sql.Connection,
        token: JdbcTokenDigest, binding: JdbcBindingDigest) =
        authority.authorizeHeldIn[String](connection, token, binding, 1L, null, _ => None, () => java.time.Instant.EPOCH)
    """)
    assertDoesNotCompile("""
      def untyped(authority: JdbcBrowserViewAuthority.SessionAuthority, connection: java.sql.Connection,
        digest: Sha256Digest) = authority.activateIn(connection, digest, digest)
    """)
  }

  it should "preserve roles in stored records and single-role row lookups" in {
    assertCompiles("""
      def correct(row: PreparedBrowserSession, binding: JdbcBindingDigest, token: JdbcTokenDigest) =
        row.copy(bindingHash = binding, tokenHash = token)
      def lookup(rows: JdbcBrowserContext.SessionRows, connection: java.sql.Connection,
        binding: JdbcBindingDigest, token: JdbcTokenDigest) = {
        rows.slot(connection, binding)
        rows.rowByToken(connection, token)
      }
    """)
    assertCompiles("""
      def prepare(binding: JdbcBindingDigest, token: JdbcTokenDigest) = PreparedBrowserSession(
        java.util.UUID.randomUUID(), java.util.UUID.randomUUID(), java.util.UUID.randomUUID(),
        binding, token, 0L, java.time.Instant.EPOCH, java.time.Instant.EPOCH)
    """)
    assertDoesNotCompile("""
      def swapped(binding: JdbcBindingDigest, token: JdbcTokenDigest) = PreparedBrowserSession(
        java.util.UUID.randomUUID(), java.util.UUID.randomUUID(), java.util.UUID.randomUUID(),
        token, binding, 0L, java.time.Instant.EPOCH, java.time.Instant.EPOCH)
    """)
    assertDoesNotCompile("""
      def swapped(row: PreparedBrowserSession, binding: JdbcBindingDigest, token: JdbcTokenDigest) =
        row.copy(bindingHash = token, tokenHash = binding)
    """)
    assertDoesNotCompile("""
      def swapped(rows: JdbcBrowserContext.SessionRows, connection: java.sql.Connection, token: JdbcTokenDigest) =
        rows.slot(connection, token)
    """)
    assertDoesNotCompile("""
      def swapped(rows: JdbcBrowserContext.SessionRows, connection: java.sql.Connection, binding: JdbcBindingDigest) =
        rows.rowByToken(connection, binding)
    """)
    assertCompiles("""
      def correct(store: JdbcCeremonyStore[scala.concurrent.Future, String])(
        row: store.Replacement, binding: JdbcBindingDigest, token: JdbcTokenDigest) =
        row.copy(binding = binding, credential = token)
    """)
    assertDoesNotCompile("""
      def swapped(store: JdbcCeremonyStore[scala.concurrent.Future, String])(
        row: store.Replacement, binding: JdbcBindingDigest, token: JdbcTokenDigest) =
        row.copy(binding = token, credential = binding)
    """)
    assertCompiles("""
      def correct(store: JdbcCeremonyStore[scala.concurrent.Future, String])(
        row: store.ReplacementSession, binding: JdbcBindingDigest, token: JdbcTokenDigest) =
        row.copy(binding = binding, credential = token)
    """)
    assertDoesNotCompile("""
      def swapped(store: JdbcCeremonyStore[scala.concurrent.Future, String])(
        row: store.ReplacementSession, binding: JdbcBindingDigest, token: JdbcTokenDigest) =
        row.copy(binding = token, credential = binding)
    """)
  }
}
