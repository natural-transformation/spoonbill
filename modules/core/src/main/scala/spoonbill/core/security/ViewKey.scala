package spoonbill.core.security

/**
 * The device id of a browser: 1 to 128 ASCII letters, digits or `._~-`. It
 * comes from a cookie, so any request can carry any value; only `fromString`
 * makes it a `DeviceId`. These characters need no escaping in a cookie, a URL
 * path or a file name.
 *
 * A class, not an opaque type over `String`, so that a cast or Java code
 * cannot pass a text that `fromString` refuses. Two device ids are equal when
 * their texts are, and the text of one is its `toString`.
 */
@SerialVersionUID(1L)
final class DeviceId private (val value: String) extends Serializable {
  // Scala's `private` does not reach the JVM: Java code can call this
  // constructor. So it checks the rule that `fromString` answers.
  require(DeviceId.valid(value), "Not a device id")

  override def equals(other: Any): Boolean = other match {
    case that: DeviceId => value == that.value
    case _              => false
  }
  override def hashCode(): Int  = value.hashCode
  override def toString: String = value

  // A state may hold an id and be written with Java serialization, as it could
  // when an id was a `String`. Reading one back does not run the constructor,
  // so the id is built again by `fromString`: a stream with a text that breaks
  // the rule is refused.
  private def readResolve(): AnyRef =
    DeviceId.fromString(value).getOrElse(throw new java.io.InvalidObjectException("Not a device id"))
}

object DeviceId {
  val MaxLength: Int = 128

  def fromString(value: String): Option[DeviceId] = Option.when(valid(value))(new DeviceId(value))

  private def valid(value: String): Boolean = ViewIds.valid(value, MaxLength)
}

/**
 * The session id of a view: 1 to 60 ASCII letters, digits or `._~-`, and
 * never `.` or `..`, which a URL path and a file system read as directories.
 * It comes from a request path, so only `fromString` makes it a `SessionId`.
 * A class for the same reason as `DeviceId`; a session id never equals a
 * device id.
 */
@SerialVersionUID(1L)
final class SessionId private (val value: String) extends Serializable {
  // As in `DeviceId`: Java code can call this constructor.
  require(SessionId.valid(value), "Not a session id")

  override def equals(other: Any): Boolean = other match {
    case that: SessionId => value == that.value
    case _               => false
  }
  override def hashCode(): Int  = value.hashCode
  override def toString: String = value

  // As in `DeviceId`: an id read back from a stream is built again.
  private def readResolve(): AnyRef =
    SessionId.fromString(value).getOrElse(throw new java.io.InvalidObjectException("Not a session id"))
}

object SessionId {
  val MaxLength: Int = 60

  def fromString(value: String): Option[SessionId] = Option.when(valid(value))(new SessionId(value))

  private def valid(value: String): Boolean =
    ViewIds.valid(value, MaxLength) && value != "." && value != ".."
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
 *
 * A class, as the two ids are: a cast or Java code cannot make a key that
 * `parse` refuses. Two keys are equal when their texts are.
 */
@SerialVersionUID(1L)
final class ViewKey private (deviceId: DeviceId, sessionId: SessionId) extends Serializable {
  // Java code can call this constructor too, so it refuses a missing id. The
  // ids are classes that checked their rule when they were made, so neither is
  // read again: every key stays within its bound.
  require(deviceId != null && sessionId != null, "A view key needs a device id and a session id")

  /** The text of the key: `<length of the device id>,<device id><session id>`. */
  val value: String = s"${deviceId.value.length},${deviceId.value}${sessionId.value}"

  override def equals(other: Any): Boolean = other match {
    case that: ViewKey => value == that.value
    case _             => false
  }
  override def hashCode(): Int  = value.hashCode
  override def toString: String = value

  // As in `DeviceId`: a key read back from a stream holds only its text, and
  // is read again by `parse`, which accepts exactly the keys that `apply` builds.
  private def readResolve(): AnyRef =
    ViewKey.parse(value).getOrElse(throw new java.io.InvalidObjectException("Not a view key"))
}

object ViewKey {
  val MaxLength: Int = 3 + 1 + DeviceId.MaxLength + SessionId.MaxLength

  def apply(deviceId: DeviceId, sessionId: SessionId): ViewKey = new ViewKey(deviceId, sessionId)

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
        if key.value == text
      } yield key
    }
}

private object ViewIds {
  def valid(value: String, maxLength: Int): Boolean =
    value != null && value.nonEmpty && value.length <= maxLength && value.forall(allowed)

  private def allowed(c: Char): Boolean =
    (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '.' || c == '_' ||
      c == '~' || c == '-'
}
