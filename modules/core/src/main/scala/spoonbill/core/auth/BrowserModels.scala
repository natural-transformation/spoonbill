package spoonbill.core.auth

import java.time.Instant
import java.util.UUID
import spoonbill.core.security.{Deadlines, Sha256Digest}

/** Decoded lookup metadata, never evidence that a proof was verified. */
final case class CeremonyId(value: UUID)

final case class HostPrincipalStamp(subject: String, securityVersion: Long, policyVersion: Long, expiresAt: Instant)

final case class BrowserAuthorityStamp(
  bindingKey: Sha256Digest,
  generation: Long,
  sessionId: Option[UUID],
  host: Option[HostPrincipalStamp]
) {
  override def toString: String = "BrowserAuthorityStamp(<redacted>)"
}

/** Immutable host-owned principal and the policy identity captured with it. */
final case class HostPrincipal[P](
  value: P,
  subject: String,
  securityVersion: Long,
  policyVersion: Long,
  expiresAt: Instant
) {
  // A missing subject or expiry is refused like a value out of range, with
  // `IllegalArgumentException`, as the other records of the core do.
  require(subject != null && subject.nonEmpty && subject.length <= 256)
  require(expiresAt != null, "Missing principal expiry")
  require(securityVersion >= 0 && policyVersion >= 0)
  def stamp: HostPrincipalStamp = HostPrincipalStamp(subject, securityVersion, policyVersion, expiresAt)
}

/** Host-defined metadata; never the proof or its verifier secret. */
final case class BrowserChallenge(subject: String, credentialVersion: Long, policyVersion: Long, reference: String) {
  // The JVM constructor and the case-class mirror are public, so they check
  // the same rule as reconstitute.
  locally {
    require(BrowserChallenge.valid(subject, credentialVersion, policyVersion, reference), "Not a browser challenge")
  }
}

object BrowserChallenge {

  /**
   * A challenge read back from storage. `None` when a text is missing or a
   * value is out of range, where the constructor throws
   * `IllegalArgumentException`.
   */
  def reconstitute(
    subject: String,
    credentialVersion: Long,
    policyVersion: Long,
    reference: String
  ): Option[BrowserChallenge] =
    Option.when(valid(subject, credentialVersion, policyVersion, reference))(
      new BrowserChallenge(subject, credentialVersion, policyVersion, reference)
    )

  /**
   * The one rule of the constructor and of `reconstitute`: a subject and a
   * reference of 1 to 256 characters, and versions that are not negative.
   */
  private def valid(subject: String, credentialVersion: Long, policyVersion: Long, reference: String): Boolean =
    subject != null && subject.nonEmpty && subject.length <= 256 &&
      reference != null && reference.nonEmpty && reference.length <= 256 &&
      credentialVersion >= 0 && policyVersion >= 0
}

final case class BrowserContinuation(
  id: CeremonyId,
  purpose: String,
  challenge: Option[BrowserChallenge],
  preparationPending: Boolean,
  expiresAt: Instant
)

enum BrowserCeremonyPhase {
  case Begun, Challenged, Admitted, Committed, NotCommitted
}

enum BrowserCeremonyError {
  case Denied, Expired, Used
}

/**
 * Pure decisions only. Providers serialize read/decide/write with their host
 * mutation and preserve negative/replay exclusion. Eligible expired records
 * may be retired only behind permanent issuance and generation fences, after
 * excluding earlier writers. Expiry or absence alone never authorizes replay.
 */
