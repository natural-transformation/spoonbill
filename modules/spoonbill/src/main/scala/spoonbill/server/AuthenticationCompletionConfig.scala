package spoonbill.server

import java.util.UUID
import spoonbill.auth.BrowserReplacementRequest
import spoonbill.core.auth.BrowserPolicy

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
  activate: (BrowserBindingSecret, Option[BrowserSessionToken]) => F[Boolean]
)

/**
 * Cookie delivery is deliberately separate from session activation. The host
 * must validate the completion against the HttpOnly browser binding, and the
 * next physical WebSocket handshake must activate it transactionally.
 *
 * Callbacks receive sensitive transport values: never store them in UI state,
 * include them in logs, or return them in action outcomes. Insecure cookies are
 * restricted to explicitly configured loopback origins for local testing.
 *
 * Logout receives the session token when the session cookie holds one. A
 * session cookie that is no token is no credential, so it arrives as None:
 * logout stays binding-wide and still clears that cookie.
 *
 * The policy holds the cookie names, the allowed origins and the cookie
 * settings. Its logout redirect is where logout sends the browser with a 303;
 * a policy without one answers logout with a 204.
 */
final case class AuthenticationCompletionConfig[F[_]](
  policy: BrowserPolicy,
  deliver: (UUID, BrowserBindingSecret) => F[Option[BrowserSessionToken]],
  logout: (BrowserBindingSecret, Option[BrowserSessionToken]) => F[Unit],
  replacement: Option[AuthenticationReplacementConfig[F]] = None
) {
  // The same rules as BrowserConfiguration.create, so a custom guard cannot
  // configure the completion transport more loosely than browser authentication:
  // a policy checks them itself, and a missing one is refused here.
  require(policy != null, "Missing browser policy")
}
