package spoonbill.core.auth

import java.time.Instant
import java.util.UUID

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
 * generation: they retire the slot.
 *
 * Pure decisions over an authoritative record. A provider must read, decide and
 * write the slot atomically, together with the session, completion and host
 * records that the decision depends on. Calling these methods on two
 * independent copies provides no CAS, persistence, or concurrency guarantee.
 * Host authority and credential checks remain the provider's responsibility.
 */
final case class BrowserSlot private (
  generation: Long,
  current: Option[UUID],
  replacement: Option[CeremonyId]
) {
  // The JVM constructor and the case-class mirror are public, so they check
  // the same rules as reconstitute.
  locally {
    require(BrowserSlot.valid(generation, current, replacement), "Not a browser slot")
  }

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
    if (session == null || replacement.nonEmpty || generation != expected) Left(BrowserSlotError.Denied)
    else advance(Some(session))

  /**
   * Holds the slot for a prepared replacement. The predecessor must still be
   * current at its captured generation, and no other replacement may be
   * pending. The generation stays: the predecessor keeps its authority until
   * its successor activates.
   */
  def reserve(value: BrowserReplacementReservation): Either[BrowserSlotError, BrowserSlot] = {
    val original = value.attempt.predecessor.authority
    if (replacement.nonEmpty || current.isEmpty || !holds(original.generation, original.sessionId))
      Left(BrowserSlotError.Denied)
    // The successor could never activate at the last generation.
    else if (generation == Long.MaxValue) Left(BrowserSlotError.Exhausted)
    else Right(new BrowserSlot(generation, current, Some(value.attempt.ceremony.id)))
  }

  /**
   * Activates the exact successor of the pending reservation, before its
   * deadline.
   */
  def activateReplacement(
    value: BrowserReplacementReservation,
    now: Instant
  ): Either[BrowserSlotError, BrowserSlot] = {
    val original = value.attempt.predecessor.authority
    if (!now.isBefore(value.expiresAt)) Left(BrowserSlotError.Expired)
    else if (!holds(original.generation, original.sessionId) || !replacement.contains(value.attempt.ceremony.id))
      Left(BrowserSlotError.Denied)
    else advance(Some(value.successor.sessionId))
  }

  /**
   * Logout, an expired current session, and an expired pending replacement:
   * nobody is current and nothing is pending at the next generation. Every
   * prepared completion, ceremony and view of the old generation is fenced.
   */
  def retire: Either[BrowserSlotError, BrowserSlot] = advance(None)

  private def advance(session: Option[UUID]): Either[BrowserSlotError, BrowserSlot] =
    if (generation == Long.MaxValue) Left(BrowserSlotError.Exhausted)
    else Right(new BrowserSlot(generation + 1L, session, None))
}

object BrowserSlot {

  /**
   * The slot of a new binding: nobody is current. `floor` is the provider's
   * generation floor, above every generation that a removed slot reached, so a
   * new slot never repeats an old generation.
   */
  def initial(floor: Long): BrowserSlot = new BrowserSlot(floor, None, None)

  /**
   * A slot read back from storage. `None` when the values cannot be a slot: a
   * negative generation, a missing value, or a replacement without a current
   * session.
   */
  def reconstitute(generation: Long, current: Option[UUID], replacement: Option[CeremonyId]): Option[BrowserSlot] =
    Option.when(valid(generation, current, replacement))(new BrowserSlot(generation, current, replacement))

  // A replacement is reserved only for a current predecessor, and every
  // transition that clears the current session clears the replacement too.
  private def valid(generation: Long, current: Option[UUID], replacement: Option[CeremonyId]): Boolean =
    generation >= 0 && current != null && replacement != null && !current.contains(null) &&
      !replacement.contains(null) && (replacement.isEmpty || current.nonEmpty)
}
