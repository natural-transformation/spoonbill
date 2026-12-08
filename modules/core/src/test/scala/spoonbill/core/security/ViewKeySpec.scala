package spoonbill.core.security

import java.io.{ByteArrayInputStream, ByteArrayOutputStream, InvalidObjectException, ObjectInputStream, ObjectOutputStream}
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

  it should "refuse ids that break their rules at their JVM entry" in {
    // Scala's `private` does not reach the JVM: Java code can call the three constructors.
    val newDevice  = classOf[DeviceId].getDeclaredConstructor(classOf[String])
    val newSession = classOf[SessionId].getDeclaredConstructor(classOf[String])
    val newKey     = classOf[ViewKey].getDeclaredConstructor(classOf[DeviceId], classOf[SessionId])
    newKey.newInstance(newDevice.newInstance("a"), newSession.newInstance("null")).value shouldBe "1,anull"
    val refused: Seq[() => Any] =
      Seq(null, "", "x" * 129, "a,b", "b:c").map(text => () => newDevice.newInstance(text)) ++
        Seq(null, "", ".", "..", "x" * 61, "a,b", "b:c").map(text => () => newSession.newInstance(text)) ++
        Seq(() => newKey.newInstance(null, session("b")), () => newKey.newInstance(device("a"), null))
    refused.foreach { build =>
      intercept[InvocationTargetException](build()).getCause shouldBe an[IllegalArgumentException]
    }
  }

  it should "never take a text for an id or a key" in {
    // A cast fails at once: the ids and the key are classes, not opaque types over String.
    a[ClassCastException] should be thrownBy "a".asInstanceOf[DeviceId]
    a[ClassCastException] should be thrownBy "a".asInstanceOf[SessionId]
    a[ClassCastException] should be thrownBy "1,ab".asInstanceOf[ViewKey]
  }

  private def written(value: AnyRef): Array[Byte] = {
    val bytes = new ByteArrayOutputStream()
    val out   = new ObjectOutputStream(bytes)
    try out.writeObject(value)
    finally out.close()
    bytes.toByteArray
  }

  private def read(data: Array[Byte]): AnyRef = {
    val in = new ObjectInputStream(new ByteArrayInputStream(data))
    try in.readObject()
    finally in.close()
  }

  /** The stream with one text in it replaced by another of the same length. */
  private def replaced(data: Array[Byte], from: String, to: String): Array[Byte] = {
    val text = new String(data, "ISO-8859-1")
    // The text is in the stream exactly once.
    text.indexOf(from) should be >= 0
    text.indexOf(from) shouldBe text.lastIndexOf(from)
    text.replace(from, to).getBytes("ISO-8859-1")
  }

  "The ids and the key" should "survive Java serialization, as a state that holds them is written that way" in {
    Seq(device("zzqq"), session("zzqq"), ViewKey(device("zzqq"), session("ab"))).foreach { value =>
      read(written(value)) shouldBe value
    }
  }

  it should "refuse a stream whose text breaks the rule, since reading one back runs no constructor" in {
    Seq(device("zzqq"), session("zzqq"), ViewKey(device("zzqq"), session("ab"))).foreach { value =>
      an[InvalidObjectException] should be thrownBy read(replaced(written(value), "zzqq", "zz/q"))
    }
    // A key whose length runs past its text: no id is left for the session, so `parse` refuses the key.
    an[InvalidObjectException] should be thrownBy read(replaced(written(ViewKey(device("zzqq"), session("ab"))), "4,zz", "9,zz"))
    // A session id of allowed characters that is `..`: the dot rule holds when one is read back too.
    an[InvalidObjectException] should be thrownBy read(replaced(written(session("qz")), "qz", ".."))
  }

  it should "equal exactly a value of their own kind with the same text, and print the text" in {
    device("a") shouldBe device("a")
    device("a").hashCode shouldBe device("a").hashCode
    device("a") should not be device("b")
    session("a") shouldBe session("a")
    session("a").hashCode shouldBe session("a").hashCode
    ViewKey(device("a"), session("b")) shouldBe ViewKey(device("a"), session("b"))
    ViewKey(device("a"), session("b")).hashCode shouldBe ViewKey(device("a"), session("b")).hashCode
    ViewKey(device("a"), session("b")) should not be ViewKey(device("a"), session("c"))
    // Neither equals its own text, nor a value of another kind with the same text.
    (device("a"): Any) should not be "a"
    (device("a"): Any) should not be session("a")
    (ViewKey(device("a"), session("b")): Any) should not be "1,ab"
    Seq(device("a").toString, session("b").toString, ViewKey(device("a"), session("b")).toString) shouldBe
      Seq("a", "b", "1,ab")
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