final case class BrowserCeremonyRecord private[auth] (
  id: CeremonyId,
  completionId: UUID,
  bindingKey: Sha256Digest,
  generation: Long,
  purpose: String,
  expiresAt: Instant,
  challenge: Option[BrowserChallenge],
  phase: BrowserCeremonyPhase
) {
  // The JVM constructor and the case-class mirror are public, so they check
  // the same rules as reconstitute.
  locally {
    require(
      BrowserCeremonyRecord.valid(id, completionId, bindingKey, generation, purpose, expiresAt, challenge, phase),
      "Not a browser ceremony record"
    )
  }

  def validate(
    binding: Sha256Digest,
    currentGeneration: Long,
    expectedPurpose: String,
    now: Instant
  ): Either[BrowserCeremonyError, Unit] =
    if (binding != bindingKey || currentGeneration != generation || expectedPurpose != purpose)
      Left(BrowserCeremonyError.Denied)
    else if (!Deadlines.before(now, expiresAt)) Left(BrowserCeremonyError.Expired)
    else Right(())

  def bind(value: BrowserChallenge): Either[BrowserCeremonyError, BrowserCeremonyRecord] =
    if (value == null) Left(BrowserCeremonyError.Denied)
    else if (phase != BrowserCeremonyPhase.Begun || challenge.nonEmpty) Left(BrowserCeremonyError.Used)
    else Right(copy(challenge = Some(value), phase = BrowserCeremonyPhase.Challenged))

  def admit: Either[BrowserCeremonyError, BrowserCeremonyRecord] = phase match {
    case BrowserCeremonyPhase.Begun | BrowserCeremonyPhase.Challenged =>
      Right(copy(phase = BrowserCeremonyPhase.Admitted))
    case _ => Left(BrowserCeremonyError.Used)
  }

  def committed: Either[BrowserCeremonyError, BrowserCeremonyRecord] =
    if (phase != BrowserCeremonyPhase.Admitted) Left(BrowserCeremonyError.Used)
    else Right(copy(phase = BrowserCeremonyPhase.Committed))

  def reconciled: BrowserCeremonyRecord =
    if (phase == BrowserCeremonyPhase.Committed) this else copy(phase = BrowserCeremonyPhase.NotCommitted)
}

object BrowserCeremonyRecord {

  /**
   * A new ceremony: begun, with no challenge yet. Its values come from the
   * provider, so one out of range is a programming error and throws
   * `IllegalArgumentException`.
   */
  def begin(
    id: CeremonyId,
    completionId: UUID,
    bindingKey: Sha256Digest,
    generation: Long,
    purpose: String,
    expiresAt: Instant
  ): BrowserCeremonyRecord =
    new BrowserCeremonyRecord(
      id,
      completionId,
      bindingKey,
      generation,
      purpose,
      expiresAt,
      None,
      BrowserCeremonyPhase.Begun
    )

  /**
   * A record read back from storage. `None` when a value is missing or out of
   * range, or when the phase and the challenge disagree: only binding a
   * challenge moves a begun ceremony to challenged, so a begun record has no
   * challenge and a challenged one has one.
   */
  def reconstitute(
    id: CeremonyId,
    completionId: UUID,
    bindingKey: Sha256Digest,
    generation: Long,
    purpose: String,
    expiresAt: Instant,
    challenge: Option[BrowserChallenge],
    phase: BrowserCeremonyPhase
  ): Option[BrowserCeremonyRecord] =
    Option.when(valid(id, completionId, bindingKey, generation, purpose, expiresAt, challenge, phase))(
      new BrowserCeremonyRecord(id, completionId, bindingKey, generation, purpose, expiresAt, challenge, phase)
    )

  private def valid(
    id: CeremonyId,
    completionId: UUID,
    bindingKey: Sha256Digest,
    generation: Long,
    purpose: String,
    expiresAt: Instant,
    challenge: Option[BrowserChallenge],
    phase: BrowserCeremonyPhase
  ): Boolean =
    id != null && id.value != null && completionId != null && bindingKey != null && generation >= 0 &&
      purpose != null && purpose.nonEmpty && purpose.length <= 96 && expiresAt != null && challenge != null &&
      !challenge.contains(null) && phase != null &&
      (phase != BrowserCeremonyPhase.Begun || challenge.isEmpty) &&
      (phase != BrowserCeremonyPhase.Challenged || challenge.nonEmpty)
}

final case class BrowserPersistenceLimits(
  retainedCeremonies: Int = 32768,
  ceremoniesPerBinding: Int = 16,
  retainedBindings: Int = 32768,
  retainedViews: Int = 131072,
  activeViewsPerBinding: Int = 16,
  deliveryMaterials: Int = 1024,
  maxDeliveries: Int = 3,
  pendingJobs: Int = 256,
  ceremonySeconds: Long = 120,
  deliverySeconds: Long = 60,
  anonymousBindings: Int = 1024,
  retention: BrowserRetentionPolicy = BrowserRetentionPolicy()
) {
  require(
    Vector(
      retainedCeremonies,
      ceremoniesPerBinding,
      retainedBindings,
      retainedViews,
      activeViewsPerBinding,
      deliveryMaterials,
      maxDeliveries,
      pendingJobs,
      anonymousBindings
    ).forall(_ > 0)
  )
  require(ceremonySeconds > 0 && deliverySeconds > 0)
  require(retention != null, "Missing retention policy")
}
