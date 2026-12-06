package spoonbill.core.auth

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class BrowserPolicyValidationSpec extends AnyFlatSpec with Matchers {
  private val valid = "A" * 21 + "_-" + "z9" * 10

  "The token syntax" should "accept exactly 43 characters of URL-safe Base64" in {
    valid.length shouldBe 43
    BrowserPolicyValidation.token(valid) shouldBe true
    for (value <- Vector(valid.drop(1), valid + "A", valid.updated(0, '+'), valid.updated(0, '/'), valid.updated(42, '='), "", null))
      BrowserPolicyValidation.token(value) shouldBe false
  }

  private def errors(
    binding: String = "spoonbill_binding",
    session: String = "spoonbill_session",
    origins: Set[String] = Set("https://app.example"),
    secure: Boolean = true,
    maxAge: Long = 3600,
    redirect: Option[String] = None
  ) = BrowserPolicyValidation.errors(binding, session, origins, secure, maxAge, redirect)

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
    errors(origins = null) shouldBe Vector("Browser authentication requires explicit origins")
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
}
