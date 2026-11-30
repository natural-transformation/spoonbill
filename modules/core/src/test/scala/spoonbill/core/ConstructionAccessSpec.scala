package spoonbill.core

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/**
 * The checked records build their values directly only inside their own
 * package. Everyone else, providers included, goes through the factories.
 */
class ConstructionAccessSpec extends AnyFlatSpec with Matchers {
  "Outside their packages, the checked records" should "offer their factories and no apply or copy" in {
    import scala.compiletime.testing.typeChecks
    // Each refused snippet has a control that differs only in the private member.
    // typeChecks runs when this file compiles, and incremental compilation does
    // not see the names inside the strings: after changing a record's access,
    // clean this module before trusting the result.
    typeChecks(
      """spoonbill.core.auth.BrowserCeremonyRecord(null, null, null, 0L, "p", null, None, null)"""
    ) shouldBe false
    typeChecks(
      """spoonbill.core.auth.BrowserCeremonyRecord.reconstitute(null, null, null, 0L, "p", null, None, null)"""
    ) shouldBe true
    typeChecks("""(??? : spoonbill.core.auth.BrowserCeremonyRecord).copy(generation = 1L)""") shouldBe false
    typeChecks("""(??? : spoonbill.core.auth.BrowserCeremonyRecord).generation""") shouldBe true
    typeChecks("""spoonbill.core.auth.BrowserReplacementReservation(null, null, null)""") shouldBe false
    typeChecks("""spoonbill.core.auth.BrowserReplacementReservation.reconstitute(null, null, null)""") shouldBe true
    typeChecks("""(??? : spoonbill.core.auth.BrowserReplacementReservation).copy(expiresAt = null)""") shouldBe false
    typeChecks("""(??? : spoonbill.core.auth.BrowserReplacementReservation).expiresAt""") shouldBe true
    typeChecks(
      """spoonbill.core.security.OperationAuthorization(
        spoonbill.core.security.Identifiers.OperationAuthorizationId.fromUuid(null), null, null, null, null)"""
    ) shouldBe false
    typeChecks(
      """spoonbill.core.security.OperationAuthorization.reconstitute(
        spoonbill.core.security.Identifiers.OperationAuthorizationId.fromUuid(null), null, null, null, null)"""
    ) shouldBe true
    typeChecks("""(??? : spoonbill.core.security.OperationAuthorization).copy(expiresAt = null)""") shouldBe false
    typeChecks("""(??? : spoonbill.core.security.OperationAuthorization).expiresAt""") shouldBe true
    // The ownership record's constructor is private to the record itself.
    typeChecks(
      """spoonbill.core.security.ViewOwnership(
        ???, null, spoonbill.core.security.Versions.ViewOwnershipEpoch.initial, None)"""
    ) shouldBe false
    typeChecks(
      """spoonbill.core.security.ViewOwnership.reconstitute(
        ???, null, spoonbill.core.security.Versions.ViewOwnershipEpoch.initial, None)"""
    ) shouldBe true
    typeChecks("""(??? : spoonbill.core.security.ViewOwnership).copy(owner = None)""") shouldBe false
    typeChecks("""(??? : spoonbill.core.security.ViewOwnership).owner""") shouldBe true
  }
}
