package spoonbill.server

import java.lang.reflect.InvocationTargetException
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import spoonbill.auth.{BrowserCapabilityScope, BrowserReplacementRequest, BrowserSecretAccess}
import spoonbill.core.security.Sha256Digest

/**
 * The browser binding and the session token: two bearer secrets with the same
 * text rule and different types.
 */
class BrowserSecretsSpec extends AnyFlatSpec with Matchers {
  private val bindingText = "b" * 43
  private val tokenText   = "t" * 43
  private def binding(text: String = bindingText) = BrowserBindingSecret.fromString(text).toOption.get
  private def token(text: String = tokenText)     = BrowserSessionToken.fromString(text).toOption.get

  // 32 random bytes in URL-safe Base64 without padding: exactly 43 characters.
  private val refused =
    Seq(null, "", "b" * 42, "b" * 44, "+" * 43, "/" * 43, "b" * 42 + "=", "!" * 43, " " * 43, "é" * 43)

  "The browser secrets" should "accept exactly the token texts, and reveal and digest the text" in {
    val texts = Seq(bindingText, "A-z_09" + "x" * 37)
    texts.foreach { text =>
      BrowserSecretAccess.reveal(binding(text)) shouldBe text
      binding(text).digest shouldBe Sha256Digest.ofUtf8(text)
      BrowserSecretAccess.reveal(token(text)) shouldBe text
      token(text).digest shouldBe Sha256Digest.ofUtf8(text)
    }
    refused.foreach { text =>
      withClue(String.valueOf(text)) {
        BrowserBindingSecret.fromString(text) shouldBe Left("Invalid browser binding encoding")
        BrowserSessionToken.fromString(text) shouldBe Left("Invalid browser credential encoding")
      }
    }
  }

  it should "refuse a text that is no token through the JVM constructor" in {
    // Scala's private constructor is public in bytecode, so it checks the text itself.
    Seq(classOf[BrowserBindingSecret], classOf[BrowserSessionToken]).foreach { kind =>
      val constructor = kind.getDeclaredConstructor(classOf[String])
      constructor.setAccessible(true)
      constructor.newInstance(bindingText) should not be null
      refused.foreach { text =>
        withClue(s"${kind.getSimpleName} ${String.valueOf(text)}") {
          val error = intercept[InvocationTargetException](constructor.newInstance(text))
          error.getCause shouldBe a[IllegalArgumentException]
        }
      }
    }
  }

  it should "be equal for separate parses of one text, in value and hash code" in {
    binding() shouldBe binding()
    binding().hashCode shouldBe binding().hashCode
    token() shouldBe token()
    token().hashCode shouldBe token().hashCode
    Set(binding(), binding()).size shouldBe 1
    binding() should not be binding("c" * 43)
    token() should not be token("c" * 43)
    // The same text as a binding and as a token: different secrets.
    (binding(tokenText): Any) should not be token(tokenText)
    (token(tokenText): Any) should not be binding(tokenText)
    binding().equals(null) shouldBe false
    token().equals(null) shouldBe false
    // A secret never equals its own text.
    (binding(): Any) should not be bindingText
    (token(): Any) should not be tokenText
  }

  it should "never print the text, and be neither a Product nor serializable" in {
    binding().toString shouldBe "BrowserBindingSecret([redacted])"
    token().toString shouldBe "BrowserSessionToken([redacted])"
    s"${binding()} ${token()}" should (not include bindingText and not include tokenText)
    Seq[Any](binding(), token()).foreach { secret =>
      secret.isInstanceOf[Product] shouldBe false
      secret.isInstanceOf[java.io.Serializable] shouldBe false
    }
  }

  it should "not stand in for each other, and offer no public constructor" in {
    import scala.compiletime.testing.typeChecks
    // typeChecks runs when this file compiles: after changing the types, clean
    // this module before trusting the result. Each refusal has a control.
    typeChecks("""val t = BrowserSessionToken.fromString("").toOption.get; val b: BrowserBindingSecret = t""") shouldBe
      false
    typeChecks("""val b = BrowserBindingSecret.fromString("").toOption.get; val t: BrowserSessionToken = b""") shouldBe
      false
    typeChecks("""val b = BrowserBindingSecret.fromString("").toOption.get; val c: BrowserBindingSecret = b""") shouldBe
      true
    typeChecks(
      """(p: spoonbill.auth.BrowserPersistence[Option, String], b: BrowserBindingSecret, t: BrowserSessionToken) =>
        p.capture(t, Some(b), false)"""
    ) shouldBe false
    typeChecks(
      """(p: spoonbill.auth.BrowserPersistence[Option, String], b: BrowserBindingSecret, t: BrowserSessionToken) =>
        p.capture(b, Some(t), false)"""
    ) shouldBe true
    typeChecks("""new BrowserBindingSecret("b" * 43)""") shouldBe false
    typeChecks("""new BrowserSessionToken("t" * 43)""") shouldBe false
    typeChecks("""BrowserBindingSecret.fromString("b" * 43)""") shouldBe true
  }

  it should "be present in every identity and replacement request" in {
    // Both constructors are public on the JVM, and the capability scope's
    // factory passes its arguments on, so each checks that its secrets exist.
    val scope = new BrowserCapabilityScope[String]
    scope.identity(binding(), Some(token()), 1L, None).generation shouldBe 1L
    intercept[IllegalArgumentException](scope.identity(null, None, 1L, None))
    intercept[IllegalArgumentException](scope.identity(binding(), null, 1L, None))
    intercept[IllegalArgumentException](scope.identity(binding(), Some(null), 1L, None))
    new BrowserReplacementRequest(binding(), Some(token()), None).ceremonyId shouldBe None
    intercept[IllegalArgumentException](new BrowserReplacementRequest(null, None, None))
    intercept[IllegalArgumentException](new BrowserReplacementRequest(binding(), null, None))
    intercept[IllegalArgumentException](new BrowserReplacementRequest(binding(), Some(null), None))
    intercept[IllegalArgumentException](new BrowserReplacementRequest(binding(), None, null))
  }
}
