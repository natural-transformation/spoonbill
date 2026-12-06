package spoonbill.core.auth

import java.time.Instant
import java.util.UUID
import spoonbill.core.security.{Deadlines, Sha256Digest, ViewFence}

/**
 * Captured before proof verification. Pure data, never an authorization
 * capability.
 */
final case class BrowserReplacementPredecessor(
  scope: BrowserProviderScope,
  authority: BrowserAuthorityStamp,
  credentialHash: Sha256Digest,
  viewFence: ViewFence
) {
  private[auth] def validAt(now: Instant): Boolean =
    complete && authority.host.exists(host => Deadlines.before(now, host.expiresAt))

  // Everything that validAt checks except the clock. An opaque id cannot be
  // compared with null; its UUID can. A fence checks its own fields.
  private[auth] def complete: Boolean =
    scope != null && scope.valid && viewFence != null && credentialHash != null && authority != null &&
      authority.bindingKey != null &&
      authority.generation >= 0 && authority.sessionId != null && authority.sessionId.exists(_ != null) &&
      authority.host != null && authority.host.exists(host =>
        host != null && host.subject != null && host.subject.nonEmpty && host.subject.length <= 256 &&
          host.securityVersion >= 0 && host.policyVersion >= 0 && host.expiresAt != null
      )
}

final case class BrowserReplacementSuccessor(
  sessionId: UUID,
  credentialHash: Sha256Digest,
  principal: HostPrincipalStamp,
  expiresAt: Instant
)

/**
 * Distinct transition input: an ordinary ceremony alone cannot prepare a
 * replacement. This decision checks captured facts and successor validity;
 * providers must revalidate captured authority against current host/browser
 * state in their serialized transaction and enforce current ownership/slot
 * fences before publication. Those checks cannot be established by comparing a
 * capture with itself here. The host verifies challenge.credentialVersion
 * against its own pre-transition credential version, which need not equal
 * HostPrincipalStamp.securityVersion. A successful pure decision does not
 * establish settlement or issue authority. A missing ceremony, successor or
 * deadline is denied, and so is a missing time, which cannot show that the
 * predecessor's principal is still live.
 */
final case class BrowserReplacementAttempt(
  ceremony: BrowserCeremonyRecord,
  predecessor: BrowserReplacementPredecessor
) {
  def prepare(
    successor: BrowserReplacementSuccessor,
    predecessorAuthorizedAfterMutation: Boolean,
    expiresAt: Instant,
    now: Instant
  ): Either[BrowserCeremonyError, BrowserReplacementReservation] =
    if (ceremony != null && ceremony.phase != BrowserCeremonyPhase.Admitted) Left(BrowserCeremonyError.Used)
    else if (
      expiresAt == null || !BrowserReplacementAttempt.consistent(ceremony, predecessor, successor) ||
      !predecessor.validAt(now) || predecessorAuthorizedAfterMutation
    ) Left(BrowserCeremonyError.Denied)
    else if (
      !Deadlines.before(now, ceremony.expiresAt) || !Deadlines.before(now, successor.expiresAt) ||
      !Deadlines.before(now, expiresAt) || expiresAt.isAfter(ceremony.expiresAt) ||
      expiresAt.isAfter(successor.expiresAt)
    ) Left(BrowserCeremonyError.Expired)
    else
      ceremony.committed.map(committed =>
        BrowserReplacementReservation(copy(ceremony = committed), successor, expiresAt)
      )
}

object BrowserReplacementAttempt {

  /**
   * The facts that `prepare` checks and the clock does not change: the captured
   * predecessor is complete, the ceremony was begun for its binding and
   * generation, a challenge names the predecessor's subject and policy, and the
   * successor is another session of the same subject, with a new credential, no
   * weaker versions, and no later expiry than its principal.
   */
  private[auth] def consistent(
    ceremony: BrowserCeremonyRecord,
    predecessor: BrowserReplacementPredecessor,
    successor: BrowserReplacementSuccessor
  ): Boolean =
    ceremony != null && predecessor != null && predecessor.complete && successor != null && {
      val captured = predecessor.authority
      ceremony.bindingKey == captured.bindingKey && ceremony.generation == captured.generation &&
      captured.host.exists { host =>
        ceremony.challenge.forall(challenge =>
          challenge.subject == host.subject && challenge.policyVersion == host.policyVersion
        ) && successor.sessionId != null && successor.principal != null &&
        successor.principal.subject == host.subject && !captured.sessionId.contains(successor.sessionId) &&
        successor.credentialHash != null && successor.credentialHash != predecessor.credentialHash &&
        successor.principal.securityVersion >= host.securityVersion &&
        successor.principal.policyVersion >= host.policyVersion && successor.expiresAt != null &&
        successor.principal.expiresAt != null && !successor.expiresAt.isAfter(successor.principal.expiresAt)
      }
    }
}

enum BrowserReplacementAvailability {
  case DeliveryAvailable, ActivationAvailable, Unavailable

  /** The presented successor already owns the slot. Recovery needs no pending handoff. */
  case AlreadyActive
}

