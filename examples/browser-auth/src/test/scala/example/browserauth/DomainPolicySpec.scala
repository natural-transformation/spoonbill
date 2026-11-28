package example.browserauth

import java.time.Instant
import java.util.concurrent.atomic.AtomicReference
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class DomainPolicySpec extends AnyFlatSpec with Matchers {
  private val start    = Instant.parse("2026-11-28T00:00:00Z")
  private val browserA = Vector.fill[Byte](32)(1)
  private val browserB = Vector.fill[Byte](32)(2)

  "DomainPolicy.RateLimit" should "bound mixed username and UUID attempts per browser and recover after the 60s window" in {
    val bob   = DomainPolicy.accounts.find(_.name == "bob").get
    val clock = new AtomicReference(start)
    val rate  = new DomainPolicy.RateLimit(() => clock.get())

    // Password check uses username "bob"; factor check uses bob.id.toString — both share one subject bucket.
    rate.admit(browserA, "bob") shouldBe true
    (1 to 4).foreach(_ => rate.admit(browserA, bob.id.toString) shouldBe true)
    rate.admit(browserA, "bob") shouldBe false
    rate.admit(browserA, bob.id.toString) shouldBe false
    rate.admit(browserA, "alice") shouldBe false

    // Independent browser binding still has its full quota.
    (1 to 5).foreach(_ => rate.admit(browserB, "bob") shouldBe true)
    rate.admit(browserB, "bob") shouldBe false

    clock.set(start.plusSeconds(59))
    rate.admit(browserA, "bob") shouldBe false

    clock.set(start.plusSeconds(60))
    rate.admit(browserA, "bob") shouldBe true
  }
}
