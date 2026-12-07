package spoonbill.core.auth

import scala.annotation.tailrec

/**
 * A path on the page's own origin, as a logout redirect names one. It starts
 * with `/` and has no second `/` right after it, so it names no other host.
 * Then come the characters of a path, a query and a fragment as RFC 3986
 * writes them: ASCII letters and digits, `-._~!$&'()*+,;=:@/?`, at most one
 * `#`, and `%` only as the start of an escape of two hex digits. So it holds
 * no backslash, no space, no control character, no DELETE and nothing beyond
 * ASCII: write `/caf%C3%A9` for `/café`, and `%5B` and `%5D` for brackets.
 *
 * The rule reads characters only, with no URI parser of the JDK. How a
 * browser resolves the path is not part of it.
 */
final class OriginRelativePath private (val value: String) {
  // Scala's `private` does not reach the JVM: Java code can call this
  // constructor. So it checks the rule that `parse` reports as a value.
  require(OriginRelativePath.valid(value), "Not an origin-relative path")

  override def equals(other: Any): Boolean = other match {
    case that: OriginRelativePath => value == that.value
    case _                        => false
  }
  override def hashCode(): Int  = value.hashCode
  override def toString: String = value
}

object OriginRelativePath {

  /** `/`: the root of the page's origin. */
  val Root: OriginRelativePath = new OriginRelativePath("/")

  /**
   * The path, or `InvalidLogoutRedirect` for any other text, a missing one too:
   * the logout redirect is the one setting that holds such a path.
   */
  def parse(value: String): Either[BrowserPolicyError, OriginRelativePath] =
    Either.cond(valid(value), new OriginRelativePath(value), BrowserPolicyError.InvalidLogoutRedirect)

  private def valid(value: String): Boolean =
    value != null && value.startsWith("/") && !value.startsWith("//") && value.count(_ == '#') <= 1 &&
      characters(value.toList)

  // Every character is one that the rule allows, and every `%` starts an
  // escape of two hex digits.
  @tailrec
  private def characters(rest: List[Char]): Boolean = rest match {
    case Nil                        => true
    case '%' :: high :: low :: tail => hex(high) && hex(low) && characters(tail)
    case '%' :: _                   => false
    case unit :: tail               => allowed(unit) && characters(tail)
  }

  // An unreserved character, a sub-delimiter, or one of `:@/?#`.
  private def allowed(unit: Char): Boolean =
    (unit >= 'a' && unit <= 'z') || (unit >= 'A' && unit <= 'Z') || (unit >= '0' && unit <= '9') ||
      "-._~!$&'()*+,;=:@/?#".indexOf(unit.toInt) >= 0

  private def hex(unit: Char): Boolean =
    (unit >= '0' && unit <= '9') || (unit >= 'a' && unit <= 'f') || (unit >= 'A' && unit <= 'F')
}
