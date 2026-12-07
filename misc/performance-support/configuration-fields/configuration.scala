package bench

import spoonbill.core.auth.{BrowserConfiguration, BrowserProviderScope}

// A checkout before 14.0: a configuration holds its cookie settings as fields,
// and `create` takes the scope and the origins. Before 12.0 the aliases of
// before-12/AuthAliases.scala give the same names.

/** A configuration with insecure cookies for one loopback origin. */
def loopbackConfiguration(scope: BrowserProviderScope, origin: String): BrowserConfiguration =
  BrowserConfiguration
    .create(scope, Set(origin), secureCookies = false)
    .fold(errors => throw new IllegalArgumentException(errors.mkString("; ")), identity)

extension (configuration: BrowserConfiguration) {
  def bindingCookie: String = configuration.bindingCookieName
  def sessionCookie: String = configuration.sessionCookieName
  def cookieMaxAge: Long    = configuration.cookieMaxAgeSeconds
}
