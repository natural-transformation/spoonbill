package spoonbill.core.auth

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class BrowserConfigurationSpec extends AnyFlatSpec with Matchers {
  private val scope = BrowserProviderScope("application", "session-v4")
  private val https = Set("https://app.example")

  "Browser configuration" should "accept exact HTTPS and explicitly insecure loopback origins" in {
    BrowserConfiguration.create(scope, https).isRight shouldBe true
    BrowserConfiguration.create(scope, Set("http://localhost:8080"), secureCookies = false).isRight shouldBe true
    BrowserConfiguration.create(scope, Set("http://127.0.0.1:8080"), secureCookies = false).isRight shouldBe true
  }

  it should "reject remote insecure origins, URI decorations, and ambiguous cookies" in {
    Seq(
      "https://app.example/",
      "https://user@app.example",
      "https://app.example?q=1",
      "https://app.example#fragment",
      "http://app.example",
      "https://app.example:0",
      "null"
    ).foreach { origin =>
      BrowserConfiguration.create(scope, Set(origin)).isLeft shouldBe true
    }
    BrowserConfiguration.create(scope, Set.empty).isLeft shouldBe true
    BrowserConfiguration.create(scope, https, secureCookies = false).isLeft shouldBe true
    BrowserConfiguration.create(scope, https, sessionCookieName = "spoonbill_binding").isLeft shouldBe true
    BrowserConfiguration.create(scope, https, bindingCookieName = "deviceId").isLeft shouldBe true
    BrowserConfiguration.create(scope, https, bindingCookieName = "bad;cookie").isLeft shouldBe true
    BrowserConfiguration.create(scope, https, cookieMaxAgeSeconds = 0).isLeft shouldBe true
    BrowserConfiguration.create(scope, https, maxPendingOperations = 0).isLeft shouldBe true
    BrowserConfiguration.create(scope, https, capacityWarningPercent = 100).isLeft shouldBe true
    BrowserConfiguration.create(BrowserProviderScope("bad scope", "session"), https).isLeft shouldBe true
  }

  it should "allow only origin-relative logout destinations" in {
    Seq("https://other.example", "//other.example", "/\\other.example", "/line\r\nheader", "relative").foreach { path =>
      BrowserConfiguration.create(scope, https, logoutRedirect = path).isLeft shouldBe true
    }
    BrowserConfiguration.create(scope, https, logoutRedirect = "/signed-out?source=account").isRight shouldBe true
    BrowserConfiguration.create(scope, https).map(_.logoutRedirect) shouldBe Right("/")
  }

  it should "report every broken rule, and build no configuration that skipped them" in {
    val refused = BrowserConfiguration.create(
      BrowserProviderScope("", "session"),
      Set("http://app.example"),
      sessionCookieName = "spoonbill_binding",
      maxPendingOperations = 0
    )
    refused.left.map(_.size) shouldBe Left(4)
    // The constructor, apply and copy are private: create is the only way to a value.
    // Each refused snippet has a control that differs only in the private member.
    import scala.compiletime.testing.typeChecks
    typeChecks("""BrowserConfiguration(BrowserProviderScope("a", "b"), Set.empty, "x", "x", false, 0L, 0, "", 0)""") shouldBe
      false
    typeChecks(
      """BrowserConfiguration.create(BrowserProviderScope("a", "b"), Set.empty, "x", "x", false, 0L, 0, "", 0)"""
    ) shouldBe true
    typeChecks("""BrowserConfiguration.create(scope, https).map(_.copy(maxPendingOperations = 0))""") shouldBe false
    typeChecks("""BrowserConfiguration.create(scope, https).map(_.maxPendingOperations)""") shouldBe true
  }
}
