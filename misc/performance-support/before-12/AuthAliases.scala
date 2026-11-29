// Compiled only into a checkout from before 12.0, next to a benchmark fixture
// written for 12.0. 12.0 moved these pure core types from spoonbill.auth to
// spoonbill.core.auth. Spoonbill 2.0.0 has no spoonbill.auth; 8.0.1, which the
// event-latency harness compares, has every name here.
package spoonbill.core.auth

export _root_.spoonbill.auth.{BrowserOwnership, BrowserProviderScope, HostPrincipal}

type BrowserConfiguration = _root_.spoonbill.auth.BrowserConfiguration

// 12.0 builds a configuration only through create, which checks it. Before
// 12.0 the constructor was public and BrowserAuthentication checked `errors`;
// this create gives a fixture the 12.0 call with that same check.
object BrowserConfiguration {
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
    val value = _root_.spoonbill.auth.BrowserConfiguration(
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
    Either.cond(value.errors.isEmpty, value, value.errors)
  }
}
