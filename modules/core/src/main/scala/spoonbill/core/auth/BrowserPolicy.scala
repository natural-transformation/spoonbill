package spoonbill.core.auth

/** One rule of a browser policy. `parse` reports them in this order. */
enum BrowserPolicyError {
  case InvalidCookieName, DuplicateCookieNames, ReservedDeviceCookieName, HostPrefixRequiresSecure,
    InvalidCookieLifetime, MissingOrigins, InvalidOrigin, InvalidLogoutRedirect

  /** What the rule asks for, as the configuration reported it before it had types. */
  def message: String = this match {
    case InvalidCookieName        => "Invalid cookie name"
    case DuplicateCookieNames     => "The binding and session cookies must have distinct names"
    case ReservedDeviceCookieName => "A browser cookie must not reuse the device cookie"
    case HostPrefixRequiresSecure => "__Host- cookies require Secure"
    case InvalidCookieLifetime    => "Invalid cookie lifetime"
    case MissingOrigins           => "Browser authentication requires explicit origins"
    case InvalidOrigin =>
      "Origins must be exact HTTPS origins, written as a browser sends them; insecure mode is loopback only"
    case InvalidLogoutRedirect => "Logout redirect must be an origin-relative path"
  }
}

/**
 * The cookie, origin and logout settings of browser authentication: the
 * browser configuration and the completion transport each hold one, so both
 * check the same rules. Valid by construction: `create` and `parse` report
 * every broken rule, and the constructor refuses the same ones. Insecure
 * cookies are allowed only for explicit loopback origins, for local testing.
 * The completion transport may hold no logout redirect; a configuration
 * always holds one. Pure: no clock, entropy or environment.
 */
final case class BrowserPolicy private (
  bindingCookieName: CookieName,
  sessionCookieName: CookieName,
  allowedOrigins: Set[BrowserOrigin],
  secureCookies: Boolean,
  cookieMaxAgeSeconds: Long,
  logoutRedirect: Option[OriginRelativePath]
) {
  // Scala's `private` does not reach the JVM, and the case-class mirror's
  // public `fromProduct` calls this constructor too. So the constructor checks
  // the same rules as `create`, which reports them as values before it builds.
  locally {
    val errors = BrowserPolicy.errors(
      bindingCookieName,
      sessionCookieName,
      allowedOrigins,
      secureCookies,
      cookieMaxAgeSeconds,
      logoutRedirect
    )
    require(errors.isEmpty, errors.map(_.message).mkString("; "))
  }

  // The texts of the allowed origins, read once: an `Origin` header is compared as a text.
  private val originTexts: Set[String] = allowedOrigins.map(_.value)

  /**
   * Whether an `Origin` header is one of the allowed origins, exactly as a
   * browser writes it. A missing header equals no text of the set.
   */
  def allowsOrigin(headerValue: String): Boolean = originTexts.contains(headerValue)
}

object BrowserPolicy {
  private val DeviceCookie        = "deviceId"
  private val HostPrefix          = "__Host-"
  private val MaxCookieAgeSeconds = 31536000L

  /**
   * A binding or session token: 32 random bytes in URL-safe Base64 without
   * padding, so exactly 43 characters of `[A-Za-z0-9_-]`. A token that has the
   * syntax establishes no authority.
   */
  def validToken(value: String): Boolean = value != null && value.matches("[A-Za-z0-9_-]{43}")

  /** The policy of these settings, or each rule that they break. */
  def create(
    bindingCookieName: CookieName,
    sessionCookieName: CookieName,
    allowedOrigins: Set[BrowserOrigin],
    secureCookies: Boolean,
    cookieMaxAgeSeconds: Long,
    logoutRedirect: Option[OriginRelativePath]
  ): Either[Vector[BrowserPolicyError], BrowserPolicy] = {
    val found =
      errors(bindingCookieName, sessionCookieName, allowedOrigins, secureCookies, cookieMaxAgeSeconds, logoutRedirect)
    Either.cond(
      found.isEmpty,
      new BrowserPolicy(
        bindingCookieName,
        sessionCookieName,
        allowedOrigins,
        secureCookies,
        cookieMaxAgeSeconds,
        logoutRedirect
      ),
      found
    )
  }

