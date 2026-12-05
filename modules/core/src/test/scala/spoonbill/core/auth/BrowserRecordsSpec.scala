package spoonbill.core.auth

import java.time.Instant
import java.util.UUID
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import spoonbill.core.security.Versions.ViewOwnershipEpoch

/**
 * The leaf records of `BrowserModels.scala` and `BrowserPersistenceUsage.scala`
 * refuse a missing value with `IllegalArgumentException`, as the other records
 * of the core do. Each case gives every other value a valid one, so only the
 * missing value can be the reason.
 */
class BrowserRecordsSpec extends AnyFlatSpec with Matchers {
  private val expiresAt = Instant.parse("2026-12-05T12:00:00Z")

  "A host principal" should "refuse a missing subject" in {
    intercept[IllegalArgumentException](HostPrincipal((), null, 0L, 0L, expiresAt))
  }

  it should "refuse a missing expiry" in {
    intercept[IllegalArgumentException](HostPrincipal((), "subject", 0L, 0L, null))
  }

  it should "keep a valid subject, both versions and the expiry in its stamp" in {
    HostPrincipal((), "subject", 1L, 2L, expiresAt).stamp shouldBe HostPrincipalStamp("subject", 1L, 2L, expiresAt)
  }

  "A browser challenge" should "refuse a missing subject" in {
    intercept[IllegalArgumentException](BrowserChallenge(null, 0L, 0L, "reference"))
  }

  it should "refuse a missing reference" in {
    intercept[IllegalArgumentException](BrowserChallenge("subject", 0L, 0L, null))
  }

  it should "be read back from storage only when the constructor would accept it" in {
    BrowserChallenge.reconstitute("subject", 1L, 2L, "reference") shouldBe
      Some(BrowserChallenge("subject", 1L, 2L, "reference"))
    // Where the constructor throws, a stored challenge is no challenge.
    BrowserChallenge.reconstitute(null, 1L, 2L, "reference") shouldBe None
    BrowserChallenge.reconstitute("subject", 1L, 2L, null) shouldBe None
    BrowserChallenge.reconstitute("", 1L, 2L, "reference") shouldBe None
    BrowserChallenge.reconstitute("subject", 1L, 2L, "r" * 257) shouldBe None
    BrowserChallenge.reconstitute("subject", -1L, 2L, "reference") shouldBe None
    BrowserChallenge.reconstitute("subject", 1L, -1L, "reference") shouldBe None
  }

  it should "check its fields when the case-class mirror builds it" in {
    intercept[IllegalArgumentException](
      BrowserChallenge.fromProduct(("subject", 1L, 2L, null: String))
    )
  }

  "Browser persistence limits" should "refuse a missing retention policy" in {
    intercept[IllegalArgumentException](BrowserPersistenceLimits(retention = null))
  }

  "A page of owned views" should "print a fixed text, also without views" in {
    val view =
      BrowserOwnedView(BrowserProviderScope("realm", "namespace"), "view", new UUID(1L, 2L), ViewOwnershipEpoch.initial)
    BrowserOwnedViewPage(Vector(view), Some("after")).toString shouldBe "BrowserOwnedViewPage(<redacted>)"
    BrowserOwnedViewPage(null, None).toString shouldBe "BrowserOwnedViewPage(<redacted>)"
  }
}
