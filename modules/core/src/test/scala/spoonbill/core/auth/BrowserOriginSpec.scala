package spoonbill.core.auth

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class BrowserOriginSpec extends AnyFlatSpec with Matchers {
  private def accepted(text: String): BrowserOrigin =
    BrowserOrigin.parse(text).fold(error => fail(s"$text: $error"), identity)

  "A browser origin" should "read its scheme, host and port" in {
    val plain = accepted("https://app.example")
    (plain.scheme, plain.host, plain.port) shouldBe ((OriginScheme.Https, "app.example", None))
    val local = accepted("http://localhost:3000")
    (local.scheme, local.host, local.port) shouldBe ((OriginScheme.Http, "localhost", Some(3000)))
    accepted("https://[2001:db8::1]:8443").host shouldBe "[2001:db8::1]"
    accepted("https://127.0.0.1").host shouldBe "127.0.0.1"
  }

  it should "say which part is not as a browser writes it" in {
    BrowserOrigin.parse(null) shouldBe Left(OriginError.Missing)
    Vector("HTTPS://app.example", "ftp://app.example", "app.example", "https:/app.example")
      .foreach(text => withClue(text)(BrowserOrigin.parse(text) shouldBe Left(OriginError.Scheme)))
    Vector(
      "https://", "https://APP.example", "https://app.example.", "https://a..b", "https://-a.example",
      "https://a-.example", "https://my_app.example", "https://app.example/", "https://user@app.example",
      "https://app%2eexample", "https://app.0x", "https://1.2.3.0x4", "https://256.1.1.1", "https://01.2.3.4",
      "https://1.2.3", "https://[::01]", "https://[0:0:0:0:0:0:0:1]", "https://[1::2::3]", "https://[]",
      "https://[::1", "https://[::1]x", "https://" + ("a" * 64) + ".example",
      "https://" + Vector.fill(4)("a" * 63).mkString(".")
    ).foreach(text => withClue(text)(BrowserOrigin.parse(text) shouldBe Left(OriginError.Host)))
    Vector(
      "https://app.example:", "https://app.example:0", "https://app.example:08443", "https://app.example:443",
      "http://app.example:80", "https://app.example:65536", "https://app.example:999999", "https://app.example:1:2",
      "https://[::1]:"
    ).foreach(text => withClue(text)(BrowserOrigin.parse(text) shouldBe Left(OriginError.Port)))
  }

  it should "accept the shortest form of an IPv6 address and the bounds of a domain" in {
    Vector(
      "https://[::]", "https://[::1]", "https://[1::]", "https://[1:0:0:2::3]", "https://[1::2:0:0:3]",
      "https://[1:2:3:4:5:6:7:8]", "https://[1:0:2:0:3:0:4:0]", "https://[ffff::]",
      "https://" + ("a" * 63) + ".example", "https://" + Vector.fill(3)("a" * 63).mkString(".") + "." + ("a" * 61),
      "https://0.0.0.0", "https://255.255.255.255", "http://80.example:8080"
    ).foreach(text => withClue(text)(accepted(text).value shouldBe text))
    // A run of one zero group is not shortened; of two runs, the first longest one is.
    BrowserOrigin.parse("https://[1:0:2:3:4:5:6:7]").map(_.host) shouldBe Right("[1:0:2:3:4:5:6:7]")
    BrowserOrigin.parse("https://[1::2:3:4:5:6:7]") shouldBe Left(OriginError.Host)
    BrowserOrigin.parse("https://[1:0:0:2::3]").isRight shouldBe true
    BrowserOrigin.parse("https://[1::2:0:0:3]").isRight shouldBe true
    BrowserOrigin.parse("https://[1:0:0:2:0:0:0:3]") shouldBe Left(OriginError.Host)
  }

  it should "allow HTTPS with secure cookies and a loopback host without them" in {
    accepted("https://app.example").allowedWith(secureCookies = true) shouldBe true
    accepted("http://localhost").allowedWith(secureCookies = true) shouldBe false
    Vector("http://localhost", "https://localhost:8443", "http://127.0.0.1:8080", "http://[::1]").foreach { text =>
      withClue(text)(accepted(text).allowedWith(secureCookies = false) shouldBe true)
    }
    Vector("https://app.example", "http://app.example", "http://127.0.0.2", "http://localhost.example")
      .foreach(text => withClue(text)(accepted(text).allowedWith(secureCookies = false) shouldBe false))
  }

  it should "compare by its text, print its text, and equal nothing else" in {
    val origin = accepted("https://app.example")
    origin shouldBe accepted("https://app.example")
    origin.hashCode shouldBe accepted("https://app.example").hashCode
    origin should not be accepted("https://app.example:8443")
    origin.toString shouldBe "https://app.example"
    origin.equals("https://app.example") shouldBe false
    origin.equals(null) shouldBe false
  }

  it should "refuse what parse refuses when JVM code calls the constructor" in {
    // Scala's private constructor is public in bytecode, so Java code can call it.
    val constructor = classOf[BrowserOrigin].getDeclaredConstructors.head
    constructor.setAccessible(true)
    def build(text: String) = constructor.newInstance(Array[AnyRef](text)*)
    build("https://app.example") shouldBe accepted("https://app.example")
    Vector[String](null, "https://app.example:443", "https://APP.example").foreach { text =>
      val refused = intercept[java.lang.reflect.InvocationTargetException](build(text))
      refused.getCause shouldBe an[IllegalArgumentException]
    }
  }
}
