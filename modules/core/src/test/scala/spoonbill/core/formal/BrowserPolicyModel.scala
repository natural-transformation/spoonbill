package spoonbill.core.formal

import Codec.*
import java.net.URI
import scala.util.Try
import spoonbill.core.auth.*
import spoonbill.core.sensitive.{Purpose, RegionId}

/**
 * The browser policy, the configuration, and the name and token rules against
 * `BrowserPolicy.lean`.
 */
private[formal] object BrowserPolicyModel {
  // The models name a rule; the Scala code reports its message.
  private val policyRules = Map(
    "Invalid cookie name"                                                 -> "CookieName",
    "The binding and session cookies must have distinct names"            -> "SameNames",
    "A browser cookie must not reuse the device cookie"                   -> "DeviceCookie",
    "__Host- cookies require Secure"                                      -> "HostPrefix",
    "Invalid cookie lifetime"                                             -> "Lifetime",
    "Browser authentication requires explicit origins"                    -> "NoOrigins",
    "Origins must be exact HTTPS origins, written as a browser sends them; insecure mode is loopback only" -> "Origin",
    "Logout redirect must be an origin-relative path"                     -> "LogoutRedirect"
  )

  private val configurationRules = policyRules ++ Map(
    "Invalid browser provider scope"                       -> "Scope",
    "Pending operation capacity must be positive"          -> "PendingOperations",
    "Capacity warning percentage must be between 1 and 99" -> "WarningPercent"
  )

  /** The names of the broken rules, comma-separated. */
  private def broken(messages: Vector[String], names: Map[String, String]): String =
    messages.map(message => names.getOrElse(message, s"unknown message: $message")).mkString(",")

  private def rules(messages: Vector[String], names: Map[String, String]): String =
    if (messages.isEmpty) "ok" else broken(messages, names)

  /** An accepted origin: its scheme, its host and its port, separated by `~`, as `originParts` writes them. */
  private def showOrigin(origin: BrowserOrigin): String = {
    val scheme = origin.scheme match {
      case OriginScheme.Https => "Https"
      case OriginScheme.Http  => "Http"
    }
    s"$scheme~${showString(origin.host)}~${origin.port.fold("null")(port => showString(port.toString))}"
  }

  // Scala's `private` does not reach the JVM: this is how Java code calls the constructor.
  private val originConstructor = classOf[BrowserOrigin].getDeclaredConstructor(classOf[String])

  /**
   * A set of origins: `null` when it is missing, else `[` and its texts
   * separated by `|`.
   */
  private def origins(text: String): Set[String] = text match {
    case "null"      => null
    case "["         => Set.empty
    case s"[$inside" => inside.split('|').map(origin => nullable(origin)(string)).toSet
  }

  private def scope(text: String): BrowserProviderScope = {
    val part = cells(text, '~', 2)
    BrowserProviderScope(nullable(part(0))(string), nullable(part(1))(string))
  }

  /** The nine settings of a `create` or `construct` row. */
  final private case class Settings(
    scope: BrowserProviderScope,
    bindingName: String,
    sessionName: String,
    origins: Set[String],
    secure: Boolean,
    maxAge: Long,
    redirect: String,
    pending: Int,
    percent: Int
  ) {

    /** Whether a configuration holds exactly these settings. */
    def keptBy(made: BrowserConfiguration): Boolean =
      made.scope == scope && made.allowedOrigins == origins && made.bindingCookieName == bindingName &&
        made.sessionCookieName == sessionName && made.secureCookies == secure && made.cookieMaxAgeSeconds == maxAge &&
        made.maxPendingOperations == pending && made.logoutRedirect == redirect && made.capacityWarningPercent == percent
  }

  private object Settings {
    def apply(row: Vector[String]): Settings =
      Settings(
        nullable(row(0))(scope),
        nullable(row(1))(string),
        nullable(row(2))(string),
        origins(row(3)),
        boolean(row(4)),
        long(row(5)),
        nullable(row(6))(string),
        long(row(7)).toInt,
        long(row(8)).toInt
      )
  }

  // Scala's `private` does not reach the JVM: this is how Java code calls the constructors.
  private val regionConstructor  = classOf[RegionId].getDeclaredConstructor(classOf[String])
  private val purposeConstructor = classOf[Purpose].getDeclaredConstructor(classOf[String])

  val table: ModelTable = ModelTable(
    "browser-policy",
    Map(
      "token" -> (row => BrowserPolicyValidation.token(nullable(row(0))(string)).toString),
      // A region id and a purpose share one rule, so both must answer alike:
      // the name itself, or the same refusal.
      "name" -> { row =>
        val value   = nullable(row(0))(string)
        val region  = RegionId.parse(value).map(_.value)
        val purpose = Purpose.parse(value).map(_.value)
        if (region == purpose) showEither(region)(showString) else s"region $region, purpose $purpose"
      },
      // The two constructors, as Java code can call them: the name, or `throws`.
      "constructName" -> { row =>
        val value   = nullable(row(0))(string)
        val region =
          built(regionConstructor.newInstance(Array[AnyRef](value)*).asInstanceOf[RegionId])(made => showString(made.value))
        val purpose =
          built(purposeConstructor.newInstance(Array[AnyRef](value)*).asInstanceOf[Purpose])(made => showString(made.value))
        if (region == purpose) region else s"region $region, purpose $purpose"
      },
      // `equals` of two names that `parse` returned. Equal names must also have
      // equal hashes, or a map keyed by them loses its entries.
      "sameName" -> { row =>
        val (left, right) = (nullable(row(0))(string), nullable(row(1))(string))
        def same(first: Any, second: Any): String =
          if (first != second) "false"
          else if (first.hashCode == second.hashCode) "true"
          else "equal, with another hash"
        val region  = for (first <- RegionId.parse(left); second <- RegionId.parse(right)) yield same(first, second)
        val purpose = for (first <- Purpose.parse(left); second <- Purpose.parse(right)) yield same(first, second)
        if (region == purpose) showEither(region)(identity) else s"region $region, purpose $purpose"
      },
      // `equals` of the name `ab` of each kind, called directly so that `==` does not answer
      // for it: a name of its kind, a missing reference, its own text, or `ab` of the other kind.
      "equalsAny" -> { row =>
        val (region, purpose) = (RegionId.parse("ab").toOption.get, Purpose.parse("ab").toOption.get)
        def argument(own: String => Any, otherKind: Any): Any = row(0) match {
          case s"name:$text" => own(string(text))
          case "null"        => null
          case "text"        => "ab"
          case "otherKind"   => otherKind
        }
        val ofRegion  = region.equals(argument(text => RegionId.parse(text).toOption.get, purpose)).toString
        val ofPurpose = purpose.equals(argument(text => Purpose.parse(text).toOption.get, region)).toString
        if (ofRegion == ofPurpose) ofRegion else s"region $ofRegion, purpose $ofPurpose"
      },
      "origin" -> (row => showEither(BrowserOrigin.parse(nullable(row(0))(string)))(showOrigin)),
      "constructOrigin" -> { row =>
        val text = nullable(row(0))(string)
        built(originConstructor.newInstance(Array[AnyRef](text)*).asInstanceOf[BrowserOrigin])(showOrigin)
      },
      "allowedWith" -> { row =>
        val (text, secure) = (string(row(0)), boolean(row(1)))
        BrowserOrigin.parse(text).fold(error => s"not an origin: $error", _.allowedWith(secure).toString)
      },
      // `equals` of `https://app.example`, called directly: an origin, a missing reference, or its
      // text. Equal origins must also have equal hashes, or a map keyed by them loses its entries.
      "originEqualsAny" -> { row =>
        val origin = BrowserOrigin.parse("https://app.example").toOption.get
        val argument: Any = row(0) match {
          case s"origin:$text" => BrowserOrigin.parse(string(text)).toOption.get
          case "null"          => null
          case "text"          => "https://app.example"
        }
        if (!origin.equals(argument)) "false"
        else if (origin.hashCode == argument.hashCode) "true"
        else "equal, with another hash"
      },
      "redirect" -> (row =>
        Try(new URI(string(row(0)))).toOption
          .exists(uri => uri.getScheme == null && uri.getRawAuthority == null)
          .toString
      ),
      "errors" -> (row =>
        rules(
          BrowserPolicyValidation.errors(
            nullable(row(0))(string),
            nullable(row(1))(string),
            origins(row(2)),
            boolean(row(3)),
            long(row(4)),
            rawOption(row(5))(string)
          ),
          policyRules
        )
      ),
      // A refusal is `err:` and its rules, also when it names none. A success is
      // `ok` only when the factory returned the settings it was given.
      "create" -> { row =>
        val asked = Settings(row)
        BrowserConfiguration
          .create(
            scope = asked.scope,
            allowedOrigins = asked.origins,
            bindingCookieName = asked.bindingName,
            sessionCookieName = asked.sessionName,
            secureCookies = asked.secure,
            cookieMaxAgeSeconds = asked.maxAge,
            maxPendingOperations = asked.pending,
            logoutRedirect = asked.redirect,
            capacityWarningPercent = asked.percent
          )
          .fold(
            messages => s"err:${broken(messages, configurationRules)}",
            made => if (asked.keptBy(made)) "ok" else "changed"
          )
      },
      // The constructor, as the case-class mirror calls it, refuses what `create` refuses.
      "construct" -> { row =>
        val asked = Settings(row)
        built(
          BrowserConfiguration.fromProduct(
            (
              asked.scope,
              asked.origins,
              asked.bindingName,
              asked.sessionName,
              asked.secure,
              asked.maxAge,
              asked.pending,
              asked.redirect,
              asked.percent
            )
          )
        )(made => if (asked.keptBy(made)) "same" else "changed")
      }
    )
  )
}
