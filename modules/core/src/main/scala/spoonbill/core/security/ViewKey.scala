package spoonbill.core.security

/**
 * The device id of a browser: 1 to 128 ASCII letters, digits or `._~-`. It
 * comes from a cookie, so any request can carry any value; only `fromString`
 * makes it a `DeviceId`. These characters need no escaping in a cookie, a URL
 * path or a file name.
 */
opaque type DeviceId = String

object DeviceId {
  val MaxLength: Int = 128

  def fromString(value: String): Option[DeviceId] = Option.when(ViewIds.valid(value, MaxLength))(value)

  extension (id: DeviceId) { def value: String = id }
}

/**
 * The session id of a view: 1 to 60 ASCII letters, digits or `._~-`, and
 * never `.` or `..`, which a URL path and a file system read as directories.
 * It comes from a request path, so only `fromString` makes it a `SessionId`.
 */
opaque type SessionId = String

object SessionId {
  val MaxLength: Int = 60

  def fromString(value: String): Option[SessionId] =
    Option.when(ViewIds.valid(value, MaxLength) && value != "." && value != "..")(value)

  extension (id: SessionId) { def value: String = id }
}

/**
 * The key of one view, built only from a device id and a session id:
 * `<length of the device id>,<device id><session id>`. The length says where
 * the device id ends, so no two pairs give the same key (a plain join of
 * `a-b` and `c` would equal the join of `a` and `b-c`). It is at most
 * 3 + 1 + 128 + 60 = 192 characters, the width of the stored view id columns.
 *
 * The key is case-sensitive, as the ids are. No id contains a comma, and
 * unlike a colon a comma is allowed in file names, so a repository may store a
 * state under the key; development mode names its files by a digest of the
 * key instead, since a file system may fold case.
 */
opaque type ViewKey = String

object ViewKey {
  val MaxLength: Int = 3 + 1 + DeviceId.MaxLength + SessionId.MaxLength

  def apply(deviceId: DeviceId, sessionId: SessionId): ViewKey = {
    // The id types erase to String, so Java code reaches this factory with any
    // strings. Checking both ids again keeps every key within its bound and
    // keeps a missing id apart from one named `null`.
    require(
      DeviceId.fromString(deviceId).isDefined && SessionId.fromString(sessionId).isDefined,
      "A view key needs a valid device id and session id"
    )
    s"${deviceId.length},$deviceId$sessionId"
  }

  /**
   * A key read back, such as one that a provider stored. Accepts exactly the
   * keys that `apply` builds, so each view has one stored form: `None` for a
   * length with a sign or a leading zero, a length that does not end the device
   * id, or an id that breaks its rule.
   */
  def parse(value: String): Option[ViewKey] =
    Option(value).filter(_.length <= MaxLength).flatMap { text =>
      val comma = text.indexOf(',')
      for {
        length  <- text.substring(0, math.max(comma, 0)).toIntOption.filter(_ >= 0)
        rest     = text.substring(comma + 1)
        device  <- DeviceId.fromString(rest.take(length))
        session <- SessionId.fromString(rest.drop(length))
        key      = ViewKey(device, session)
        if key == text
      } yield key
    }

  extension (key: ViewKey) { def value: String = key }
}

private object ViewIds {
  def valid(value: String, maxLength: Int): Boolean =
    value != null && value.nonEmpty && value.length <= maxLength && value.forall(allowed)

  private def allowed(c: Char): Boolean =
    (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '.' || c == '_' ||
      c == '~' || c == '-'
}
