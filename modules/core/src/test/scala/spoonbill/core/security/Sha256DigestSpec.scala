package spoonbill.core.security

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class Sha256DigestSpec extends AnyFlatSpec with Matchers {
  private def accepted[E, A](result: Either[E, A]): A = result.fold(error => fail(error.toString), identity)

  "A SHA-256 digest" should "copy mutable input and output and keep diagnostics redacted" in {
    val bytes = Array.fill[Byte](32)(1)
    val value = accepted(Sha256Digest.fromBytes(bytes))
    bytes(0) = 9
    val copy = value.bytes
    copy(0) = 7
    value.bytes(0) shouldBe 1.toByte
    value.toString shouldBe "Sha256Digest(<redacted>)"
  }

  it should "refuse a missing text to hash" in {
    intercept[IllegalArgumentException](Sha256Digest.ofUtf8(null))
    Sha256Digest.ofUtf8("") shouldBe Sha256Digest.ofUtf8("")
  }

  it should "accept exactly 32 bytes" in {
    for (length <- Vector(0, 31, 33))
      Sha256Digest.fromBytes(new Array[Byte](length)) shouldBe Left(DigestError.InvalidLength)
    // A missing value, such as a NULL column, is refused like any other length.
    Sha256Digest.fromBytes(null) shouldBe Left(DigestError.InvalidLength)
    Sha256Digest.fromBytes(new Array[Byte](32)).isRight shouldBe true
  }

  it should "keep its length and its own bytes when JVM code calls the constructor" in {
    // Scala's private constructor is public in bytecode, so Java code can call it.
    val constructor = classOf[Sha256Digest].getDeclaredConstructor(classOf[Array[Byte]])
    constructor.setAccessible(true)
    for (input <- Vector(new Array[Byte](31), new Array[Byte](33), null)) {
      val refused = intercept[java.lang.reflect.InvocationTargetException](constructor.newInstance(input))
      refused.getCause shouldBe an[IllegalArgumentException]
    }
    val input  = Array.fill[Byte](32)(1)
    val digest = constructor.newInstance(input)
    val stored = Map(digest -> "stored")
    input(0) = 9
    digest shouldBe accepted(Sha256Digest.fromBytes(Array.fill[Byte](32)(1)))
    stored.get(accepted(Sha256Digest.fromBytes(Array.fill[Byte](32)(1)))) shouldBe Some("stored")
  }

  it should "compare by content, so it can key a map" in {
    val first = accepted(Sha256Digest.fromBytes(Array.fill[Byte](32)(1)))
    val same  = accepted(Sha256Digest.fromBytes(Array.fill[Byte](32)(1)))
    val other = accepted(Sha256Digest.fromBytes(Array.fill[Byte](31)(1) :+ 2.toByte))
    first shouldBe same
    first.hashCode shouldBe same.hashCode
    first should not be other
    Map(first -> "stored").get(same) shouldBe Some("stored")
  }

  it should "hash the UTF-8 bytes of a text" in {
    // The SHA-256 test vector for "abc" (FIPS 180-2, appendix B.1).
    val expected = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
    Sha256Digest.ofUtf8("abc").bytes.map(byte => f"${byte & 0xff}%02x").mkString shouldBe expected
    Sha256Digest.ofUtf8("é") shouldBe accepted(Sha256Digest.fromBytes(
      java.security.MessageDigest.getInstance("SHA-256").digest(Array(0xc3.toByte, 0xa9.toByte))
    ))
  }
}
