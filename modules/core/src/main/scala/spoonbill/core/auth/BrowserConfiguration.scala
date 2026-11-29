package spoonbill.core.auth

final case class BrowserProviderScope(realm: String, cookieNamespace: String) {

  /** Both parts present, of 1 to 96 characters from `[A-Za-z0-9_.-]`. */
  private[auth] def valid: Boolean =
    Vector(realm, cookieNamespace).forall(part => part != null && part.matches("[A-Za-z0-9_.-]{1,96}"))
}

/** Authority topology; choosing a mode does not elect or fence a provider. */
enum BrowserOwnership {
  case ExclusiveScope, SharedViews
}

/**
 * A provider must explicitly establish the shared atomic domain and ownership
 * policy. Advertising a capability is a trusted SPI contract, not a substitute
 * for conformance tests against its actual storage engine. ExclusiveScope
 * requires one provider for the whole scope. SharedViews instead
 * requires authoritative per-view takeover, output admission and stale-writer
 * fencing across every overlapping provider in that scope.
 */
final case class BrowserProviderCapabilities(
  atomicHostPreparation: Boolean,
  durable: Boolean,
  ownership: BrowserOwnership
)

/**
 * Immutable configuration, valid by construction: `create` checks every field
 * and reports each broken rule. Validation reads no clock, entropy or
 * environment.
 */
final case class BrowserConfiguration private (
  scope: BrowserProviderScope,
  allowedOrigins: Set[String],
  bindingCookieName: String,
  sessionCookieName: String,
  secureCookies: Boolean,
  cookieMaxAgeSeconds: Long,
  maxPendingOperations: Int,
  logoutRedirect: String,
  capacityWarningPercent: Int
) {
  // Scala's `private` does not reach the JVM, and the case-class mirror's
  // public `fromProduct` calls this constructor too. So the constructor checks
  // the same rules as `create`, which reports them as values before it builds.
  locally {
    val errors = BrowserConfiguration.errors(
      scope,
      allowedOrigins,
      bindingCookieName,
      sessionCookieName,
      secureCookies,
      cookieMaxAgeSeconds,
      maxPendingOperations,
      logoutRedirect,
      capacityWarningPercent
    )
    require(errors.isEmpty, errors.mkString("; "))
  }
}

object BrowserConfiguration {

  /** The configuration, or one message for each rule that the fields break. */
  def create(
    scope: BrowserProviderScope,
    allowedOrigins: Set[String],
    bindingCookieName: String = "spoonbill_binding",
    sessionCookieName: String = "spoonbill_session",
    secureCookies: Boolean = true,
    cookieMaxAgeSeconds: Long = 3600,
    maxPendingOperations: Int = 256,
    logoutRedirect: String = "/",
    capacityWarningPercent: Int = 80
  ): Either[Vector[String], BrowserConfiguration] = {
    val found = errors(
      scope,
      allowedOrigins,
      bindingCookieName,
      sessionCookieName,
      secureCookies,
      cookieMaxAgeSeconds,
      maxPendingOperations,
      logoutRedirect,
      capacityWarningPercent
    )
    Either.cond(
      found.isEmpty,
      new BrowserConfiguration(
        scope,
        allowedOrigins,
        bindingCookieName,
        sessionCookieName,
        secureCookies,
        cookieMaxAgeSeconds,
        maxPendingOperations,
        logoutRedirect,
        capacityWarningPercent
      ),
      found
    )
  }

  private def errors(
    scope: BrowserProviderScope,
    allowedOrigins: Set[String],
    bindingCookieName: String,
    sessionCookieName: String,
    secureCookies: Boolean,
    cookieMaxAgeSeconds: Long,
    maxPendingOperations: Int,
    logoutRedirect: String,
    capacityWarningPercent: Int
  ): Vector[String] = {
    val scopeValid = scope != null && scope.valid
    Vector(
      Option.when(!scopeValid)("Invalid browser provider scope"),
      Option.when(maxPendingOperations <= 0)("Pending operation capacity must be positive"),
      Option.when(capacityWarningPercent <= 0 || capacityWarningPercent >= 100)(
        "Capacity warning percentage must be between 1 and 99"
      )
    ).flatten ++ BrowserPolicyValidation.errors(
      bindingCookieName,
      sessionCookieName,
      allowedOrigins,
      secureCookies,
      cookieMaxAgeSeconds,
      Some(logoutRedirect)
    )
  }
}
