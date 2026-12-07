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

  /** An id that its constructor builds from the text of a cell, or a missing one for `null`. */
  private def newDevice(cell: String): DeviceId   = nullable(cell)(text => deviceConstructor.newInstance(string(text)))
  private def newSession(cell: String): SessionId = nullable(cell)(text => sessionConstructor.newInstance(string(text)))

  /** An id or a key of a row of `equals`: its kind, then its text. A text is itself. */
  private def value(kind: String, text: String): Any = kind match {
    case "device"  => DeviceId.fromString(text).get
    case "session" => SessionId.fromString(text).get
    case "key"     => ViewKey.parse(text).get
    case "text"    => text
  }

  val table: ModelTable = ModelTable(
    "view-key",
    Map(
      "deviceId"     -> (row => showFound(DeviceId.fromString(nullable(row(0))(string)))(id => show(id.value))),
      "sessionId"    -> (row => showFound(SessionId.fromString(nullable(row(0))(string)))(id => show(id.value))),
      // The constructor with the text of the cell, `null` too, as Java code passes it.
      "newDeviceId"  -> (row => built(deviceConstructor.newInstance(nullable(row(0))(string)))(id => show(id.value))),
      "newSessionId" -> (row => built(sessionConstructor.newInstance(nullable(row(0))(string)))(id => show(id.value))),
      // Each id is built from its text by its constructor, a missing text is a missing id, and
      // `apply` builds the key from the two: what a caller can make from texts.
      "apply"      -> (row => built(ViewKey(newDevice(row(0)), newSession(row(1))))(key => show(key.value))),
      "newViewKey" -> (row => built(keyConstructor.newInstance(newDevice(row(0)), newSession(row(1))))(key => show(key.value))),
      // Equal values have equal hash codes, or the answer is neither `true` nor `false`.
      "equals" -> { row =>
        val left  = value(row(0), string(row(1)))
        val right = value(row(2), string(row(3)))
        val equal = left == right
        if (equal && left.hashCode != right.hashCode) "hash differs" else equal.toString
      },
      "parse" -> (row => showFound(ViewKey.parse(nullable(row(0))(string)))(key => show(key.value))),
      // The width of a stored view id. `parse` does not depend on it alone.
      "maxLength" -> (_ => ViewKey.MaxLength.toString)
    )
  )
}
