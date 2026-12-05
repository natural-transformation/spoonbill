package spoonbill.core.security

import java.nio.charset.StandardCharsets.UTF_8
import java.security.MessageDigest

enum DigestError {
  case InvalidLength
}

/**
 * A SHA-256 value: exactly 32 bytes. It may hash a secret, such as a browser
 * binding, a session credential or an operation intent, so it is never printed,
 * and equality runs in constant time (`MessageDigest.isEqual`): comparing a
 * presented digest with a stored one does not reveal how many leading bytes
 * match. The length check does not establish entropy, and holding a digest
 * establishes no authority.
 */
final class Sha256Digest private (input: Array[Byte]) {
  // Scala's `private` does not reach the JVM: Java code can call this
  // constructor. So the constructor itself checks the length and keeps its own
  // copy; the factories only add the typed error.
  require(input != null && input.length == Sha256Digest.Length, "A SHA-256 digest is exactly 32 bytes")
  private val value: Array[Byte] = input.clone()

  /** A copy, so no caller can change the digest. */
  def bytes: Array[Byte]        = value.clone()
  override def toString: String = "Sha256Digest(<redacted>)"
  override def equals(other: Any): Boolean = other match {
    case that: Sha256Digest => MessageDigest.isEqual(value, that.value)
    case _                  => false
  }
  override def hashCode(): Int = java.util.Arrays.hashCode(value)
}

object Sha256Digest {
  val Length: Int = 32

  /**
   * A digest that was stored or received. The bytes are copied. Missing bytes
   * have no length of 32, so they are refused like any other length.
   */
  def fromBytes(value: Array[Byte]): Either[DigestError, Sha256Digest] =
    if (value != null && value.length == Length) Right(new Sha256Digest(value)) else Left(DigestError.InvalidLength)

  /**
   * The digest of the UTF-8 bytes of a text. A missing text is refused with
   * `IllegalArgumentException`, as a missing array is by the constructor.
   */
  def ofUtf8(text: String): Sha256Digest = {
    require(text != null, "Missing text for SHA-256 digest")
    new Sha256Digest(MessageDigest.getInstance("SHA-256").digest(text.getBytes(UTF_8)))
  }
}
