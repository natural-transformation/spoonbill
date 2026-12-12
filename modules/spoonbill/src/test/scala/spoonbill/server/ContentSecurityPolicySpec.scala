package spoonbill.server

import java.lang.reflect.InvocationTargetException
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

final class ContentSecurityPolicySpec extends AnyFlatSpec with Matchers {
  "ScriptNonce" should "supply a fresh Base64 value and a quoted policy source, and hide both in logs" in {
    val nonces = List.fill(32)(ScriptNonce.random())
    nonces.map(_.value).distinct.size shouldBe nonces.size
    nonces.foreach { nonce =>
      nonce.value should fullyMatch regex "[A-Za-z0-9+/]{24}"
      nonce.source shouldBe s"'nonce-${nonce.value}'"
      nonce.toString should not include nonce.value
    }
  }

  it should "check the entire value at the JVM constructor" in {
    val constructor = classOf[ScriptNonce].getDeclaredConstructor(classOf[String])
    constructor.setAccessible(true)
    val valid = "Aa09+/" * 4
    constructor.newInstance(valid).value shouldBe valid
    val prefix = valid.take(23)
    val invalid = Seq(null, prefix, valid + "a", valid + "\n", prefix + "=", prefix + "-", prefix + "_", prefix + "é")
    for (text <- invalid) {
      val error = intercept[InvocationTargetException](constructor.newInstance(text))
      error.getCause shouldBe a[IllegalArgumentException]
    }
  }

  "ContentSecurityPolicy" should "check both fields even at the JVM constructor" in {
    val constructor = classOf[ContentSecurityPolicy].getDeclaredConstructor(classOf[Option[?]], classOf[Option[?]])
    constructor.setAccessible(true)
    def refused(enforced: Option[String], reportOnly: Option[String]): Unit = {
      val error = intercept[InvocationTargetException](constructor.newInstance(enforced, reportOnly))
      error.getCause shouldBe a[IllegalArgumentException]
    }
    val valid = "default-src 'self'"
    constructor.newInstance(Some(valid), None).enforced shouldBe Some(valid)
    refused(None, None)
    refused(null, Some(valid))
    refused(Some(valid), null)
    for (text <- Seq(null, "", "   ", "a\tb", "a\nb", "a\r", "a\u0000", "a\u007f", "é")) {
      refused(Some(text), Some(valid))
      refused(Some(valid), Some(text))
      intercept[IllegalArgumentException](ContentSecurityPolicy.enforced(text))
      intercept[IllegalArgumentException](ContentSecurityPolicy.reportOnly(text))
      intercept[IllegalArgumentException](ContentSecurityPolicy.both(text, valid))
      intercept[IllegalArgumentException](ContentSecurityPolicy.both(valid, text))
    }
  }

  it should "preserve printable header values verbatim and log only the selected headers" in {
    val nonce    = ScriptNonce.random()
    val enforced = s"script-src 'NONCE-${nonce.value}'"
    val report   = s"report-uri /~reports?n=${nonce.value}"
    val both     = ContentSecurityPolicy.both(enforced, report)
    both.enforced shouldBe Some(enforced)
    both.reportOnly shouldBe Some(report)
    both.headers shouldBe Seq("Content-Security-Policy" -> enforced, "Content-Security-Policy-Report-Only" -> report)
    both.toString shouldBe "ContentSecurityPolicy(enforced, reportOnly)"
    ContentSecurityPolicy.enforced(enforced).toString shouldBe "ContentSecurityPolicy(enforced)"
    ContentSecurityPolicy.reportOnly(report).toString shouldBe "ContentSecurityPolicy(reportOnly)"
    ContentSecurityPolicy.enforced(" src-typo '~' ").enforced shouldBe Some(" src-typo '~' ")
  }
}
