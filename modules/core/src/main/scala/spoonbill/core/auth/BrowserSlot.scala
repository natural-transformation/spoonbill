package spoonbill.core.auth

import java.time.Instant
import java.util.UUID
import spoonbill.core.security.Deadlines

/** Why a slot refused a transition. */
enum BrowserSlotError {

  /**
   * The slot is not in the state that the caller decided on: another
   * generation, another current session, or a replacement pending.
   */
  case Denied

  /** The replacement's fixed pending-completion deadline has passed. */
  case Expired

  /**
   * The generation is `Long.MaxValue`. Advancing it would wrap and revive old
   * fences, so the slot refuses every transition that needs a next generation.
   */
  case Exhausted
}

/**
 * What a slot holds of the replacement that reserved it: the ceremony, the
 * successor's session and the fixed deadline of the handoff. `expiresAt` is
 * the deadline by which the successor must complete its activation, not the
 * successor session's own, longer lifetime. No value of it is missing.
 */
final case class SlotReservation(ceremonyId: CeremonyId, successorSessionId: UUID, expiresAt: Instant) {
  require(SlotReservation.valid(ceremonyId, successorSessionId, expiresAt), "Not a slot reservation")
}

object SlotReservation {

  /**
   * A slot reservation read back from storage: `None` where the constructor
   * throws, so that a provider reports a stored row with a missing value as
   * its own failure.
   */
  def reconstitute(ceremonyId: CeremonyId, successorSessionId: UUID, expiresAt: Instant): Option[SlotReservation] =
    Option.when(valid(ceremonyId, successorSessionId, expiresAt))(
      new SlotReservation(ceremonyId, successorSessionId, expiresAt)
    )

  // The constructor and reconstitute share this rule. A ceremony id checks its own id.
  private def valid(ceremonyId: CeremonyId, successorSessionId: UUID, expiresAt: Instant): Boolean =
    ceremonyId != null && successorSessionId != null && expiresAt != null
}

/**
 * Who holds a slot: nobody, a current session, or a replacement that reserved
 * the slot while its predecessor was current.
 */
enum BrowserSlotState {
  case Anonymous
  case Active(sessionId: UUID)
  case Reserved(predecessor: UUID, reservation: SlotReservation)
}

/**
 * The authoritative slot of one browser binding: its generation, the session
 * that is current at that generation, and the replacement that holds the slot,
 * if any. A slot is found by its binding, so it holds no binding of its own.
 *
 * Every transition that changes the current session advances the generation by
 * one. A decision made at an older generation (a prepared completion, a
 * ceremony, a view's captured identity) is fenced by that, never by time.
 *
 * A reservation is a terminal fence: while it is pending, no ordinary
 * activation and no second reservation succeeds. Only the activation of its
 * exact successor, or a retirement, ends it, and both advance the generation,
 * so a retired reservation never restores its predecessor. Expiry and cleanup
 * deliberately have no operation that clears a reservation and keeps the
 * generation: they retire the slot. The slot holds the successor and the
 * deadline of its reservation, so it activates that successor only, before
 * that deadline, whatever reservation a caller presents.
 *
 * Pure decisions over an authoritative record. A provider must read, decide and
 * write the slot atomically, together with the session, completion and host
 * records that the decision depends on. Calling these methods on two
 * independent copies provides no CAS, persistence, or concurrency guarantee.
 * Host authority and credential checks remain the provider's responsibility.
 */