/**
 * Committed linkage is retained independently of short-lived delivery material.
 * expiresAt is the fixed pending-completion deadline for both delivery and
 * activation. Removing material or exhausting delivery attempts does not
 * shorten or extend that deadline for a successor credential already held.
 * Providers may persist this only with the atomic host/browser mutation and may
 * expose its outcome only after acknowledged settlement or authoritative
 * recovery.
 */
final case class BrowserReplacementReservation private[auth] (
  attempt: BrowserReplacementAttempt,
  successor: BrowserReplacementSuccessor,
  expiresAt: Instant
) {
  // The JVM constructor and the case-class mirror are public, so they check
  // the same rules as reconstitute.
  locally {
    require(BrowserReplacementReservation.valid(attempt, successor, expiresAt), "Not a replacement reservation")
  }

  /** What a slot keeps of this reservation: its ceremony, its successor's session and its deadline. */
  def slotReservation: SlotReservation = SlotReservation(attempt.ceremony.id, successor.sessionId, expiresAt)

  /**
   * No ordinary authority is returned. A provider must check these observations
   * against authoritative storage atomically. Supply the current host stamp
   * only for the unrevoked successor session whose activation state matches
   * the slot. A pending handoff is bounded by the delivery deadline. After
   * activation the held cookie is bounded by session and host expiry.
   * Missing/known predecessor credentials may recover delivery; an
   * unrelated supplied credential must never fall back to that path. A
   * committed reservation can report availability only; it cannot establish
   * that an attempt did not commit. A missing observation or a missing
   * credential option is denied; a missing time is past every deadline, so the
   * attempt is unavailable.
   */
  def recover(
    scope: BrowserProviderScope,
    bindingKey: Sha256Digest,
    slot: BrowserSlot,
    currentSuccessor: Option[HostPrincipalStamp],
    suppliedCredentialHash: Option[Sha256Digest],
    materialAvailable: Boolean,
    deliveriesRemaining: Int,
    now: Instant
  ): Either[BrowserCeremonyError, BrowserReplacementAvailability] = {
    val predecessor = attempt.predecessor
    val captured    = predecessor.authority
    val knownCredential = suppliedCredentialHash != null && suppliedCredentialHash.forall(hash =>
      hash != null && (hash == predecessor.credentialHash || hash == successor.credentialHash)
    )
    val observed = slot != null && currentSuccessor != null
    if (scope != predecessor.scope || bindingKey != captured.bindingKey || !knownCredential || !observed)
      Left(BrowserCeremonyError.Denied)
    else {
      val liveSuccessor = currentSuccessor.contains(successor.principal) &&
        Deadlines.before(now, successor.expiresAt) && Deadlines.before(now, successor.principal.expiresAt)
      val holdsCookie = suppliedCredentialHash.contains(successor.credentialHash)
      // The successor is current one generation on, and nothing is pending. A slot's generation
      // is never negative, so at the last captured generation the sum wraps to a value that no
      // slot holds: no reservation there is active.
      val active = slot.generation == captured.generation + 1 &&
        slot.state == BrowserSlotState.Active(successor.sessionId)
      // This reservation holds its predecessor's slot, before its deadline.
      val pending = slot.generation == captured.generation &&
        slot.state == BrowserSlotState.Reserved(captured.sessionId.get, slotReservation) &&
        Deadlines.before(now, expiresAt)
      val availability =
        if (!liveSuccessor) BrowserReplacementAvailability.Unavailable
        else if (active && holdsCookie) BrowserReplacementAvailability.AlreadyActive
        else if (!pending) BrowserReplacementAvailability.Unavailable
        else if (holdsCookie) BrowserReplacementAvailability.ActivationAvailable
        else if (materialAvailable && deliveriesRemaining > 0)
          BrowserReplacementAvailability.DeliveryAvailable
        else BrowserReplacementAvailability.Unavailable
      Right(availability)
    }
  }
}

object BrowserReplacementReservation {

  /**
   * A reservation read back from storage. `None` unless `prepare` could have
   * built it: a committed ceremony, the facts that `prepare` checks apart from
   * the clock, and a deadline no later than the ceremony's and the successor's.
   * The clock is not checked: a stored reservation may have expired since,
   * which its decisions report.
   */
  def reconstitute(
    attempt: BrowserReplacementAttempt,
    successor: BrowserReplacementSuccessor,
    expiresAt: Instant
  ): Option[BrowserReplacementReservation] =
    Option.when(valid(attempt, successor, expiresAt))(new BrowserReplacementReservation(attempt, successor, expiresAt))

  private def valid(
    attempt: BrowserReplacementAttempt,
    successor: BrowserReplacementSuccessor,
    expiresAt: Instant
  ): Boolean =
    attempt != null && expiresAt != null && attempt.ceremony != null &&
      attempt.ceremony.phase == BrowserCeremonyPhase.Committed &&
      BrowserReplacementAttempt.consistent(attempt.ceremony, attempt.predecessor, successor) &&
      !expiresAt.isAfter(attempt.ceremony.expiresAt) && !expiresAt.isAfter(successor.expiresAt)
}
