package spoonbill.server

import java.util.UUID
import spoonbill.auth.BrowserReplacementRequest
import spoonbill.core.auth.BrowserPolicyValidation

enum AuthenticationReplacementRecovery {
  case ActivateExistingCookie
  case NotCommitted
  case Deliver(token: BrowserSessionToken)
  case Unavailable
}

/**
 * Framework-only transport callbacks; no application view or principal is
 * returned.
 */
final case class AuthenticationReplacementConfig[F[_]](
  pending: BrowserReplacementRequest => F[Boolean],
  recover: BrowserReplacementRequest => F[AuthenticationReplacementRecovery],
  activate: (String, Option[String]) => F[Boolean]
)

/**
 * A transport-only opaque credential. Deliberately not a Product or
 * serializable UI value.
 */
final class BrowserSessionToken private (private[spoonbill] val value: String) {
  override def toString: String = "BrowserSessionToken([redacted])"
}

object BrowserSessionToken {
  def fromString(value: String): Either[String, BrowserSessionToken] =
    if (BrowserPolicyValidation.token(value)) Right(new BrowserSessionToken(value))
    else Left("Invalid browser credential encoding")
}

/**
 * Cookie delivery is deliberately separate from session activation. The host
 * must validate the completion against the HttpOnly browser binding, and the
 * next physical WebSocket handshake must activate it transactionally.
 *
 * Callbacks receive sensitive transport values: never store them in UI state,
 * include them in logs, or return them in action outcomes. Insecure cookies are
 * restricted to explicitly configured loopback origins for local testing.
 */
final case class AuthenticationCompletionConfig[F[_]](
  bindingCookieName: String,
  sessionCookieName: String,
  allowedOrigins: Set[String],
  secureCookies: Boolean,
  cookieMaxAgeSeconds: Long,
  deliver: (UUID, String) => F[Option[BrowserSessionToken]],
  logout: (String, Option[String]) => F[Unit],
  logoutRedirect: Option[String] = None,
  replacement: Option[AuthenticationReplacementConfig[F]] = None
) {
  // The same rules as BrowserConfiguration.create, so a custom guard cannot
  // configure the completion transport more loosely than browser authentication.
  locally {
    val errors = BrowserPolicyValidation.errors(
      bindingCookieName,
      sessionCookieName,
      allowedOrigins,
      secureCookies,
      cookieMaxAgeSeconds,
      logoutRedirect
    )
    require(errors.isEmpty, errors.mkString("; "))
  }
}
