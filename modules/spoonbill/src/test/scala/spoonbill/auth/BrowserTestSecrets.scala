package spoonbill.auth

import spoonbill.server.{BrowserBindingSecret, BrowserSessionToken}

/**
 * Test secrets from fixed texts. Each text must be a valid token: 43 URL-safe Base64 characters.
 *
 * The auth test kit has the same helper (`spoonbill.auth.testkit.BrowserTestSecrets`) for the
 * providers it tests. This module cannot use it: the kit depends on this module.
 */
object BrowserTestSecrets {
  def bindingSecret(text: String): BrowserBindingSecret = BrowserBindingSecret.fromString(text).toOption.get
  def sessionToken(text: String): BrowserSessionToken   = BrowserSessionToken.fromString(text).toOption.get
}
