package spoonbill.core.formal

import Codec.*
import spoonbill.core.security.{DeviceId, SessionId, ViewKey}

/** `DeviceId`, `SessionId` and `ViewKey` against `ViewKey.lean`. */
private[formal] object ViewKeyModel {
  private def show(value: String): String = showString(value)

  // Scala's `private` does not reach the JVM: this is how Java code calls the constructors.
  private val deviceConstructor  = classOf[DeviceId].getDeclaredConstructor(classOf[String])
  private val sessionConstructor = classOf[SessionId].getDeclaredConstructor(classOf[String])
  private val keyConstructor     = classOf[ViewKey].getDeclaredConstructor(classOf[DeviceId], classOf[SessionId])

  /** An id that its constructor builds from a decoded text, or a missing one for `null`. */
  private def newDevice(text: String): DeviceId   = if (text == null) null else deviceConstructor.newInstance(text)
  private def newSession(text: String): SessionId = if (text == null) null else sessionConstructor.newInstance(text)

  /** Equal values must also have equal hashes, or a map keyed by them loses its entries. */
  private def showSame[A](pair: Option[(A, A)]): String =
    pair.fold("err:none") { (first, second) =>
      if (first != second) "ok:false"
      else if (first.hashCode == second.hashCode) "ok:true"
      else "ok:equal, with another hash"
    }

  /** The argument of `equals` that a cell names: `value:` and a text, `null`, the own text, or another kind. */
  private def argument(cell: String, own: String, value: String => Any, otherKind: Any): Any = cell match {
    case s"value:$text" => value(string(text))
    case "null"         => null
    case "text"         => own
    case "otherKind"    => otherKind
  }

  val table: ModelTable = ModelTable(
    "view-key",
    Map(
      "deviceId"  -> (row => showFound(DeviceId.fromString(nullable(row(0))(string)))(id => show(id.value))),
      "sessionId" -> (row => showFound(SessionId.fromString(nullable(row(0))(string)))(id => show(id.value))),
      // The constructor with the text of the cell, `null` too, as Java code passes it.
      "newDeviceId" -> { row =>
        val text = nullable(row(0))(string)
        built(deviceConstructor.newInstance(text))(id => show(id.value))
      },
      "newSessionId" -> { row =>
        val text = nullable(row(0))(string)
        built(sessionConstructor.newInstance(text))(id => show(id.value))
      },
      // Each id is built from its text by its constructor, a missing text is a missing id, and
      // `apply` builds the key from the two: what a caller can make from texts.
      "apply" -> { row =>
        val (device, session) = (nullable(row(0))(string), nullable(row(1))(string))
        built(ViewKey(newDevice(device), newSession(session)))(key => show(key.value))
      },
      "newViewKey" -> { row =>
        val (device, session) = (nullable(row(0))(string), nullable(row(1))(string))
        built(keyConstructor.newInstance(newDevice(device), newSession(session)))(key => show(key.value))
      },
      // `equals` of two ids, or two keys, that their own factories built.
      "deviceIdEquals" -> { row =>
        val (left, right) = (string(row(0)), string(row(1)))
        showSame(for (first <- DeviceId.fromString(left); second <- DeviceId.fromString(right)) yield (first, second))
      },
      "sessionIdEquals" -> { row =>
        val (left, right) = (string(row(0)), string(row(1)))
        showSame(for (first <- SessionId.fromString(left); second <- SessionId.fromString(right)) yield (first, second))
      },
      "viewKeyEquals" -> { row =>
        val (left, right) = (string(row(0)), string(row(1)))
        showSame(for (first <- ViewKey.parse(left); second <- ViewKey.parse(right)) yield (first, second))
      },
      // `equals` called directly, so that `==` does not answer for it.
      "deviceIdEqualsAny" -> { row =>
        val id = DeviceId.fromString("ab").get
        id.equals(argument(row(0), "ab", text => DeviceId.fromString(text).get, SessionId.fromString("ab").get)).toString
      },
      "sessionIdEqualsAny" -> { row =>
        val id = SessionId.fromString("ab").get
        id.equals(argument(row(0), "ab", text => SessionId.fromString(text).get, DeviceId.fromString("ab").get)).toString
      },
      "viewKeyEqualsAny" -> { row =>
        val key = ViewKey.parse("1,ab").get
        key.equals(argument(row(0), "1,ab", text => ViewKey.parse(text).get, DeviceId.fromString("ab").get)).toString
      },
      "parse" -> (row => showFound(ViewKey.parse(nullable(row(0))(string)))(key => show(key.value))),
      // The width of a stored view id. `parse` does not depend on it alone.
      "maxLength" -> (_ => ViewKey.MaxLength.toString)
    )
  )
}
