package spoonbill.core.security

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.compiletime.testing.typeChecks

class CoreBoundarySpec extends AnyFlatSpec with Matchers {
  "The core compilation classpath" should "exclude the runtime, effects, transport and persistence modules" in {
    typeChecks("val runtime: spoonbill.effect.Effect[Option] = null") shouldBe false
    typeChecks("val runtime: spoonbill.server.BrowserSessionToken = null") shouldBe false
    typeChecks("val runtime: spoonbill.server.BrowserBindingSecret = null") shouldBe false
    typeChecks("val runtime: spoonbill.auth.BrowserCapabilityScope[String] = null") shouldBe false
    typeChecks("val runtime: spoonbill.sensitive.SensitivePayload = null") shouldBe false
    typeChecks("val runtime: spoonbill.security.jdbc.JdbcBrowserSessions = null") shouldBe false
    typeChecks("val runtime: org.apache.pekko.actor.ActorSystem = null") shouldBe false
  }

  it should "provide sensitive metadata without the plaintext runtime" in {
    typeChecks("val metadata: spoonbill.core.sensitive.SensitivePresentation = null") shouldBe true
    typeChecks("val error: spoonbill.core.sensitive.SensitiveError = spoonbill.core.sensitive.SensitiveError.Closed") shouldBe true
  }

  it should "keep its types in packages of its own, apart from the runtime packages" in {
    // These types used to share the runtime's package names. That split let
    // package-private members of one artifact be reached from another.
    typeChecks("val view: spoonbill.core.security.ViewOwnership = null") shouldBe true
    typeChecks("val record: spoonbill.core.auth.BrowserCeremonyRecord = null") shouldBe true
    typeChecks("val view: spoonbill.security.ViewOwnership = null") shouldBe false
    typeChecks("val record: spoonbill.auth.BrowserCeremonyRecord = null") shouldBe false
    typeChecks("val error: spoonbill.sensitive.SensitiveError = null") shouldBe false
  }
}
