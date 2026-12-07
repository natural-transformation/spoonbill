package spoonbill.core.auth

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class BrowserConfigurationSpec extends AnyFlatSpec with Matchers {
  private val scope = BrowserProviderScope("application", "session-v4")
  private val https = Set("https://app.example")

  // `parse` with the parts of `scope`, and the other settings as named arguments.
  private object Configuration {
    def create(
      scope: BrowserProviderScope,
      allowedOrigins: Set[String],
      bindingCookieName: String = "spoonbill_binding",
      sessionCookieName: String = "spoonbill_session",
      secureCookies: Boolean = true,
      cookieMaxAgeSeconds: Long = 3600,
      maxPendingOperations: Int = 256,
      logoutRedirect: String = "/",
      capacityWarningPercent: Int = 80
    ): Either[Vector[BrowserConfigurationError], BrowserConfiguration] =
      BrowserConfiguration.parse(
        scope.realm,
        scope.cookieNamespace,
        allowedOrigins,
        bindingCookieName,
        sessionCookieName,
        secureCookies,
        cookieMaxAgeSeconds,
        maxPendingOperations,
        logoutRedirect,
        capacityWarningPercent
      )
  }

  private val policy = BrowserPolicy
    .parse("spoonbill_binding", "spoonbill_session", https, true, 3600, Some("/"))
    .fold(errors => throw new IllegalArgumentException(errors.map(_.message).mkString("; ")), identity)

  "Browser configuration" should "accept exact HTTPS and explicitly insecure loopback origins" in {
    Configuration.create(scope, https).isRight shouldBe true
    Configuration.create(scope, Set("http://localhost:8080"), secureCookies = false).isRight shouldBe true
    Configuration.create(scope, Set("http://127.0.0.1:8080"), secureCookies = false).isRight shouldBe true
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
      Configuration.create(scope, Set(origin)).isLeft shouldBe true
    }
    Configuration.create(scope, Set.empty).isLeft shouldBe true
    Configuration.create(scope, https, secureCookies = false).isLeft shouldBe true
    Configuration.create(scope, https, sessionCookieName = "spoonbill_binding").isLeft shouldBe true
    Configuration.create(scope, https, bindingCookieName = "deviceId").isLeft shouldBe true
    Configuration.create(scope, https, bindingCookieName = "bad;cookie").isLeft shouldBe true
    Configuration.create(scope, https, cookieMaxAgeSeconds = 0).isLeft shouldBe true
    Configuration.create(scope, https, maxPendingOperations = 0).isLeft shouldBe true
    Configuration.create(scope, https, capacityWarningPercent = 100).isLeft shouldBe true
    BrowserConfiguration.parse("bad scope", "session", https).isLeft shouldBe true
  }

  it should "allow only origin-relative logout destinations" in {
    Seq("https://other.example", "//other.example", "/\\other.example", "/line\r\nheader", "relative").foreach { path =>
      Configuration.create(scope, https, logoutRedirect = path).isLeft shouldBe true
    }
    Configuration.create(scope, https, logoutRedirect = "/signed-out?source=account").isRight shouldBe true
    Configuration.create(scope, https).map(_.policy.logoutRedirect) shouldBe Right(Some(OriginRelativePath.Root))
  }

  it should "report every broken rule, and build no configuration that skipped them" in {
    val refused = BrowserConfiguration.parse(
      "",
      "session",
      Set("http://app.example"),
      sessionCookieName = "spoonbill_binding",
      maxPendingOperations = 0
    )
    refused shouldBe Left(
      Vector(
        BrowserConfigurationError.InvalidScope,
        BrowserConfigurationError.NonPositivePendingOperations,
        BrowserConfigurationError.Policy(BrowserPolicyError.DuplicateCookieNames),
        BrowserConfigurationError.Policy(BrowserPolicyError.InvalidOrigin)
      )
    )
    // Scala code cannot call apply or copy; the paths that stay public on the JVM
    // check the same rules (next case). Each refused snippet has a control that
    // differs only in the private member.
    import scala.compiletime.testing.typeChecks
    typeChecks("""BrowserConfiguration(BrowserProviderScope("a", "b"), null, 0, 0)""") shouldBe false
    typeChecks("""BrowserConfiguration.create(BrowserProviderScope("a", "b"), null, 0, 0)""") shouldBe true
    typeChecks("""BrowserConfiguration.create(scope, policy).map(_.copy(maxPendingOperations = 0))""") shouldBe false
    typeChecks("""BrowserConfiguration.create(scope, policy).map(_.maxPendingOperations)""") shouldBe true
  }

  it should "check the same rules when built by the mirror or the JVM constructor" in {
    val valid = BrowserConfiguration.create(scope, policy).fold(errors => fail(errors.mkString("; ")), identity)
    // The case-class mirror's fromProduct is public, even to Scala code.
    BrowserConfiguration.fromProduct(valid) shouldBe valid
    an[IllegalArgumentException] should be thrownBy BrowserConfiguration.fromProduct(
      (scope, policy, 256, 0)
    )
    // Scala's private constructor is public in bytecode, so Java code can call it.
    val constructor = classOf[BrowserConfiguration].getDeclaredConstructors.head
    constructor.setAccessible(true)
    constructor.newInstance(valid.productIterator.map(_.asInstanceOf[AnyRef]).toSeq*) shouldBe valid
    val refused = intercept[java.lang.reflect.InvocationTargetException](
      constructor.newInstance(scope, null, Int.box(0), Int.box(0))
    )
    refused.getCause shouldBe an[IllegalArgumentException]
  }

  it should "report a missing origin set as one error and keep collecting the others" in {
    val refused = Configuration.create(scope, null, maxPendingOperations = 0)
    refused shouldBe Left(
      Vector(
        BrowserConfigurationError.NonPositivePendingOperations,
        BrowserConfigurationError.Policy(BrowserPolicyError.MissingOrigins)
      )
    )
    refused.left.map(_.map(_.message)) shouldBe Left(
      Vector("Pending operation capacity must be positive", "Browser authentication requires explicit origins")
    )
  }

  "create" should "take a scope and a policy, and ask only that both are present and the policy has a redirect" in {
    BrowserConfiguration.create(scope, policy).map(_.policy) shouldBe Right(policy)
    BrowserConfiguration.create(null, policy) shouldBe Left(Vector(BrowserConfigurationError.InvalidScope))
    BrowserConfiguration.create(scope, null) shouldBe Left(Vector(BrowserConfigurationError.MissingPolicy))
    val noRedirect = BrowserPolicy
      .parse("spoonbill_binding", "spoonbill_session", https, true, 3600, None)
      .fold(errors => fail(errors.mkString("; ")), identity)
    BrowserConfiguration.create(scope, noRedirect) shouldBe
      Left(Vector(BrowserConfigurationError.MissingLogoutRedirect))
    BrowserConfiguration.create(null, null, 0, 100) shouldBe Left(
      Vector(
        BrowserConfigurationError.InvalidScope,
        BrowserConfigurationError.NonPositivePendingOperations,
        BrowserConfigurationError.InvalidCapacityWarningPercent,
        BrowserConfigurationError.MissingPolicy
      )
    )
  }

  "A provider scope" should "hold two parts of 1 to 96 characters of [A-Za-z0-9_.-], and refuse others when built" in {
    BrowserProviderScope.parse("a.b-c_D9", "x" * 96) shouldBe Right(BrowserProviderScope("a.b-c_D9", "x" * 96))
    for ((realm, namespace) <- Vector(("", "b"), ("a", "x" * 97), ("bad scope", "b"), (null, "b"), ("a", null))) {
      withClue(s"$realm/$namespace") {
        BrowserProviderScope.parse(realm, namespace) shouldBe Left(BrowserConfigurationError.InvalidScope)
        an[IllegalArgumentException] should be thrownBy BrowserProviderScope(realm, namespace)
      }
    }
    an[IllegalArgumentException] should be thrownBy scope.copy(realm = "bad scope")
  }

  "Each rule of a configuration" should "keep its message, and give a rule of the policy the policy's" in {
    Vector(
      BrowserConfigurationError.InvalidScope                  -> "Invalid browser provider scope",
      BrowserConfigurationError.NonPositivePendingOperations  -> "Pending operation capacity must be positive",
      BrowserConfigurationError.InvalidCapacityWarningPercent -> "Capacity warning percentage must be between 1 and 99",
      BrowserConfigurationError.MissingPolicy                 -> "Missing browser policy",
      BrowserConfigurationError.MissingLogoutRedirect         -> "Browser authentication requires a logout redirect"
    ).foreach((error, message) => withClue(error)(error.message shouldBe message))
    BrowserPolicyError.values.foreach { error =>
      withClue(error)(BrowserConfigurationError.Policy(error).message shouldBe error.message)
    }
  }
}
