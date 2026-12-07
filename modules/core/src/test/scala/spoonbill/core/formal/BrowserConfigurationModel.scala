package spoonbill.core.formal

import Codec.*
import spoonbill.core.auth.*

/**
 * The browser policy and the configuration against
 * `BrowserPolicy/Configuration.lean`: `parse`, `create` and the constructor of
 * each.
 */
private[formal] object BrowserConfigurationModel {

  /** A set of origin texts: `null` when it is missing, else `[` and its texts separated by `|`. */
  private def originTexts(text: String): Set[String] = text match {
    case "null"      => null
    case "["         => Set.empty
    case s"[$inside" => inside.split('|').map(origin => nullable(origin)(string)).toSet
  }

  /** The broken rules as the models name them: the names of the Scala enum cases. */
  private def refused(errors: Vector[?]): String = s"err:${errors.mkString(",")}"

  // The models write only texts that their own type accepts as values, so a refusal here is a
  // fault of the table, not of the code under test.
  private def cookieName(text: String): CookieName =
    CookieName.parse(string(text)).fold(error => sys.error(s"Not a cookie name: $text, $error"), identity)

  // An origin text that `originTexts` has decoded already.
  private def origin(text: String): BrowserOrigin =
    BrowserOrigin.parse(text).fold(error => sys.error(s"Not an origin: $text, $error"), identity)

  private def path(text: String): OriginRelativePath =
    OriginRelativePath.parse(string(text)).fold(error => sys.error(s"Not a path: $text, $error"), identity)

  /** The six texts of a policy, as `parse` takes them. */
  final private case class PolicyTexts(
    binding: String,
    session: String,
    origins: Set[String],
    secure: Boolean,
    maxAge: Long,
    redirect: Option[String]
  ) {
    def parse: Either[Vector[BrowserPolicyError], BrowserPolicy] =
      BrowserPolicy.parse(binding, session, origins, secure, maxAge, redirect)

    /** Whether a policy holds exactly these texts. */
    def keptBy(made: BrowserPolicy): Boolean =
      made.bindingCookieName.value == binding && made.sessionCookieName.value == session &&
        made.allowedOrigins.map(_.value) == origins && made.secureCookies == secure &&
        made.cookieMaxAgeSeconds == maxAge && made.logoutRedirect.map(_.value) == redirect
  }

  private def policyTexts(row: Vector[String]): PolicyTexts =
    PolicyTexts(
      nullable(row(0))(string),
      nullable(row(1))(string),
      originTexts(row(2)),
      boolean(row(3)),
      long(row(4)),
      rawOption(row(5))(string)
    )

  /** The six values of a policy, as `create` and the constructor take them: a missing one is `null`. */
  final private case class PolicyValues(
    binding: CookieName,
    session: CookieName,
    origins: Set[BrowserOrigin],
    secure: Boolean,
    maxAge: Long,
    redirect: Option[OriginRelativePath]
  ) {

    /** Whether a policy holds exactly these values. */
    def keptBy(made: BrowserPolicy): Boolean =
      made.bindingCookieName == binding && made.sessionCookieName == session && made.allowedOrigins == origins &&
        made.secureCookies == secure && made.cookieMaxAgeSeconds == maxAge && made.logoutRedirect == redirect
  }

  private def policyValues(row: Vector[String]): PolicyValues =
    PolicyValues(
      nullable(row(0))(cookieName),
      nullable(row(1))(cookieName),
      Option(originTexts(row(2))).map(_.map(text => Option(text).map(origin(_)).orNull)).orNull,
      boolean(row(3)),
      long(row(4)),
      rawOption(row(5))(path)
    )

  /** A policy in one cell, as `policyCell` writes it: a valid one, which `parse` builds again. */
  private def policy(text: String): BrowserPolicy =
    policyTexts(cells(text, '~', 6)).parse.fold(errors => sys.error(s"Not a policy: $text, $errors"), identity)

  private def scope(text: String): BrowserProviderScope = {
    val parts = cells(text, '~', 2)
    BrowserProviderScope(string(parts(0)), string(parts(1)))
  }

  val table: ModelTable = ModelTable(
    "browser-configuration",
    Map(
      // A refusal is `err:` and its rules. A success is `ok` only when the factory returned the
      // texts or values it was given.
      "policyParse" -> { row =>
        val asked = policyTexts(row)
        asked.parse.fold(refused, made => if (asked.keptBy(made)) "ok" else "changed")
      },
      "policyCreate" -> { row =>
        val asked = policyValues(row)
        BrowserPolicy
          .create(asked.binding, asked.session, asked.origins, asked.secure, asked.maxAge, asked.redirect)
          .fold(refused, made => if (asked.keptBy(made)) "ok" else "changed")
      },
      // The constructor, as the case-class mirror calls it, refuses what `create` refuses.
      "policyConstruct" -> { row =>
        val asked = policyValues(row)
        built(
          BrowserPolicy.fromProduct(
            (asked.binding, asked.session, asked.origins, asked.secure, asked.maxAge, asked.redirect)
          )
        )(made => if (asked.keptBy(made)) "same" else "changed")
      },
      // A policy of these origins with secure cookies and the standard names, lifetime and redirect.
      "allowsOrigin" -> { row =>
        val held = BrowserPolicy
          .parse("spoonbill_binding", "spoonbill_session", originTexts(row(0)), true, 3600, Some("/"))
          .fold(errors => sys.error(s"Not a policy: ${row(0)}, $errors"), identity)
        held.allowsOrigin(nullable(row(1))(string)).toString
      },
      "configurationParse" -> { row =>
        val (realm, cookieNamespace) = (nullable(row(0))(string), nullable(row(1))(string))
        val texts = PolicyTexts(
          nullable(row(3))(string),
          nullable(row(4))(string),
          originTexts(row(2)),
          boolean(row(5)),
          long(row(6)),
          Some(nullable(row(8))(string))
        )
        val (pending, percent) = (long(row(7)).toInt, long(row(9)).toInt)
        BrowserConfiguration
          .parse(
            realm,
            cookieNamespace,
            texts.origins,
            texts.binding,
            texts.session,
            texts.secure,
            texts.maxAge,
            pending,
            texts.redirect.get,
            percent
          )
          .fold(
            refused,
            made =>
              if (
                made.scope.realm == realm && made.scope.cookieNamespace == cookieNamespace &&
                texts.keptBy(made.policy) && made.maxPendingOperations == pending &&
                made.capacityWarningPercent == percent
              ) "ok"
              else "changed"
          )
      },
      "configurationCreate" -> { row =>
        val (asked, held) = (nullable(row(0))(scope), nullable(row(1))(policy))
        val (pending, percent) = (long(row(2)).toInt, long(row(3)).toInt)
        BrowserConfiguration
          .create(asked, held, pending, percent)
          .fold(
            refused,
            made =>
              if (
                made.scope == asked && made.policy == held && made.maxPendingOperations == pending &&
                made.capacityWarningPercent == percent
              ) "ok"
              else "changed"
          )
      },
      "configurationConstruct" -> { row =>
        val (asked, held) = (nullable(row(0))(scope), nullable(row(1))(policy))
        val (pending, percent) = (long(row(2)).toInt, long(row(3)).toInt)
        built(BrowserConfiguration.fromProduct((asked, held, pending, percent)))(made =>
          if (
            made.scope == asked && made.policy == held && made.maxPendingOperations == pending &&
            made.capacityWarningPercent == percent
          ) "same"
          else "changed"
        )
      }
    )
  )
}
