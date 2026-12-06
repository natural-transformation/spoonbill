package spoonbill.core.auth

/**
 * The name of a browser cookie: 1 to 80 characters of `[A-Za-z0-9_-]`, so it
 * holds none of the separators of a cookie header (`;`, `=`, `,` or a space).
 * A class, not a text, so that a cast or Java code cannot pass a name that
 * `parse` refuses. Two names are equal when their texts are, and the text of
 * one is the name itself.
 */
final class CookieName private (val value: String) {
  // Scala's `private` does not reach the JVM: Java code can call this
  // constructor. So it checks the rule that `parse` reports as a value.
  require(CookieName.valid(value), "Not a cookie name")

  override def equals(other: Any): Boolean = other match {
    case that: CookieName => value == that.value
    case _                => false
  }
  override def hashCode(): Int  = value.hashCode
  override def toString: String = value
}

object CookieName {

  /** The name, or `InvalidCookieName` for any other text, a missing one too. */
  def parse(value: String): Either[BrowserPolicyError, CookieName] =
    Either.cond(valid(value), new CookieName(value), BrowserPolicyError.InvalidCookieName)

  private def valid(value: String): Boolean = value != null && value.matches("[A-Za-z0-9_-]{1,80}")
}
