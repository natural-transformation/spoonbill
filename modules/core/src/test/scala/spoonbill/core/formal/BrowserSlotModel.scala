package spoonbill.core.formal

import Codec.*
import spoonbill.core.auth.*

/** `BrowserSlot` against `BrowserSlot.lean`. */
private[formal] object BrowserSlotModel {

  /**
   * `cu7` is the ceremony id of `u7`. A present ceremony id always has its id:
   * the rows of `ceremonyId` show that its constructor refuses a missing one.
   */
  def ceremony(text: String): CeremonyId = text match {
    case s"c$value" => CeremonyId(uuid(value))
  }

  def show(id: CeremonyId): String = s"c${Codec.show(id.value)}"

  /** A slot reservation is written `ceremony:successor:deadline`. */
  def reservation(text: String): SlotReservation = {
    val part = cells(text, ':', 3)
    SlotReservation(ceremony(part(0)), uuid(part(1)), instant(part(2)))
  }

  def show(held: SlotReservation): String =
    s"${show(held.ceremonyId)}:${Codec.show(held.successorSessionId)}:${Codec.show(held.expiresAt)}"

  /**
   * A slot is written `generation/current/reservation`. The table holds valid
   * slots only.
   */
  def slot(text: String): BrowserSlot = {
    val part = cells(text, '/', 3)
    BrowserSlot
      .reconstitute(long(part(0)), rawOption(part(1))(uuid), rawOption(part(2))(reservation))
      .getOrElse(sys.error(s"The table holds a slot that reconstitute refuses: $text"))
  }

  // The slot is read through `current` and `reservation`, the members that a provider stores.
  def show(slot: BrowserSlot): String =
    s"${slot.generation}/${showOption(slot.current)(Codec.show)}/${showOption(slot.reservation)(show)}"

  /** A state as the constructor receives it: its kind, a session and a reservation, each may be `null`. */
  private def state(kind: String, session: String, held: String): BrowserSlotState = kind match {
    case "null"      => null
    case "Anonymous" => BrowserSlotState.Anonymous
    case "Active"    => BrowserSlotState.Active(nullable(session)(uuid))
    case "Reserved"  => BrowserSlotState.Reserved(nullable(session)(uuid), nullable(held)(reservation))
  }

  private def decision(result: Either[BrowserSlotError, BrowserSlot]): String = showEither(result)(show)

  val table: ModelTable = ModelTable(
    "browser-slot",
    Map(
      "initial" -> { cells =>
        val floor = long(cells(0))
        built(BrowserSlot.initial(floor))(show)
      },
      // A ceremony id from an id that may be missing: by its constructor, and read back from storage.
      "ceremonyId"             -> (cells => built(CeremonyId(nullable(cells(0))(uuid)))(show)),
      "reconstituteCeremonyId" -> (cells => showFound(CeremonyId.reconstitute(nullable(cells(0))(uuid)))(show)),
      "reconstitute" -> (cells =>
        showFound(
          BrowserSlot.reconstitute(long(cells(0)), rawOption(cells(1))(uuid), rawOption(cells(2))(reservation))
        )(show)
      ),
      // The constructor, as the case-class mirror calls it: it refuses a state with a missing part
      // and every value that `reconstitute` refuses.
      "construct" -> { cells =>
        val (generation, held) = (long(cells(0)), state(cells(1), cells(2), cells(3)))
        built(BrowserSlot.fromProduct((generation, held)))(show)
      },
      // A slot reservation from each value, each of them also missing.
      "reconstituteReservation" -> { cells =>
        val (id, next, deadline) = (nullable(cells(0))(ceremony), nullable(cells(1))(uuid), nullable(cells(2))(instant))
        showFound(SlotReservation.reconstitute(id, next, deadline))(show)
      },
      "constructReservation" -> { cells =>
        val (id, next, deadline) = (nullable(cells(0))(ceremony), nullable(cells(1))(uuid), nullable(cells(2))(instant))
        built(SlotReservation(id, next, deadline))(show)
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
            nullable(cells(5))(instant)
          )
        )
      )
    )
  )
}
