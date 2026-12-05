package spoonbill.core.formal

import Codec.*
import spoonbill.core.auth.*

/** `BrowserSlot` against `BrowserSlot.lean`. */
private[formal] object BrowserSlotModel {

  /** `cu7` is the ceremony id of `u7`; `cnull` has a missing value. */
  def ceremony(text: String): CeremonyId = text match {
    case "cnull"    => CeremonyId(null)
    case s"c$value" => CeremonyId(uuid(value))
  }

  def show(id: CeremonyId): String = s"c${Codec.show(id.value)}"

  /**
   * A slot is written `generation/current/replacement`. The table holds valid
   * slots only.
   */
  def slot(text: String): BrowserSlot = {
    val part = cells(text, '/', 3)
    BrowserSlot
      .reconstitute(long(part(0)), rawOption(part(1))(uuid), rawOption(part(2))(ceremony))
      .getOrElse(sys.error(s"The table holds a slot that reconstitute refuses: $text"))
  }

  def show(slot: BrowserSlot): String =
    s"${slot.generation}/${showOption(slot.current)(Codec.show)}/${showOption(slot.replacement)(show)}"

  private def decision(result: Either[BrowserSlotError, BrowserSlot]): String = showEither(result)(show)

  val table: ModelTable = ModelTable(
    "browser-slot",
    Map(
      "initial" -> { cells =>
        val floor = long(cells(0))
        built(BrowserSlot.initial(floor))(show)
      },
      "reconstitute" -> (cells =>
        showFound(
          BrowserSlot.reconstitute(long(cells(0)), rawOption(cells(1))(uuid), rawOption(cells(2))(ceremony))
        )(show)
      ),
      // The constructor, as the case-class mirror calls it, refuses what `reconstitute` refuses.
      "construct" -> { cells =>
        val (generation, current, replacement) =
          (long(cells(0)), rawOption(cells(1))(uuid), rawOption(cells(2))(ceremony))
        built(BrowserSlot.fromProduct((generation, current, replacement)))(show)
      },
      "retire"   -> (cells => decision(slot(cells(0)).retire)),
      "holds"    -> (cells => slot(cells(0)).holds(long(cells(1)), rawOption(cells(2))(uuid)).toString),
      "activate" -> (cells => decision(slot(cells(0)).activate(nullable(cells(1))(uuid), long(cells(2))))),
      "reserve"  -> (cells => decision(slot(cells(0)).reserve(nullable(cells(1))(Reservations.handoff)))),
      "activateReplacement" -> (cells =>
        decision(
          slot(cells(0)).activateReplacement(nullable(cells(1))(Reservations.handoff), nullable(cells(2))(instant))
        )
      ),
      "activateReplacementFields" -> (cells =>
        decision(
          slot(cells(0)).activateReplacement(
            nullable(cells(1))(ceremony),
            long(cells(2)),
            nullable(cells(3))(uuid),
            nullable(cells(4))(uuid),
            nullable(cells(5))(instant),
            nullable(cells(6))(instant)
          )
        )
      )
    )
  )
}
