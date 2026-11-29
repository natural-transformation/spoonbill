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
final class Sha256Digest private (private val value: Array[Byte]) {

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

  /** A digest that was stored or received. The bytes are copied. */
  def fromBytes(value: Array[Byte]): Either[DigestError, Sha256Digest] =
    if (value.length == Length) Right(new Sha256Digest(value.clone())) else Left(DigestError.InvalidLength)

  /** The digest of the UTF-8 bytes of a text. */
  def ofUtf8(text: String): Sha256Digest =
    new Sha256Digest(MessageDigest.getInstance("SHA-256").digest(text.getBytes(UTF_8)))
}
