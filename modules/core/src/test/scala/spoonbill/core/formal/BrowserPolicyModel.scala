package spoonbill.core.formal

import Codec.*
import spoonbill.core.auth.*
import spoonbill.core.sensitive.{Purpose, RegionId}

/**
 * The name, token, origin, path and scope rules against `BrowserPolicy.lean`.
 * `BrowserConfigurationModel` checks the policy and the configuration.
 */
private[formal] object BrowserPolicyModel {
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

  // Scala's `private` does not reach the JVM: this is how Java code calls the constructors.
  private val cookieConstructor = classOf[CookieName].getDeclaredConstructor(classOf[String])
  private val pathConstructor   = classOf[OriginRelativePath].getDeclaredConstructor(classOf[String])

  /** Whether two values are equal, with equal hashes; or why one text is no value. */
  private def showSame[E, A](pair: Either[E, (A, A)]): String =
    pair.fold(
      error => s"err:$error",
      (first, second) =>
        if (first != second) "ok:false"
        else if (first.hashCode == second.hashCode) "ok:true"
        else "ok:equal, with another hash"
    )

  /** The argument of `equals` that a cell names: `value:` and a text, `null`, or the own text. */
  private def argument(cell: String, own: String, value: String => Any): Any = cell match {
    case s"value:$text" => value(string(text))
    case "null"         => null
    case "text"         => own
  }

  private def showScope(scope: BrowserProviderScope): String =
    s"${showString(scope.realm)}~${showString(scope.cookieNamespace)}"

  // Scala's `private` does not reach the JVM: this is how Java code calls the constructors.
  private val regionConstructor  = classOf[RegionId].getDeclaredConstructor(classOf[String])
  private val purposeConstructor = classOf[Purpose].getDeclaredConstructor(classOf[String])

  val table: ModelTable = ModelTable(
    "browser-policy",
    Map(
      "token" -> (row => BrowserPolicy.validToken(nullable(row(0))(string)).toString),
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
      "cookieName" -> (row =>
        CookieName.parse(nullable(row(0))(string)).fold(error => s"err:$error", name => s"ok:${showString(name.value)}")
      ),
      // The constructor, as Java code can call it: the name, or `throws`.
      "constructCookieName" -> { row =>
        val text = nullable(row(0))(string)
        built(cookieConstructor.newInstance(Array[AnyRef](text)*).asInstanceOf[CookieName])(made =>
          showString(made.value)
        )
      },
      "path" -> (row =>
        OriginRelativePath
          .parse(nullable(row(0))(string))
          .fold(error => s"err:$error", path => s"ok:${showString(path.value)}")
      ),
      "constructPath" -> { row =>
        val text = nullable(row(0))(string)
        built(pathConstructor.newInstance(Array[AnyRef](text)*).asInstanceOf[OriginRelativePath])(made =>
          showString(made.value)
        )
      },
      // `equals` of two cookie names, and of two paths, that `parse` built. Equal values must also
      // have equal hashes, or a map keyed by them loses its entries.
      "cookieNameEquals" -> { row =>
        val (left, right) = (string(row(0)), string(row(1)))
        showSame(for (first <- CookieName.parse(left); second <- CookieName.parse(right)) yield (first, second))
      },
      "pathEquals" -> { row =>
        val (left, right) = (string(row(0)), string(row(1)))
        showSame(
          for (first <- OriginRelativePath.parse(left); second <- OriginRelativePath.parse(right))
            yield (first, second)
        )
      },
      // `equals` called directly, so that `==` does not answer for it: a value of its kind, a missing
      // reference, or its own text.
      "cookieNameEqualsAny" -> { row =>
        val name = CookieName.parse("ab").toOption.get
        name.equals(argument(row(0), "ab", text => CookieName.parse(text).toOption.get)).toString
      },
      "pathEqualsAny" -> { row =>
        val path = OriginRelativePath.parse("/ab").toOption.get
        path.equals(argument(row(0), "/ab", text => OriginRelativePath.parse(text).toOption.get)).toString
      },
      "scope" -> { row =>
        val (realm, cookieNamespace) = (nullable(row(0))(string), nullable(row(1))(string))
        BrowserProviderScope
          .parse(realm, cookieNamespace)
          .fold(error => s"err:$error", scope => s"ok:${showScope(scope)}")
      },
      // The constructor is public: the scope, or `throws`.
      "constructScope" -> { row =>
        val (realm, cookieNamespace) = (nullable(row(0))(string), nullable(row(1))(string))
        built(new BrowserProviderScope(realm, cookieNamespace))(showScope)
      }
    )
  )
}
