package spoonbill.server

import java.security.SecureRandom
import java.util.Base64

/** The script nonce for one HTML response. Use `source` in the policy text. */
final class ScriptNonce private[spoonbill] (val value: String) {
  require(value != null && ScriptNonce.format.matches(value), "Expected a 24-character Base64 script nonce")

  /** The complete quoted source expression, including the nonce prefix. */
  def source: String = s"'nonce-$value'"

  override def toString: String = "ScriptNonce(<redacted>)"
}

object ScriptNonce {
  private val format = "[A-Za-z0-9+/]{24}".r
  private val randomBytes = new SecureRandom()

  /** Generate a fresh 144-bit nonce, also useful for testing an application's policy builder. */
  def random(): ScriptNonce = {
    val bytes = new Array[Byte](18)
    randomBytes.nextBytes(bytes)
    new ScriptNonce(Base64.getEncoder.withoutPadding().encodeToString(bytes))
  }
}

/**
 * One HTML response's enforced policy, report-only policy, or both.
 * The application chooses the directives. Spoonbill checks the header values
 * for printable ASCII and supplies each header name once.
 */
final class ContentSecurityPolicy private (val enforced: Option[String], val reportOnly: Option[String]) {
  require(
    enforced != null && reportOnly != null && (enforced.nonEmpty || reportOnly.nonEmpty),
    "Supply at least one content security policy"
  )
  require(
    enforced.forall(ContentSecurityPolicy.validHeader) && reportOnly.forall(ContentSecurityPolicy.validHeader),
    "Policy headers must contain nonblank printable ASCII text"
  )

  private[spoonbill] def headers: Seq[(String, String)] =
    enforced.toList.map("Content-Security-Policy" -> _) ++
      reportOnly.toList.map("Content-Security-Policy-Report-Only" -> _)

  // Policy text can contain the nonce in any spelling chosen by the application.
  override def toString: String =
    (enforced.map(_ => "enforced").toList ++ reportOnly.map(_ => "reportOnly"))
      .mkString("ContentSecurityPolicy(", ", ", ")")
}

object ContentSecurityPolicy {
  private def validHeader(value: String): Boolean =
    value != null && value.exists(_ != ' ') && value.forall(c => c >= ' ' && c <= '~')

  def enforced(policy: String): ContentSecurityPolicy = new ContentSecurityPolicy(Some(policy), None)

  def reportOnly(policy: String): ContentSecurityPolicy = new ContentSecurityPolicy(None, Some(policy))

  def both(enforced: String, reportOnly: String): ContentSecurityPolicy =
    new ContentSecurityPolicy(Some(enforced), Some(reportOnly))
}
