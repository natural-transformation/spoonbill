package example.browserauth

import java.util.UUID
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import spoonbill.security.transaction.OperationError

class AccountSpec extends AnyFlatSpec with Matchers {
  private val original = Account(new UUID(0L, 1L), "alice", 7L, true, Vector(1.toByte), None)

  "Account security changes" should "advance one version and preserve credentials while changing factor policy" in {
    val enabled = original.applySecurityChange(SecurityChange.EnableFactor).toOption.get
    enabled.version shouldBe 8L
    enabled.factor shouldBe Some(DomainPolicy.factorHash("123456"))
    val replaced = enabled.applySecurityChange(SecurityChange.ReplaceFactor).toOption.get
    replaced.version shouldBe 9L
    replaced.factor shouldBe Some(DomainPolicy.factorHash("654321"))
    val regenerated = replaced.applySecurityChange(SecurityChange.RegenerateRecovery).toOption.get
    regenerated shouldBe replaced.copy(version = 10L)
    val disabled = regenerated.applySecurityChange(SecurityChange.DisableFactor).toOption.get
    disabled shouldBe original.copy(version = 11L)
    original.version shouldBe 7L
    original.factor shouldBe None
  }

  it should "reject invalid transitions, disabled accounts and version exhaustion without wrapping" in {
    original.applySecurityChange(SecurityChange.ReplaceFactor) shouldBe Left(OperationError.HostDenied)
    original.applySecurityChange(SecurityChange.DisableFactor) shouldBe Left(OperationError.HostDenied)
    original.copy(factor = Some(Vector(2.toByte))).applySecurityChange(SecurityChange.EnableFactor) shouldBe
      Left(OperationError.HostDenied)
    SecurityChange.values.foreach { change =>
      original.copy(enabled = false).applySecurityChange(change) shouldBe Left(OperationError.HostDenied)
      original.copy(version = Long.MaxValue).applySecurityChange(change) shouldBe Left(OperationError.CapacityExceeded)
    }
    original
      .copy(version = Long.MaxValue - 1L)
      .applySecurityChange(SecurityChange.RegenerateRecovery)
      .map(_.version) shouldBe Right(Long.MaxValue)
  }
}
