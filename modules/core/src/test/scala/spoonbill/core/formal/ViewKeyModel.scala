package spoonbill.core.formal

import Codec.*
import spoonbill.core.security.{DeviceId, SessionId, ViewKey}

/** `DeviceId`, `SessionId` and `ViewKey` against `ViewKey.lean`. */
private[formal] object ViewKeyModel {
  private def show(value: String): String = showString(value)

  val table: ModelTable = ModelTable(
    "view-key",
    Map(
      "deviceId"  -> (row => showFound(DeviceId.fromString(nullable(row(0))(string)))(id => show(id.value))),
      "sessionId" -> (row => showFound(SessionId.fromString(nullable(row(0))(string)))(id => show(id.value))),
      // The id types erase to String, so any text reaches the factory.
      "apply" -> { row =>
        val device  = nullable(row(0))(string).asInstanceOf[DeviceId]
        val session = nullable(row(1))(string).asInstanceOf[SessionId]
        built(ViewKey(device, session))(key => show(key.value))
      },
      "parse" -> (row => showFound(ViewKey.parse(nullable(row(0))(string)))(key => show(key.value))),
      // The width of a stored view id. `parse` does not depend on it alone.
      "maxLength" -> (_ => ViewKey.MaxLength.toString)
    )
  )
}
