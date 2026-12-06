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
      "null",
      // Not the form a browser sends: the default port, capitals, a last full stop, a long IPv6 form.
      "https://app.example:443",
      "https://APP.example",
      "https://app.example.",
      "https://[0:0:0:0:0:0:0:1]"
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
    // Scala code cannot call apply or copy; the paths that stay public on the JVM
    // check the same rules (next case). Each refused snippet has a control that
    // differs only in the private member.
    import scala.compiletime.testing.typeChecks
    typeChecks("""BrowserConfiguration(BrowserProviderScope("a", "b"), Set.empty, "x", "x", false, 0L, 0, "", 0)""") shouldBe
      false
    typeChecks(
      """BrowserConfiguration.create(BrowserProviderScope("a", "b"), Set.empty, "x", "x", false, 0L, 0, "", 0)"""
    ) shouldBe true
    typeChecks("""BrowserConfiguration.create(scope, https).map(_.copy(maxPendingOperations = 0))""") shouldBe false
    typeChecks("""BrowserConfiguration.create(scope, https).map(_.maxPendingOperations)""") shouldBe true
  }

  it should "check the same rules when built by the mirror or the JVM constructor" in {
    val valid = BrowserConfiguration.create(scope, https).fold(errors => fail(errors.mkString("; ")), identity)
    // The case-class mirror's fromProduct is public, even to Scala code.
    BrowserConfiguration.fromProduct(valid) shouldBe valid
    an[IllegalArgumentException] should be thrownBy BrowserConfiguration.fromProduct(
      (scope, https, "spoonbill_binding", "spoonbill_session", true, 3600L, 256, "/", 0)
    )
    // Scala's private constructor is public in bytecode, so Java code can call it.
    val constructor = classOf[BrowserConfiguration].getDeclaredConstructors.head
    constructor.setAccessible(true)
    constructor.newInstance(valid.productIterator.map(_.asInstanceOf[AnyRef]).toSeq*) shouldBe valid
    val refused = intercept[java.lang.reflect.InvocationTargetException](
      constructor.newInstance(scope, Set.empty[String], "x", "x", false, 0L, 0, "relative", 0)
    )
    refused.getCause shouldBe an[IllegalArgumentException]
  }

  it should "report a missing origin set as one error and keep collecting the others" in {
    val refused = BrowserConfiguration.create(scope, null, maxPendingOperations = 0)
    refused shouldBe Left(
      Vector("Pending operation capacity must be positive", "Browser authentication requires explicit origins")
    )
  }
}
