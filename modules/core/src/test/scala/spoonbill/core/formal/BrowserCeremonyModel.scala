package spoonbill.core.formal

import Codec.*
import spoonbill.core.auth.*

/** `BrowserCeremonyRecord` against `BrowserCeremony.lean`. */
private[formal] object BrowserCeremonyModel {

  /** `ch:subject:credentialVersion:policyVersion:reference` */
  def challenge(value: String): BrowserChallenge = {
    val part = cells(value, ':', 5)
    if (part(0) != "ch") sys.error(s"Not a challenge: $value")
    BrowserChallenge(text(part(1)), long(part(2)), long(part(3)), text(part(4)))
  }

  private def show(value: BrowserChallenge): String =
    s"ch:${showText(value.subject)}:${value.credentialVersion}:${value.policyVersion}:${showText(value.reference)}"

  private def phase(text: String): BrowserCeremonyPhase = BrowserCeremonyPhase.valueOf(text)

  /**
   * A record is its eight values, separated by `|`. The table holds valid
   * records only.
   */
  def record(value: String): BrowserCeremonyRecord =
    stored(cells(value, '|', 8)).getOrElse(sys.error(s"The table holds a record that reconstitute refuses: $value"))

  private def stored(row: Vector[String]): Option[BrowserCeremonyRecord] =
    BrowserCeremonyRecord.reconstitute(
      nullable(row(0))(BrowserSlotModel.ceremony),
      nullable(row(1))(uuid),
      nullable(row(2))(digest),
      long(row(3)),
      nullable(row(4))(text),
      nullable(row(5))(instant),
      rawOption(row(6))(challenge),
      nullable(row(7))(phase)
    )

  def show(value: BrowserCeremonyRecord): String =
    Vector(
      BrowserSlotModel.show(value.id),
      Codec.show(value.completionId),
      Codec.show(value.bindingKey),
      value.generation.toString,
      showText(value.purpose),
      Codec.show(value.expiresAt),
      showOption(value.challenge)(show),
      value.phase.toString
    ).mkString("|")

  private def decided(result: Either[BrowserCeremonyError, BrowserCeremonyRecord]): String =
    showEither(result)(show)

  val table: ModelTable = ModelTable(
    "browser-ceremony",
    Map(
      "begin" -> { row =>
        val id         = nullable(row(0))(BrowserSlotModel.ceremony)
        val completion = nullable(row(1))(uuid)
        val binding    = nullable(row(2))(digest)
        val generation = long(row(3))
        val purpose    = nullable(row(4))(text)
        val expiresAt  = nullable(row(5))(instant)
        built(BrowserCeremonyRecord.begin(id, completion, binding, generation, purpose, expiresAt))(show)
      },
      "reconstitute" -> (row => showFound(stored(row))(show)),
      // The constructor, as the case-class mirror calls it, refuses what `reconstitute` refuses.
      "construct" -> { row =>
        val values = (
          nullable(row(0))(BrowserSlotModel.ceremony),
          nullable(row(1))(uuid),
          nullable(row(2))(digest),
          long(row(3)),
          nullable(row(4))(text),
          nullable(row(5))(instant),
          rawOption(row(6))(challenge),
          nullable(row(7))(phase)
        )
        built(BrowserCeremonyRecord.fromProduct(values))(show)
      },
      "admit"      -> (row => decided(record(row(0)).admit)),
      "committed"  -> (row => decided(record(row(0)).committed)),
      "reconciled" -> (row => show(record(row(0)).reconciled)),
      "bind"       -> (row => decided(record(row(0)).bind(nullable(row(1))(challenge)))),
      "validate" -> (row =>
        showEither(
          record(row(0)).validate(
            nullable(row(1))(digest),
            long(row(2)),
            nullable(row(3))(text),
            nullable(row(4))(instant)
          )
        )(_ => "valid")
      )
    )
  )
}
