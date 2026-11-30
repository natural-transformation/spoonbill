package spoonbill.server

import spoonbill.core.auth.BrowserPolicyValidation
import spoonbill.core.security.Sha256Digest

/**
 * The browser binding: the HttpOnly cookie that ties one browser to its
 * records. It is a bearer secret, since whoever presents it speaks for that
 * browser. So it is deliberately neither a Product nor serializable, and it is
 * never printed.
 *
 * Two parses of the same cookie are equal: equality compares the SHA-256
 * digests in constant time, and the hash code comes from the digest. `digest`
 * is the non-bearer form, for keys, locks and stored lookups. `reveal` returns
 * the cookie text, for a host that must hash it with its own scheme; never log,
 * store or display that text.
 */
final class BrowserBindingSecret private (text: String) {
  // Scala's `private` does not reach the JVM: Java code can call this
  // constructor, so the constructor itself checks the text.
  require(BrowserPolicyValidation.token(text), BrowserBindingSecret.InvalidEncoding)

  /** A key for this browser, never a proof of it. */
  val digest: Sha256Digest = Sha256Digest.ofUtf8(text)

  /** The cookie text. Never log, store or display it. */
  def reveal: String = text

  override def equals(other: Any): Boolean = other match {
    case that: BrowserBindingSecret => digest == that.digest
    case _                          => false
  }
  override def hashCode(): Int  = digest.hashCode()
  override def toString: String = "BrowserBindingSecret([redacted])"
}

object BrowserBindingSecret {
  private val InvalidEncoding = "Invalid browser binding encoding"

  def fromString(value: String): Either[String, BrowserBindingSecret] =
    if (BrowserPolicyValidation.token(value)) Right(new BrowserBindingSecret(value))
    else Left(InvalidEncoding)
}

/**
 * The browser session token: the cookie that a completed sign-in delivers.
 * A transport-only bearer secret, deliberately not a Product or serializable
 * UI value, and never printed.
 *
 * Equality and `digest` work as for [[BrowserBindingSecret]], so two parses of
 * the same cookie are equal. A token and a binding are different types, so one
 * cannot be passed where the other is expected.
 */
final class BrowserSessionToken private (text: String) {
  // Checked here for the same reason as the binding's constructor.
  require(BrowserPolicyValidation.token(text), BrowserSessionToken.InvalidEncoding)

  /** A key for this credential, never a proof of it. */
  val digest: Sha256Digest = Sha256Digest.ofUtf8(text)

  /** The cookie text. Never log, store or display it. */
  def reveal: String = text

  override def equals(other: Any): Boolean = other match {
    case that: BrowserSessionToken => digest == that.digest
    case _                         => false
  }
  override def hashCode(): Int  = digest.hashCode()
  override def toString: String = "BrowserSessionToken([redacted])"
}

object BrowserSessionToken {
  private val InvalidEncoding = "Invalid browser credential encoding"

  def fromString(value: String): Either[String, BrowserSessionToken] =
    if (BrowserPolicyValidation.token(value)) Right(new BrowserSessionToken(value))
    else Left(InvalidEncoding)
}
