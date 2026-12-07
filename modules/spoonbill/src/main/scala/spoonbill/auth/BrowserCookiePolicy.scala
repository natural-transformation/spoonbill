package spoonbill.auth

import spoonbill.core.auth.BrowserConfiguration
import spoonbill.server.{BrowserBindingSecret, BrowserSessionToken}
import spoonbill.web.Request

/** Coordinator cookie/origin policy. Completion service retains its additional Sec-Fetch-Site check. */
private[auth] final class BrowserCookiePolicy(configuration: BrowserConfiguration) {
  def tokens(request: Request.Head): Option[(BrowserBindingSecret, Option[BrowserSessionToken])] = {
    val names = Set(configuration.policy.bindingCookieName.value, configuration.policy.sessionCookieName.value)
    val pairs = request.renderedCookie.toSeq.flatMap(_.split(';')).map(_.trim).filter(_.nonEmpty)
    val decoded =
      pairs.map(pair => scala.util.Try(java.net.URLDecoder.decode(pair.takeWhile(_ != '='), "UTF-8")).toOption)
    val duplicates = names.exists(name => decoded.count(_.contains(name)) > 1)
    val token      = request.cookie(configuration.policy.sessionCookieName.value).map(BrowserSessionToken.fromString)
    // A session cookie that is no token denies the request, as before.
    if (duplicates || decoded.exists(_.isEmpty) || token.exists(_.isLeft)) None
    else
      request
        .cookie(configuration.policy.bindingCookieName.value)
        .flatMap(BrowserBindingSecret.fromString(_).toOption)
        .map(_ -> token.flatMap(_.toOption))
  }

  def allowedOrigin(request: Request.Head): Boolean = {
    val origins = request.headers.collect { case (name, value) if name.equalsIgnoreCase("Origin") => value }
    origins.size == 1 && configuration.policy.allowsOrigin(origins.head)
  }
}
