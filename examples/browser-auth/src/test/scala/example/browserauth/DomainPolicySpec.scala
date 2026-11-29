package example.browserauth

import java.time.Instant
import java.util.concurrent.atomic.AtomicReference
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import spoonbill.core.security.Sha256Digest

class DomainPolicySpec extends AnyFlatSpec with Matchers {
  private val start    = Instant.parse("2026-11-28T00:00:00Z")
  private val browserA = Sha256Digest.ofUtf8("browser A")
  private val browserB = Sha256Digest.ofUtf8("browser B")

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

  it should "count an account's name and UUID in one subject window that outlives the browser window" in {
    val bob     = DomainPolicy.accounts.find(_.name == "bob").get
    val bobUuid = bob.id.toString
    val clock   = new AtomicReference(start)
    val rate    = new DomainPolicy.RateLimit(() => clock.get())

    // Second 0: Alice opens browserA's window, one second before Bob's subject window opens.
    rate.admit(browserA, "alice") shouldBe true

    // Second 1: four Bob attempts alternate his username and UUID and fill browserA's window.
    clock.set(start.plusSeconds(1))
    Seq("bob", bobUuid, "bob", bobUuid).foreach(identifier => rate.admit(browserA, identifier) shouldBe true)
    rate.admit(browserA, "alice") shouldBe false

    // Second 60: browserA's window from second 0 has ended, but Bob's from second 1 has one attempt left.
    clock.set(start.plusSeconds(60))
    rate.admit(browserA, "bob") shouldBe true
    rate.admit(browserA, bobUuid) shouldBe false
    // Only Bob's subject limit denies him: the same browser still admits Alice.
    rate.admit(browserA, "alice") shouldBe true
  }
}
