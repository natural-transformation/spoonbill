package bench

import spoonbill.core.auth.{BrowserConfiguration, BrowserProviderScope}

// A checkout from 14.0 on: a configuration holds its cookie settings in a
// BrowserPolicy, and `parse` builds one from texts.

/** A configuration with insecure cookies for one loopback origin. */
def loopbackConfiguration(scope: BrowserProviderScope, origin: String): BrowserConfiguration =
  BrowserConfiguration
    .parse(scope.realm, scope.cookieNamespace, Set(origin), secureCookies = false)
    .fold(errors => throw new IllegalArgumentException(errors.map(_.message).mkString("; ")), identity)

extension (configuration: BrowserConfiguration) {
  def bindingCookie: String = configuration.policy.bindingCookieName.value
  def sessionCookie: String = configuration.policy.sessionCookieName.value
  def cookieMaxAge: Long    = configuration.policy.cookieMaxAgeSeconds
}
