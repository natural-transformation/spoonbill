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
}
