package spoonbill.core.auth

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class BrowserPolicySpec extends AnyFlatSpec with Matchers {
  private val valid = "A" * 21 + "_-" + "z9" * 10

  "The token syntax" should "accept exactly 43 characters of URL-safe Base64" in {
    valid.length shouldBe 43
    BrowserPolicy.validToken(valid) shouldBe true
    for (value <- Vector(valid.drop(1), valid + "A", valid.updated(0, '+'), valid.updated(0, '/'), valid.updated(42, '='), "", null))
      BrowserPolicy.validToken(value) shouldBe false
  }

  private def errors(
    binding: String = "spoonbill_binding",
    session: String = "spoonbill_session",
    origins: Set[String] = Set("https://app.example"),
    secure: Boolean = true,
    maxAge: Long = 3600,
    redirect: Option[String] = None
  ): Vector[BrowserPolicyError] =
    BrowserPolicy.parse(binding, session, origins, secure, maxAge, redirect).left.getOrElse(Vector.empty)

  "The cookie and origin rules" should "accept a valid policy, with or without a logout redirect" in {
    errors() shouldBe empty
    errors(redirect = Some("/signed-out")) shouldBe empty
    errors(origins = Set("http://[::1]:8080"), secure = false) shouldBe empty
  }

  it should "give one message for each broken rule" in {
    errors(binding = "bad;cookie") should have size 1
    errors(session = "spoonbill_binding") should have size 1
    errors(binding = "deviceId") should have size 1
    errors(binding = "__Host-binding", secure = false, origins = Set("http://localhost")) should have size 1
    errors(maxAge = 31536001L) should have size 1
    errors(origins = Set.empty) should have size 1
    errors(origins = Set("http://app.example"), secure = false) should have size 1
    errors(redirect = Some("//other.example")) should have size 1
    errors(binding = "deviceId", maxAge = 0, redirect = Some("relative")) should have size 3
  }

  it should "treat a missing name, origin set or redirect as invalid, never as absent" in {
    errors(binding = null) should have size 1
    errors(redirect = Some(null)) should have size 1
    // A JVM caller can pass null for the option itself; only None means "no redirect".
    errors(redirect = null) should have size 1
    errors(origins = null) shouldBe Vector(BrowserPolicyError.MissingOrigins)
  }

  it should "allow an origin only as a browser writes it" in {
    def allowed(origin: String, secure: Boolean = true) = errors(origins = Set(origin), secure = secure).isEmpty
    Vector(
      "https://app.example",
      "https://app.example:8443",
      "https://xn--bcher-kva.example",
      "https://a-b.example",
      "https://127.0.0.1",
      "https://[2001:db8::1]",
      // A last label that starts with a digit and is no number: a browser sends it as written.
      "https://host.3com"
    ).foreach(origin => withClue(origin)(allowed(origin) shouldBe true))
    Vector("http://localhost:3000", "http://[::1]:8080", "http://127.0.0.1", "https://localhost")
      .foreach(origin => withClue(origin)(allowed(origin, secure = false) shouldBe true))
    // A browser writes none of these: no empty, padded or default port, no capital, no last full
    // stop, no IPv4 address in another form, no IPv6 address that is not in its shortest form.
    Vector(
      "https://app.example:",
      "https://app.example:0443",
      "https://app.example:443",
      "https://APP.EXAMPLE",
      "https://app.example.",
      "https://app.example.0x10",
      "https://app.0x",
      "https://1.2.3.0x4",
      "https://0127.0.0.1",
      "https://2130706433",
      "https://127.1",
      "https://[0:0:0:0:0:0:0:1]",
      "https://[::01]",
      "https://[2001:DB8::1]",
      "https://[::ffff:1.2.3.4]",
      "https://[fe80::1%25eth0]",
      "https://my_app.example",
      "https://-app.example",
      "https://" + ("a" * 64) + ".example"
    ).foreach(origin => withClue(origin)(allowed(origin) shouldBe false))
    Vector("http://localhost:", "http://localhost:80", "http://app.example")
      .foreach(origin => withClue(origin)(allowed(origin, secure = false) shouldBe false))
  }

  it should "report the rules in their order, and compare the two names as texts" in {
    errors(binding = "deviceId", maxAge = 0, redirect = Some("relative")) shouldBe
      Vector(
        BrowserPolicyError.ReservedDeviceCookieName,
        BrowserPolicyError.InvalidCookieLifetime,
        BrowserPolicyError.InvalidLogoutRedirect
      )
    // Two equal texts that are no cookie names break both rules; two different ones only the first.
    errors(binding = "a b", session = "a b") shouldBe
      Vector(BrowserPolicyError.InvalidCookieName, BrowserPolicyError.DuplicateCookieNames)
    errors(binding = "a b", session = "c d") shouldBe Vector(BrowserPolicyError.InvalidCookieName)
    errors(binding = null, session = null) shouldBe
      Vector(BrowserPolicyError.InvalidCookieName, BrowserPolicyError.DuplicateCookieNames)
    BrowserPolicyError.InvalidLogoutRedirect.message shouldBe "Logout redirect must be an origin-relative path"
  }

  it should "give each rule the message that 13.x reported for it" in {
    BrowserPolicyError.values.map(error => error -> error.message).toMap shouldBe Map(
      BrowserPolicyError.InvalidCookieName        -> "Invalid cookie name",
      BrowserPolicyError.DuplicateCookieNames     -> "The binding and session cookies must have distinct names",
      BrowserPolicyError.ReservedDeviceCookieName -> "A browser cookie must not reuse the device cookie",
      BrowserPolicyError.HostPrefixRequiresSecure -> "__Host- cookies require Secure",
      BrowserPolicyError.InvalidCookieLifetime    -> "Invalid cookie lifetime",
      BrowserPolicyError.MissingOrigins           -> "Browser authentication requires explicit origins",
      BrowserPolicyError.InvalidOrigin ->
        "Origins must be exact HTTPS origins, written as a browser sends them; insecure mode is loopback only",
      BrowserPolicyError.InvalidLogoutRedirect -> "Logout redirect must be an origin-relative path"
    )
  }

  it should "hold what it parsed" in {
    val policy = BrowserPolicy
      .parse("bind", "sess", Set("https://app.example", "https://app.example:8443"), true, 60, Some("/home"))
      .fold(errors => fail(errors.mkString("; ")), identity)
    policy.bindingCookieName.value shouldBe "bind"
    policy.sessionCookieName.value shouldBe "sess"
    policy.allowedOrigins.map(_.value) shouldBe Set("https://app.example", "https://app.example:8443")
    policy.secureCookies shouldBe true
    policy.cookieMaxAgeSeconds shouldBe 60L
    policy.logoutRedirect.map(_.value) shouldBe Some("/home")
    BrowserPolicy.parse("bind", "sess", Set("https://app.example"), true, 60, None).map(_.logoutRedirect) shouldBe
      Right(None)
  }

  "An Origin header" should "be allowed only as one of the origins, exactly as written" in {
    val policy = BrowserPolicy
      .parse("bind", "sess", Set("https://app.example"), true, 60, None)
      .fold(errors => fail(errors.mkString("; ")), identity)
    policy.allowsOrigin("https://app.example") shouldBe true
    for (header <- Vector("https://app.example:443", "https://APP.example", "https://other.example", "", null))
      withClue(String.valueOf(header))(policy.allowsOrigin(header) shouldBe false)
  }

  "create" should "check the same rules on parsed values, and refuse a missing one as invalid" in {
    def name(text: String)  = CookieName.parse(text).fold(error => fail(error.toString), identity)
    def origin(text: String) = BrowserOrigin.parse(text).fold(error => fail(error.toString), identity)
    val (binding, session) = (name("bind"), name("sess"))
    val https              = Set(origin("https://app.example"))
    val root               = Some(OriginRelativePath.Root)
    BrowserPolicy.create(binding, session, https, true, 60, root).map(_.bindingCookieName) shouldBe Right(binding)
    BrowserPolicy.create(binding, session, https, true, 60, None).map(_.logoutRedirect) shouldBe Right(None)
    def refused(policy: Either[Vector[BrowserPolicyError], BrowserPolicy]) = policy.left.getOrElse(Vector.empty)
    refused(BrowserPolicy.create(null, session, https, true, 60, root)) shouldBe
      Vector(BrowserPolicyError.InvalidCookieName)
    refused(BrowserPolicy.create(binding, binding, https, true, 60, root)) shouldBe
      Vector(BrowserPolicyError.DuplicateCookieNames)
    refused(BrowserPolicy.create(name("deviceId"), session, https, true, 60, root)) shouldBe
      Vector(BrowserPolicyError.ReservedDeviceCookieName)
    refused(BrowserPolicy.create(name("__Host-b"), session, Set(origin("http://localhost")), false, 60, root)) shouldBe
      Vector(BrowserPolicyError.HostPrefixRequiresSecure)
    refused(BrowserPolicy.create(binding, session, https, true, 31536001L, root)) shouldBe
      Vector(BrowserPolicyError.InvalidCookieLifetime)
    refused(BrowserPolicy.create(binding, session, null, true, 60, root)) shouldBe
      Vector(BrowserPolicyError.MissingOrigins)
    refused(BrowserPolicy.create(binding, session, Set(origin("https://app.example"), null), true, 60, root)) shouldBe
      Vector(BrowserPolicyError.InvalidOrigin)
    refused(BrowserPolicy.create(binding, session, https, false, 60, root)) shouldBe
      Vector(BrowserPolicyError.InvalidOrigin)
    refused(BrowserPolicy.create(binding, session, https, true, 60, null)) shouldBe
      Vector(BrowserPolicyError.InvalidLogoutRedirect)
    refused(BrowserPolicy.create(binding, session, https, true, 60, Some(null))) shouldBe
      Vector(BrowserPolicyError.InvalidLogoutRedirect)
  }

  "The constructor" should "check the same rules when built by the mirror or the JVM constructor" in {
    val valid = BrowserPolicy
      .parse("bind", "sess", Set("https://app.example"), true, 60, Some("/"))
      .fold(errors => fail(errors.mkString("; ")), identity)
    // The case-class mirror's fromProduct is public, even to Scala code.
    BrowserPolicy.fromProduct(valid) shouldBe valid
    an[IllegalArgumentException] should be thrownBy BrowserPolicy.fromProduct(
      (valid.bindingCookieName, valid.bindingCookieName, valid.allowedOrigins, true, 60L, valid.logoutRedirect)
    )
    // Scala's private constructor is public in bytecode, so Java code can call it.
    val constructor = classOf[BrowserPolicy].getDeclaredConstructors.head
    constructor.setAccessible(true)
    constructor.newInstance(valid.productIterator.map(_.asInstanceOf[AnyRef]).toSeq*) shouldBe valid
    val refused = intercept[java.lang.reflect.InvocationTargetException](
      constructor.newInstance(valid.bindingCookieName, valid.sessionCookieName, valid.allowedOrigins, false, 60L, None)
    )
    refused.getCause shouldBe an[IllegalArgumentException]
    import scala.compiletime.testing.typeChecks
    typeChecks("""BrowserPolicy(null, null, Set.empty, false, 0L, None)""") shouldBe false
    typeChecks("""BrowserPolicy.create(null, null, Set.empty, false, 0L, None)""") shouldBe true
  }
}
