package spoonbill.core.security

import java.lang.reflect.InvocationTargetException
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.compiletime.testing.typeChecks

class ViewKeySpec extends AnyFlatSpec with Matchers {
  private val punctuation = "._~-"
  private val alphabet    = ('a' to 'z') ++ ('A' to 'Z') ++ ('0' to '9') ++ punctuation
  // Characters a cookie, a URL path or a file name would read differently.
  private val outside = Seq(" ", ",", ":", ";", "/", "\\", "%", "+", "=", "\"", "'", "ü", "\u0000", "\r", "\n")

  private def device(value: String)  = DeviceId.fromString(value).get
  private def session(value: String) = SessionId.fromString(value).get

  "DeviceId" should "accept 1 to 128 ASCII letters, digits and ._~-" in {
    Seq("a", "Z", "0", ".", "..", "~", "aB_09-.~", "x" * 128, alphabet.take(128).mkString).foreach { value =>
      DeviceId.fromString(value).map(_.value) shouldBe Some(value)
    }
  }

  it should "refuse a missing, empty or longer value and any other character" in {
    Seq(null, "", "x" * 129).foreach(value => DeviceId.fromString(value) shouldBe None)
    outside.foreach(character => DeviceId.fromString(s"a${character}b") shouldBe None)
  }

  "SessionId" should "accept 1 to 60 ASCII letters, digits and ._~-" in {
    Seq("a", "...", ".a", "a.", "~", "e83efb64-cb57-4185-8e55-1fa86d80c7de", "x" * 60).foreach { value =>
      SessionId.fromString(value).map(_.value) shouldBe Some(value)
    }
  }

  it should "refuse the directory names . and .., a missing, empty or longer value and any other character" in {
    Seq(".", "..", null, "", "x" * 61).foreach(value => SessionId.fromString(value) shouldBe None)
    outside.foreach(character => SessionId.fromString(s"a${character}b") shouldBe None)
  }

  it should "keep the id types apart from each other and from strings" in {
    typeChecks("""val id: DeviceId = SessionId.fromString("a").get""") shouldBe false
    typeChecks("""val id: SessionId = DeviceId.fromString("a").get""") shouldBe false
    typeChecks("""val id: DeviceId = "a"""") shouldBe false
    typeChecks("""val key: ViewKey = "1,ab"""") shouldBe false
    typeChecks("""val id: DeviceId = DeviceId.fromString("a").get""") shouldBe true
  }

  "ViewKey" should "be the device id's length, a comma, the device id and the session id" in {
    ViewKey(device("device"), session("session")).value shouldBe "6,devicesession"
    ViewKey(device("x" * 128), session("y" * 60)).value shouldBe "128," + "x" * 128 + "y" * 60
  }

  it should "give different keys to pairs that join to the same text" in {
    val pairs = Seq("a-b" -> "c", "a" -> "b-c", "a-" -> "b-c", "ab" -> "-c", "a.b" -> "c", "a" -> "b.c")
    val keys  = pairs.map((d, s) => ViewKey(device(d), session(s)).value)
    keys.distinct.size shouldBe pairs.size
  }

  it should "refuse ids that break their rules at its JVM entry" in {
    // The id types erase to String, so Java code reaches the factory with any strings.
    val factory = Class.forName("spoonbill.core.security.ViewKey$package$ViewKey$")
    val module  = factory.getField("MODULE$").get(null)
    val build   = factory.getMethod("apply", classOf[String], classOf[String])
    build.invoke(module, "a", "null") shouldBe "1,anull"
    val invalid: Seq[(String, String)] =
      Seq(("a", null), (null, "b"), ("", "b"), ("a", ""), ("a", "."), ("a", ".."), ("x" * 129, "b"), ("a", "x" * 61),
        ("a,b", "c"), ("a", "b:c"))
    invalid.foreach { (device, session) =>
      intercept[InvocationTargetException](build.invoke(module, device, session)).getCause shouldBe
        an[IllegalArgumentException]
    }
  }

  it should "be at most 192 characters, the width of the stored view id columns" in {
    ViewKey.MaxLength shouldBe 192
    ViewKey(device("x" * DeviceId.MaxLength), session("y" * SessionId.MaxLength)).value.length shouldBe 192
  }

  it should "hold only the length's digits, one comma and id characters" in {
    val samples = Seq("a" -> "...", "." -> ".a", ".." -> "a.", "x" * 128 -> "y" * 60, "~" -> "-", "A.B" -> "c~d")
    samples.map((d, s) => ViewKey(device(d), session(s)).value).foreach { key =>
      key.count(_ == ',') shouldBe 1
      key.head.isDigit shouldBe true
      key.forall(c => alphabet.contains(c) || c == ',') shouldBe true
    }
  }
}
