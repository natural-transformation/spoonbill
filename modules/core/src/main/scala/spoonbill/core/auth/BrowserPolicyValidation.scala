package spoonbill.core.auth

import java.net.URI
import scala.util.Try

/**
 * The browser policy rules that every configuration of browser
 * authentication shares: the browser configuration and the completion
 * transport check the same cookie, origin and redirect settings, and every
 * route reads binding and session tokens with the same syntax. Pure: no
 * clock, entropy or environment. A token that has the syntax establishes no
 * authority.
 */
object BrowserPolicyValidation {

  /**
   * A binding or session token: 32 random bytes in URL-safe Base64 without
   * padding, so exactly 43 characters of `[A-Za-z0-9_-]`.
   */
  def token(value: String): Boolean = value != null && value.matches("[A-Za-z0-9_-]{43}")

  /**
   * One message for each rule that the cookie, origin and logout settings
   * break; empty when they are valid. Insecure cookies are allowed only for
   * explicit loopback origins, for local testing.
   */
  def errors(
    bindingCookieName: String,
    sessionCookieName: String,
    allowedOrigins: Set[String],
    secureCookies: Boolean,
    cookieMaxAgeSeconds: Long,
    logoutRedirect: Option[String]
  ): Vector[String] = {
    val names = Vector(bindingCookieName, sessionCookieName)
    // A missing origin set is the missing-origins error, not a crash that
    // would hide the other errors; a missing redirect option is an invalid one.
    val origins = Option(allowedOrigins).getOrElse(Set.empty[String])
    Vector(
      Option.when(!names.forall(cookieName))("Invalid cookie name"),
      Option.when(bindingCookieName == sessionCookieName)("The binding and session cookies must have distinct names"),
      Option.when(names.contains("deviceId"))("A browser cookie must not reuse the device cookie"),
      Option.when(!secureCookies && names.exists(name => name != null && name.startsWith("__Host-")))(
        "__Host- cookies require Secure"
      ),
      Option.when(cookieMaxAgeSeconds <= 0 || cookieMaxAgeSeconds > 31536000L)("Invalid cookie lifetime"),
      Option.when(origins.isEmpty)("Browser authentication requires explicit origins"),
      Option.when(!origins.forall(origin(_, secureCookies)))(
        "Origins must be exact HTTPS origins, written as a browser sends them; insecure mode is loopback only"
      ),
      Option.when(logoutRedirect == null || !logoutRedirect.forall(originRelativePath))(
        "Logout redirect must be an origin-relative path"
      )
    ).flatten
  }

  private def cookieName(value: String): Boolean = value != null && value.matches("[A-Za-z0-9_-]{1,80}")

  // An origin as a browser writes it (`BrowserOrigin`), and one that the cookie setting allows.
  private def origin(value: String, secureCookies: Boolean): Boolean =
    BrowserOrigin.parse(value).exists(_.allowedWith(secureCookies))

  private def originRelativePath(value: String): Boolean =
    value != null && value.startsWith("/") && !value.startsWith("//") && !value.exists(c => c == '\\' || c <= ' ') &&
      Try(new URI(value)).toOption.exists(uri => uri.getScheme == null && uri.getRawAuthority == null)
}