  /**
   * The policy of these texts, or each rule that they break, in the order of
   * `BrowserPolicyError`. The two names are compared as texts, so two equal
   * texts that are no cookie names break both the name rule and the rule of
   * distinct names. A missing origin set is the missing-origins error, and a
   * missing redirect option is an invalid redirect.
   */
  def parse(
    bindingCookieName: String,
    sessionCookieName: String,
    allowedOrigins: Set[String],
    secureCookies: Boolean,
    cookieMaxAgeSeconds: Long,
    logoutRedirect: Option[String]
  ): Either[Vector[BrowserPolicyError], BrowserPolicy] = {
    val binding = CookieName.parse(bindingCookieName).toOption
    val session = CookieName.parse(sessionCookieName).toOption
    // An origin that is no origin, or one that the cookie setting does not allow, is `None`.
    val origins = Option(allowedOrigins)
      .getOrElse(Set.empty[String])
      .map(text => BrowserOrigin.parse(text).toOption.filter(_.allowedWith(secureCookies)))
    // `None` for a missing option and for a text that is no path; else the redirect, which may be none.
    val redirect = Option(logoutRedirect).flatMap {
      case None       => Some(None)
      case Some(text) => OriginRelativePath.parse(text).toOption.map(Some(_))
    }
    val namesValid = binding.isDefined && session.isDefined
    val found = nameErrors(bindingCookieName, sessionCookieName, namesValid, secureCookies) ++
      settingErrors(cookieMaxAgeSeconds, origins, redirect)
    (binding, session, redirect) match {
      case (Some(bindingName), Some(sessionName), Some(path)) if found.isEmpty =>
        Right(new BrowserPolicy(bindingName, sessionName, origins.flatten, secureCookies, cookieMaxAgeSeconds, path))
      case _ => Left(found)
    }
  }

  // The rules of `create` and of the constructor: those of `parse`, where a
  // missing value is refused as a text that the rule refuses.
  private def errors(
    bindingCookieName: CookieName,
    sessionCookieName: CookieName,
    allowedOrigins: Set[BrowserOrigin],
    secureCookies: Boolean,
    cookieMaxAgeSeconds: Long,
    logoutRedirect: Option[OriginRelativePath]
  ): Vector[BrowserPolicyError] =
    nameErrors(
      Option(bindingCookieName).map(_.value).orNull,
      Option(sessionCookieName).map(_.value).orNull,
      bindingCookieName != null && sessionCookieName != null,
      secureCookies
    ) ++ settingErrors(
      cookieMaxAgeSeconds,
      Option(allowedOrigins)
        .getOrElse(Set.empty[BrowserOrigin])
        .map(origin => Option(origin).filter(_.allowedWith(secureCookies))),
      Option(logoutRedirect).filterNot(_.contains(null))
    )

  // The rules on the two names, read as texts: `namesValid` says whether both
  // are cookie names.
  private def nameErrors(
    bindingCookieName: String,
    sessionCookieName: String,
    namesValid: Boolean,
    secureCookies: Boolean
  ): Vector[BrowserPolicyError] = {
    val names = Vector(bindingCookieName, sessionCookieName)
    Vector(
      Option.when(!namesValid)(BrowserPolicyError.InvalidCookieName),
      Option.when(bindingCookieName == sessionCookieName)(BrowserPolicyError.DuplicateCookieNames),
      Option.when(names.contains(DeviceCookie))(BrowserPolicyError.ReservedDeviceCookieName),
      Option.when(!secureCookies && names.exists(name => name != null && name.startsWith(HostPrefix)))(
        BrowserPolicyError.HostPrefixRequiresSecure
      )
    ).flatten
  }

  // The rules on the lifetime, the origins and the redirect. An origin is
  // `None` where the rule refuses it, and so is the redirect option.
  private def settingErrors(
    cookieMaxAgeSeconds: Long,
    origins: Set[Option[BrowserOrigin]],
    redirect: Option[Option[OriginRelativePath]]
  ): Vector[BrowserPolicyError] =
    Vector(
      Option.when(cookieMaxAgeSeconds <= 0 || cookieMaxAgeSeconds > MaxCookieAgeSeconds)(
        BrowserPolicyError.InvalidCookieLifetime
      ),
      Option.when(origins.isEmpty)(BrowserPolicyError.MissingOrigins),
      Option.when(origins.contains(None))(BrowserPolicyError.InvalidOrigin),
      Option.when(redirect.isEmpty)(BrowserPolicyError.InvalidLogoutRedirect)
    ).flatten
}
