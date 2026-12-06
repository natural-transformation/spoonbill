package spoonbill.core.auth

/**
 * The realm and the cookie namespace that a provider serves: both present, of
 * 1 to 96 characters from `[A-Za-z0-9_.-]`.
 */
final case class BrowserProviderScope(realm: String, cookieNamespace: String) {
  // The JVM constructor and the case-class mirror are public, so they check
  // the rule that `parse` reports as a value.
  require(BrowserProviderScope.valid(realm, cookieNamespace), "Not a browser provider scope")
}

object BrowserProviderScope {

  /** The scope, or `InvalidScope` when a part is missing or breaks the rule. */
  def parse(realm: String, cookieNamespace: String): Either[BrowserConfigurationError, BrowserProviderScope] =
    Either.cond(
      valid(realm, cookieNamespace),
      new BrowserProviderScope(realm, cookieNamespace),
      BrowserConfigurationError.InvalidScope
    )

  /** Both parts present, of 1 to 96 characters from `[A-Za-z0-9_.-]`. */
  private def valid(realm: String, cookieNamespace: String): Boolean =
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
 * One rule of a browser configuration: its own, then those of its policy.
 * `parse` reports them in this order.
 */
enum BrowserConfigurationError {
  case InvalidScope, NonPositivePendingOperations, InvalidCapacityWarningPercent, MissingPolicy, MissingLogoutRedirect
  case Policy(error: BrowserPolicyError)

  /** What the rule asks for, as the configuration reported it before it had types. */
  def message: String = this match {
    case InvalidScope                  => "Invalid browser provider scope"
    case NonPositivePendingOperations  => "Pending operation capacity must be positive"
    case InvalidCapacityWarningPercent => "Capacity warning percentage must be between 1 and 99"
    case MissingPolicy                 => "Missing browser policy"
    case MissingLogoutRedirect         => "Browser authentication requires a logout redirect"
    case Policy(error)                 => error.message
  }
}

/**
 * Immutable configuration, valid by construction: `create` and `parse` check
 * every field and report each broken rule. Its policy always holds a logout
 * redirect. Validation reads no clock, entropy or environment.
 */
final case class BrowserConfiguration private (
  scope: BrowserProviderScope,
  policy: BrowserPolicy,
  maxPendingOperations: Int,
  capacityWarningPercent: Int
) {
  // Scala's `private` does not reach the JVM, and the case-class mirror's
  // public `fromProduct` calls this constructor too. So the constructor checks
  // the same rules as `create`, which reports them as values before it builds.
  locally {
    val errors = BrowserConfiguration.errors(scope, policy, maxPendingOperations, capacityWarningPercent)
    require(errors.isEmpty, errors.map(_.message).mkString("; "))
  }
}

object BrowserConfiguration {

  /** The configuration of a scope and a policy, or each rule that they break. */
  def create(
    scope: BrowserProviderScope,
    policy: BrowserPolicy,
    maxPendingOperations: Int = 256,
    capacityWarningPercent: Int = 80
  ): Either[Vector[BrowserConfigurationError], BrowserConfiguration] = {
    val found = errors(scope, policy, maxPendingOperations, capacityWarningPercent)
    Either.cond(
      found.isEmpty,
      new BrowserConfiguration(scope, policy, maxPendingOperations, capacityWarningPercent),
      found
    )
  }

  /**
   * The configuration of these texts and numbers, or each rule that they
   * break, in the order of `BrowserConfigurationError`: the scope, the two
   * numbers, then the rules of the policy. A missing or invalid redirect is
   * the policy's `InvalidLogoutRedirect`.
   */
  def parse(
    realm: String,
    cookieNamespace: String,
    allowedOrigins: Set[String],
    bindingCookieName: String = "spoonbill_binding",
    sessionCookieName: String = "spoonbill_session",
    secureCookies: Boolean = true,
    cookieMaxAgeSeconds: Long = 3600,
    maxPendingOperations: Int = 256,
    logoutRedirect: String = "/",
    capacityWarningPercent: Int = 80
  ): Either[Vector[BrowserConfigurationError], BrowserConfiguration] = {
    val scope = BrowserProviderScope.parse(realm, cookieNamespace)
    val policy = BrowserPolicy.parse(
      bindingCookieName,
      sessionCookieName,
      allowedOrigins,
      secureCookies,
      cookieMaxAgeSeconds,
      Some(logoutRedirect)
    )
    val found = scope.left.toOption.toVector ++ limitErrors(maxPendingOperations, capacityWarningPercent) ++
      policy.left.toOption.toVector.flatten.map(BrowserConfigurationError.Policy(_))
    (scope, policy) match {
      case (Right(parsedScope), Right(parsedPolicy)) if found.isEmpty =>
        Right(new BrowserConfiguration(parsedScope, parsedPolicy, maxPendingOperations, capacityWarningPercent))
      case _ => Left(found)
    }
  }

  // A scope checks itself, so a present one is valid; a policy checks its own
  // rules, so what is left of it is that it is present and holds a redirect.
  private def errors(
    scope: BrowserProviderScope,
    policy: BrowserPolicy,
    maxPendingOperations: Int,
    capacityWarningPercent: Int
  ): Vector[BrowserConfigurationError] =
    Option.when(scope == null)(BrowserConfigurationError.InvalidScope).toVector ++
      limitErrors(maxPendingOperations, capacityWarningPercent) ++
      (if (policy == null) Some(BrowserConfigurationError.MissingPolicy)
       else Option.when(policy.logoutRedirect.isEmpty)(BrowserConfigurationError.MissingLogoutRedirect)).toVector

  private def limitErrors(maxPendingOperations: Int, capacityWarningPercent: Int): Vector[BrowserConfigurationError] =
    Vector(
      Option.when(maxPendingOperations <= 0)(BrowserConfigurationError.NonPositivePendingOperations),
      Option.when(capacityWarningPercent <= 0 || capacityWarningPercent >= 100)(
        BrowserConfigurationError.InvalidCapacityWarningPercent
      )
    ).flatten
}
