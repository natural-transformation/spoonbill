package spoonbill.core.auth

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class OriginRelativePathSpec extends AnyFlatSpec with Matchers {
  private def accepted(text: String): Boolean = OriginRelativePath.parse(text).isRight

  "An origin-relative path" should "accept a path, a query and a fragment as RFC 3986 writes them" in {
    Vector(
      "/",
      "/home",
      "/a/b?x=1#f",
      "/signed-out?source=account",
      "/a//b",
      "/a?b?c",
      "/~a",
      "/a!$&'()*+,;=:@",
      "/caf%C3%A9",
      "/a?x=%5B1%5D",
      "/%41%6a",
      "/#",
      "/?"
    ).foreach(text => withClue(String.valueOf(text))(accepted(text) shouldBe true))
  }

  it should "refuse a text that leaves the origin, or holds a character that the rule does not allow" in {
    Vector(
      null,
      "",
      "home",
      "https://x.example/y",
      "//evil.example",
      "///evil.example",
      "/\\evil",
      "/a b",
      "/a\tb",
      "/a\u007f",
      "/a?x=\u0085",
      "/a?x= ",
      // Accepted by java.net.URI before 14.0, refused now: write them escaped.
      "/café",
      "/a?x=[1]",
      "/a#x=[1]",
      "/a[b]",
      "/a#b#c",
      "/%zz",
      "/%41 b",
      "/%41é",
      "/%4",
      "/%",
      "/a{b}",
      "/a|b",
      "/a^b",
      "/a`b",
      "/a\"b",
      "/a<b>"
    ).foreach(text => withClue(String.valueOf(text))(accepted(text) shouldBe false))
    OriginRelativePath.parse("relative") shouldBe Left(BrowserPolicyError.InvalidLogoutRedirect)
  }

  it should "hold its text, compare by it, and refuse other texts in its constructor" in {
    OriginRelativePath.parse("/home").map(_.value) shouldBe Right("/home")
    OriginRelativePath.parse("/home") shouldBe OriginRelativePath.parse("/home")
    OriginRelativePath.parse("/home").map(_.hashCode) shouldBe Right("/home".hashCode)
    OriginRelativePath.parse("/home") should not be OriginRelativePath.parse("/home/")
    OriginRelativePath.parse("/home").map(_.toString) shouldBe Right("/home")
    OriginRelativePath.Root.value shouldBe "/"
    OriginRelativePath.Root.equals("/") shouldBe false
    // Scala's private constructor is public in bytecode, so Java code can call it.
    val constructor = classOf[OriginRelativePath].getDeclaredConstructor(classOf[String])
    constructor.setAccessible(true)
    constructor.newInstance("/a").asInstanceOf[OriginRelativePath].value shouldBe "/a"
    for (text <- Vector("//a", "/café", null))
      intercept[java.lang.reflect.InvocationTargetException](constructor.newInstance(text)).getCause shouldBe
        an[IllegalArgumentException]
  }

  "A cookie name" should "hold 1 to 80 characters of [A-Za-z0-9_-]" in {
    Vector("a", "A-z_9", "__Host-binding", "a" * 80).foreach { text =>
      withClue(text)(CookieName.parse(text).isRight shouldBe true)
    }
    Vector(null, "", "a" * 81, "a b", "a;b", "a=b", "a,b", "a.b", "é").foreach { text =>
      withClue(String.valueOf(text))(CookieName.parse(text) shouldBe Left(BrowserPolicyError.InvalidCookieName))
    }
  }

  it should "hold its text, compare by it, and refuse other texts in its constructor" in {
    CookieName.parse("bind").map(_.value) shouldBe Right("bind")
    CookieName.parse("bind") shouldBe CookieName.parse("bind")
    CookieName.parse("bind").map(_.hashCode) shouldBe Right("bind".hashCode)
    CookieName.parse("bind") should not be CookieName.parse("Bind")
    CookieName.parse("bind").map(_.toString) shouldBe Right("bind")
    CookieName.parse("bind").map(_.equals("bind")) shouldBe Right(false)
    val constructor = classOf[CookieName].getDeclaredConstructor(classOf[String])
    constructor.setAccessible(true)
    constructor.newInstance("bind").asInstanceOf[CookieName].value shouldBe "bind"
    for (text <- Vector("a;b", "", null))
      intercept[java.lang.reflect.InvocationTargetException](constructor.newInstance(text)).getCause shouldBe
        an[IllegalArgumentException]
  }
}
