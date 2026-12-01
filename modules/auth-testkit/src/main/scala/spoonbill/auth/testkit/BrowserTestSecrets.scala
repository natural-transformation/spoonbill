package spoonbill.auth.testkit

import spoonbill.server.{BrowserBindingSecret, BrowserSessionToken}

/** Test secrets from fixed texts. Each text must be a valid token: 43 URL-safe Base64 characters. */
object BrowserTestSecrets {
  def bindingSecret(text: String): BrowserBindingSecret = BrowserBindingSecret.fromString(text).toOption.get
  def sessionToken(text: String): BrowserSessionToken   = BrowserSessionToken.fromString(text).toOption.get
}
