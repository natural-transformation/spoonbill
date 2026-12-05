package spoonbill.core.formal

import java.time.Instant
import java.util.UUID
import spoonbill.core.security.Sha256Digest

/**
 * The text form of the values in a model table, as `Tables/Codec.lean` writes
 * them.
 */
private[formal] object Codec {
  def long(text: String): Long = text.toLong

  def boolean(text: String): Boolean = text match {
    case "true"  => true
    case "false" => false
  }

  /** A value that may be missing: `null`. */
  def nullable[A <: AnyRef](text: String)(decode: String => A): A =
    if (text == "null") null.asInstanceOf[A] else decode(text)

  /**
   * `u7` is the id that the models call `Uuid 7`. Both halves of the id depend
   * on the number, so an id that lost one half equals no id of a model.
   */
  def uuid(text: String): UUID = text match {
    case s"u$number" => new UUID(~number.toLong, number.toLong)
  }

  /** `t7` is the instant 7 nanoseconds after the epoch, as in the models. */
  def instant(text: String): Instant = text match {
    case s"t$number" => Instant.ofEpochSecond(0L, number.toLong)
  }

  // The models know a digest by a number. Each number stands for one digest here.
  private val digests: Map[Sha256Digest, Int] =
    (0 to 99).map(number => Sha256Digest.ofUtf8(s"digest $number") -> number).toMap

  /** `d7` is the digest that the models call `Digest 7`. */
  def digest(text: String): Sha256Digest = text match {
    case s"d$number" => Sha256Digest.ofUtf8(s"digest ${number.toInt}")
  }

  /**
   * `s7x5` is a string of 5 characters. Strings of one length differ exactly
   * when their numbers differ, as the texts of the models do.
   */
  def text(value: String): String = value match {
    case s"s${number}x$length" =>
      if (length.toInt < number.length && !(length == "0" && number == "0")) sys.error(s"No such text: $value")
      if (length == "0") "" else number.padTo(length.toInt, '_')
  }

  /**
   * A string is `'` and its UTF-16 code units: a printable ASCII character
   * other than `%`, `|` and `~` stands for itself, any other unit is `%` and
   * four hexadecimal digits. So a table can hold an unpaired surrogate, and a
   * string never holds the `|` between two origins or the `~` between the two
   * parts of a scope.
   */
  def string(text: String): String = {
    if (!text.startsWith("'")) sys.error(s"Not a string: $text")
    val units = new StringBuilder
    def decode(rest: String): Unit =
      if (rest.nonEmpty) {
        if (rest.head == '%') {
          units += Integer.parseInt(rest.slice(1, 5), 16).toChar
          decode(rest.drop(5))
        } else {
          units += rest.head
          decode(rest.tail)
        }
      }
    decode(text.tail)
    units.result()
  }

  def showString(value: String): String =
    "'" + value
      .map(unit => if (unit >= 33 && unit <= 126 && !"%|~".contains(unit)) unit.toString else f"%%${unit.toInt}%04x")
      .mkString

  /** A Scala `Option` as the JVM passes it: `null`, `-`, `+null` or `+x`. */
  def rawOption[A <: AnyRef](text: String)(decode: String => A): Option[A] = text match {
    case "null"     => null
    case "-"        => None
    case s"+$value" => Some(nullable(value)(decode))
  }

  /**
   * `u7` only for the id that `uuid` reads from `u7`. Any other id is written
   * in full, so it equals no id of a model.
   */
  def show(id: UUID): String = {
    val short = s"u${id.getLeastSignificantBits}"
    if (uuid(short) == id) short else s"uuid:$id"
  }

  def show(time: Instant): String =
    s"t${Math.addExact(Math.multiplyExact(time.getEpochSecond, 1000000000L), time.getNano.toLong)}"

  def show(value: Sha256Digest): String = s"d${digests(value)}"

  /**
   * `s7x5` only for the string that `text` reads from `s7x5`. Any other string
   * is written in full, so it equals no text of a model.
   */
  def showText(value: String): String = {
    val short = s"s${if (value.isEmpty) "0" else value.takeWhile(_.isDigit)}x${value.length}"
    if (scala.util.Try(text(short)).toOption.contains(value)) short else showString(value)
  }

  def showNullable[A <: AnyRef](value: A)(show: A => String): String = if (value == null) "null" else show(value)

  def showOption[A](value: Option[A])(show: A => String): String = value.fold("-")(present => "+" + show(present))

  /** A Scala `Option` that may be missing or hold a missing value. */
  def showRawOption[A <: AnyRef](value: Option[A])(show: A => String): String =
    if (value == null) "null" else value.fold("-")(present => "+" + showNullable(present)(show))

  /** `ok:` and the value, or `err:` and the refusal. */
  def showEither[E, A](value: Either[E, A])(show: A => String): String =
    value.fold(error => s"err:$error", result => s"ok:${show(result)}")

  /**
   * What a factory with a checking constructor built: `ok:` and the value, or
   * `throws` when the constructor refused its values with
   * `IllegalArgumentException`. Decode the arguments before this call: the
   * block must hold the Scala code under test and nothing else. The value is
   * written down after the block has ended, so an exception of `show` is not
   * read as a refusal of the constructor.
   *
   * A constructor that is called by reflection, as Java code can call a
   * constructor that Scala marks private, wraps its exception once.
   */
  def built[A](construct: => A)(show: A => String): String = {
    val made =
      try Some(construct)
      catch {
        case _: IllegalArgumentException => None
        case wrapped: java.lang.reflect.InvocationTargetException
            if wrapped.getCause.isInstanceOf[IllegalArgumentException] =>
          None
      }
    made.fold("throws")(value => s"ok:${show(value)}")
  }

  /**
   * What a factory with an `Option` result returned: `none`, or `some:` and the
   * value.
   */
  def showFound[A](value: Option[A])(show: A => String): String =
    value.fold("none")(found => s"some:${show(found)}")

  /**
   * The cells of a value that is written with one separator. It must have
   * exactly `count` of them.
   */
  def cells(text: String, separator: Char, count: Int): Vector[String] = {
    val parts = text.split(java.util.regex.Pattern.quote(separator.toString), -1).toVector
    if (parts.size != count) sys.error(s"Expected $count cells separated by '$separator': $text")
    parts
  }
}
