package spoonbill.core.formal

import Codec.*
import java.util.UUID
import spoonbill.core.security.Identifiers.ConnectionId
import spoonbill.core.sensitive.*

/** `SensitivePresentation` against `SensitivePresentation.lean`. */
private[formal] object SensitivePresentationModel {
  // A region and a purpose are names. The models know them by a number.
  private def region(text: String): RegionId = text match {
    case "null"      => null.asInstanceOf[RegionId]
    case s"u$number" => RegionId.parse(s"region$number").toOption.get
  }

  private def purpose(text: String): Purpose = text match {
    case "null"      => null.asInstanceOf[Purpose]
    case s"u$number" => Purpose.parse(s"purpose$number").toOption.get
  }

  /** A binding is its four ids, comma-separated. Each may be missing. */
  private def binding(text: String): PresentationBinding = {
    val part = cells(text, ',', 4)
    PresentationBinding(
      ConnectionId.fromUuid(nullable(part(0))(uuid)),
      region(part(1)),
      PresentationId.fromUuid(nullable(part(2))(uuid)),
      Audience.fromUuid(nullable(part(3))(uuid))
    )
  }

  /**
   * `u7` only for the name that `region` or `purpose` reads from `u7`. Any
   * other name is written in full, so it equals no name of a model.
   */
  private def showName(kind: String)(name: String): String = {
    val number = name.stripPrefix(kind)
    if (name.startsWith(kind) && number.nonEmpty && number.forall(_.isDigit)) s"u$number"
    else s"name:${showString(name)}"
  }

  // The connection id and the audience offer no accessor: both erase to a UUID.
  private def show(value: PresentationBinding): String =
    Vector(
      showNullable(value.connectionId.asInstanceOf[UUID])(Codec.show),
      showNullable(value.regionId.asInstanceOf[String])(showName("region")),
      showNullable(value.presentationId.asInstanceOf[UUID])(Codec.show),
      showNullable(value.audience.asInstanceOf[UUID])(Codec.show)
    ).mkString(",")

  private def show(phase: PresentationPhase): String = phase match {
    case PresentationPhase.Closed(reason, outcome) => s"Closed:$reason:$outcome"
    case open                                      => open.toString
  }

  private def show(value: SensitivePresentation): String =
    Vector(
      show(value.binding),
      showName("purpose")(value.purpose.value),
      Codec.show(value.issuedAt),
      Codec.show(value.expiresAt),
      show(value.phase)
    ).mkString("|")

  private def accepted[A](result: Either[SensitiveError, A]): A =
    result.fold(error => sys.error(s"The table holds a presentation that the Scala code refuses: $error"), identity)

  /**
   * A presentation in the phase of its token. The class has no factory for a
   * stored value, so the transitions build it, each at the issue time.
   */
  private def presentation(text: String): SensitivePresentation = {
    val part         = cells(text, '|', 5)
    val key          = binding(part(0))
    val issued       = instant(part(2))
    val prepared     = accepted(SensitivePresentation.prepare(key, purpose(part(1)), issued, instant(part(3))))
    def emitted      = accepted(prepared.emitted(key, issued))
    def acknowledged = accepted(emitted.acknowledge(key, issued))
    part(4).split(":", -1).toList match {
      case List("Prepared")            => prepared
      case List("Emitted")             => emitted
      case List("BrowserAcknowledged") => acknowledged
      case List("Closed", reason, outcome) =>
        val sent = DisclosureOutcome.valueOf(outcome) match {
          case DisclosureOutcome.NotSent          => prepared
          case DisclosureOutcome.Uncertain        => emitted
          case DisclosureOutcome.BrowserProcessed => acknowledged
        }
        sent.clear(ClearReason.valueOf(reason))
      case other => sys.error(s"Not a presentation phase: ${part(4)}")
    }
  }

  private def decided(result: Either[SensitiveError, SensitivePresentation]): String = showEither(result)(show)

  /**
   * A phase as the JVM passes it to the constructor: `null`, or a closed phase
   * with `null` for a missing part.
   */
  private def rawPhase(text: String): PresentationPhase = text.split(":", -1).toList match {
    case List("null")                => null
    case List("Prepared")            => PresentationPhase.Prepared
    case List("Emitted")             => PresentationPhase.Emitted
    case List("BrowserAcknowledged") => PresentationPhase.BrowserAcknowledged
    case List("Closed", reason, outcome) =>
      PresentationPhase.Closed(nullable(reason)(ClearReason.valueOf), nullable(outcome)(DisclosureOutcome.valueOf))
    case other => sys.error(s"Not a presentation phase: $text")
  }

  // Scala's `private` does not reach the JVM: this is how Java code calls the constructor.
  private val constructor = classOf[SensitivePresentation].getDeclaredConstructors.head

  val table: ModelTable = ModelTable(
    "sensitive-presentation",
    Map(
      "prepare" -> (row =>
        decided(
          SensitivePresentation.prepare(
            nullable(row(0))(binding),
            purpose(row(1)),
            nullable(row(2))(instant),
            nullable(row(3))(instant)
          )
        )
      ),
      // The constructor refuses what `prepare` refuses, and a phase with a missing part.
      "construct" -> { row =>
        val (key, name)       = (nullable(row(0))(binding), purpose(row(1)))
        val (issued, expires) = (nullable(row(2))(instant), nullable(row(3))(instant))
        val phase             = rawPhase(row(4))
        built(constructor.newInstance(key, name, issued, expires, phase).asInstanceOf[SensitivePresentation])(show)
      },
      "clear" -> { row =>
        val (value, reason) = (presentation(row(0)), nullable(row(1))(ClearReason.valueOf))
        built(value.clear(reason))(show)
      },
      "expire"  -> (row => decided(presentation(row(0)).expire(nullable(row(1))(instant)))),
      "emitted" -> (row => decided(presentation(row(0)).emitted(nullable(row(1))(binding), nullable(row(2))(instant)))),
      "acknowledge" -> (row =>
        decided(presentation(row(0)).acknowledge(nullable(row(1))(binding), nullable(row(2))(instant)))
      )
    )
  )
}
