package spoonbill.auth

import spoonbill.server.{BrowserBindingSecret, BrowserSessionToken}

/**
 * The text of a browser binding or a session token, for a provider or a
 * provider decorator that must hash or store it with its own scheme, such as a
 * host's logout audit that finds its session by its own hash of the cookies.
 *
 * It is the only public way to read a secret's text. Application and UI code
 * never need it, so a lint rule or a review can refuse this one import there.
 * Never log, store or display the text.
 */
object BrowserSecretAccess {
  def reveal(binding: BrowserBindingSecret): String = binding.reveal
  def reveal(token: BrowserSessionToken): String    = token.reveal
}