final case class BrowserSlot private (generation: Long, state: BrowserSlotState) {
  // The JVM constructor and the case-class mirror are public, so they check
  // the same rules as reconstitute.
  locally {
    require(BrowserSlot.valid(generation, state), "Not a browser slot")
  }

  /** The session that is current: the active one, or the predecessor of a pending replacement. */
  def current: Option[UUID] = state match {
    case BrowserSlotState.Anonymous                => None
    case BrowserSlotState.Active(session)          => Some(session)
    case BrowserSlotState.Reserved(predecessor, _) => Some(predecessor)
  }

  /** The pending replacement, if one holds the slot. */
  def reservation: Option[SlotReservation] = state match {
    case BrowserSlotState.Reserved(_, held) => Some(held)
    case _                                  => None
  }

  /** The ceremony of the pending replacement, if one holds the slot. */
  def replacement: Option[CeremonyId] = reservation.map(_.ceremonyId)

  /**
   * Whether `session` is current at `generation`; `None` asks for the anonymous
   * slot. Captured authority (a view's identity, a replacement's predecessor)
   * stays valid only while this holds.
   */
  def holds(generation: Long, session: Option[UUID]): Boolean =
    this.generation == generation && current == session

  /**
   * Ordinary sign-in: the session prepared at generation `expected` becomes
   * current, in place of the current session if there is one. A pending
   * replacement refuses it.
   *
   * The session's completion (its deadline and delivery) is the provider's
   * check, on its own record. So is the replay of an activation that already
   * committed: the session record keeps its active generation, and the provider
   * answers the replay from there without asking the slot.
   */
  def activate(session: UUID, expected: Long): Either[BrowserSlotError, BrowserSlot] =
    if (session == null || reservation.nonEmpty || generation != expected) Left(BrowserSlotError.Denied)
    else advance(BrowserSlotState.Active(session))

  /**
   * Holds the slot for a prepared replacement. The predecessor must still be
   * current at its captured generation, and no other replacement may be
   * pending. The slot keeps the ceremony, the successor and the deadline.
   *
   * The predecessor loses its ordinary authority here, at replacement commit,
   * not at its successor's activation: the provider removes the predecessor's
   * credential in the same atomic update and refuses ordinary use of the
   * binding while a replacement is pending. The generation and the current
   * session stay only so that the pending handoff can match the predecessor it
   * replaces.
   *
   * A reservation is valid by construction: its predecessor has a session and
   * its successor and ceremony ids are present, so an anonymous slot fails
   * `holds` and nothing missing can reach the slot. A missing reservation is
   * denied.
   */
  def reserve(value: BrowserReplacementReservation): Either[BrowserSlotError, BrowserSlot] =
    if (value == null) Left(BrowserSlotError.Denied)
    else {
      val original = value.attempt.predecessor.authority
      if (reservation.nonEmpty || !holds(original.generation, original.sessionId))
        Left(BrowserSlotError.Denied)
      // The successor could never activate at the last generation.
      else if (generation == Long.MaxValue) Left(BrowserSlotError.Exhausted)
      else Right(new BrowserSlot(generation, BrowserSlotState.Reserved(original.sessionId.get, value.slotReservation)))
    }

  /**
   * Activates the successor of the pending reservation, before its deadline,
   * when `value` is the reservation that reserved the slot: the same ceremony,
   * generation, predecessor, successor and deadline. A missing reservation is
   * denied; a missing time is past the deadline.
   */
  def activateReplacement(
    value: BrowserReplacementReservation,
    now: Instant
  ): Either[BrowserSlotError, BrowserSlot] =
    if (value == null) Left(BrowserSlotError.Denied)
    else {
      val original = value.attempt.predecessor.authority
      handOff(original.generation, original.sessionId.get, _ == value.slotReservation, now)
    }

  /**
   * Apply the slot decision to the fields read from a committed replacement
   * row. The provider verifies the successor's credential, session and host
   * in the same transaction. The slot independently fences the ceremony,
   * captured generation, predecessor and successor, and reads the deadline
   * from its own reservation.
   *
   * Public, so that a provider outside this repository can activate from a
   * stored session row without rebuilding the whole reservation: the slot
   * holds everything that it fences.
   */
  def activateReplacement(
    ceremony: CeremonyId,
    expected: Long,
    predecessor: UUID,
    successor: UUID,
    now: Instant
  ): Either[BrowserSlotError, BrowserSlot] =
    handOff(expected, predecessor, held => held.ceremonyId == ceremony && held.successorSessionId == successor, now)

  // A slot that no reservation holds, or one that the caller does not name
  // exactly, is denied before its deadline is read; then the slot's own
  // deadline decides.
  private def handOff(
    expected: Long,
    predecessor: UUID,
    presented: SlotReservation => Boolean,
    now: Instant
  ): Either[BrowserSlotError, BrowserSlot] = state match {
    case BrowserSlotState.Reserved(held, reserved)
        if generation == expected && held == predecessor && presented(reserved) =>
      if (!Deadlines.before(now, reserved.expiresAt)) Left(BrowserSlotError.Expired)
      else advance(BrowserSlotState.Active(reserved.successorSessionId))
    case _ => Left(BrowserSlotError.Denied)
  }

  /**
   * Logout, an expired current session, and an expired pending replacement:
   * nobody is current and nothing is pending at the next generation. Every
   * prepared completion, ceremony and view of the old generation is fenced.
   */
  def retire: Either[BrowserSlotError, BrowserSlot] = advance(BrowserSlotState.Anonymous)

  private def advance(next: BrowserSlotState): Either[BrowserSlotError, BrowserSlot] =
    if (generation == Long.MaxValue) Left(BrowserSlotError.Exhausted)
    else Right(new BrowserSlot(generation + 1L, next))
}

object BrowserSlot {

  /**
   * The slot of a new binding: nobody is current. `floor` is the provider's
   * generation floor, above every generation that a removed slot reached, so a
   * new slot never repeats an old generation.
   */
  def initial(floor: Long): BrowserSlot = new BrowserSlot(floor, BrowserSlotState.Anonymous)

  /**
   * A slot read back from storage. `None` when no sequence of transitions can
   * reach the values: a negative generation, a missing value or identifier, a
   * current session at generation 0 (every activation advances from an
   * anonymous slot), a reservation without a current session, a reservation
   * whose successor is its predecessor, or a reservation at `Long.MaxValue`,
   * which no reservation reaches and which could neither activate nor retire.
   */
  def reconstitute(
    generation: Long,
    current: Option[UUID],
    reservation: Option[SlotReservation]
  ): Option[BrowserSlot] =
    stateOf(current, reservation).filter(valid(generation, _)).map(new BrowserSlot(generation, _))

  // The state that a stored current session and reservation describe. A
  // reservation without a current session describes none.
  private def stateOf(current: Option[UUID], reservation: Option[SlotReservation]): Option[BrowserSlotState] =
    (current, reservation) match {
      case (null, _) | (_, null)           => None
      case (None, None)                    => Some(BrowserSlotState.Anonymous)
      case (Some(session), None)           => Some(BrowserSlotState.Active(session))
      case (Some(predecessor), Some(held)) => Some(BrowserSlotState.Reserved(predecessor, held))
      case (None, Some(_))                 => None
    }

  // A replacement is reserved only for a current predecessor below the last
  // generation, and every transition that clears the current session clears
  // the replacement too.
  private def valid(generation: Long, state: BrowserSlotState): Boolean =
    generation >= 0 && validState(generation, state)

  private def validState(generation: Long, state: BrowserSlotState): Boolean = state match {
    case null                             => false
    case BrowserSlotState.Anonymous       => true
    case BrowserSlotState.Active(session) => session != null && generation > 0
    case BrowserSlotState.Reserved(predecessor, held) =>
      predecessor != null && held != null && held.successorSessionId != predecessor && generation > 0 &&
        generation < Long.MaxValue
  }
}
