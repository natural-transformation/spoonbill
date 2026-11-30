package spoonbill.core.security

import Identifiers.*
import Versions.*
import java.time.Instant

final case class OperationBinding(
  subjectId: SubjectId,
  realmId: RealmId,
  sessionId: AuthSessionId,
  securityGeneration: SecurityGeneration,
  purpose: OperationPurpose,
  resourceScope: ResourceScope
)

enum ReservationPolicy {
  case ReleaseAfterDefiniteFailure, ConsumeOnAttempt
}

/**
 * Trusted input describing a newly issued grant, never caller-supplied state.
 */
final case class GrantDefinition(
  id: OperationAuthorizationId,
  binding: OperationBinding,
  expiresAt: Instant,
  policy: ReservationPolicy
)

/**
 * The recorded outcome of one invocation. Status only: a record that carries
 * it never holds the operation's result or a sensitive disclosure.
 */
enum InvocationStatus {
  case InProgress, Unknown, Committed, NotCommitted
}

enum GrantInvalidation {
  case Expired, Revoked, Burned
}

enum OperationAuthorizationState {
  case Available
  case Reserved(invocationId: InvocationId, invalidated: Option[GrantInvalidation])
  case Unknown(invocationId: InvocationId, invalidated: Option[GrantInvalidation])
  case Committed(invocationId: InvocationId)
  case Invalidated(reason: GrantInvalidation)
}

enum OperationAuthorizationError {
  case BindingMismatch, Expired, Revoked, Burned, CompetingInvocation, NotReserved, AlreadyCommitted
  case ReconciliationRequired

  /** The invocation id is missing, so no invocation can own the grant. */
  case MissingInvocation
}

/**
 * Only Acquired admits new execution. All retry outcomes require status
 * recovery, not replay.
 */
enum ReservationDecision {
  case Acquired, InProgress, Unknown, Committed
}

final case class ReservationResult(authorization: OperationAuthorization, decision: ReservationDecision)

/**
 * Pure reservation/consumption decisions. The host must atomically apply these
 * decisions against the current grant, and coordinate consumption, the domain
 * mutation, and durable invocation deduplication in one transaction or a
 * specified recovery protocol. No method here performs a mutation, verifies a
 * principal, or provides persistence/linearizability. Committed state records
 * status only: it never stores/replays a sensitive operation result. A missing
 * time is past the expiry: it reserves nothing, and a release or
 * reconciliation at a missing time leaves the grant invalidated, never
 * available.
 */
final case class OperationAuthorization private[security] (
  id: OperationAuthorizationId,
  binding: OperationBinding,
  expiresAt: Instant,
  policy: ReservationPolicy,
  state: OperationAuthorizationState
) {
  import OperationAuthorizationState.*
  import spoonbill.core.security.OperationAuthorizationError as Error

  // The JVM constructor and the case-class mirror are public, so they check
  // the same rules as reconstitute.
  locally {
    require(OperationAuthorization.valid(id, binding, expiresAt, policy, state), "Not an operation authorization")
  }

  /**
   * Whether this grant was issued from `definition`: the same id, binding,
   * expiry and policy, whatever its state. A provider that stores the expiry at
   * a lower precision compares with a definition at that precision.
   */
  def matchesDefinition(definition: GrantDefinition): Boolean =
    definition != null && id == definition.id && binding == definition.binding &&
      expiresAt == definition.expiresAt && policy == definition.policy

  def reserve(
    presented: OperationBinding,
    invocationId: InvocationId,
    now: Instant
  ): Either[Error, ReservationResult] =
    if (missing(invocationId)) Left(Error.MissingInvocation)
    else if (binding != presented) Left(Error.BindingMismatch)
    else
      state match {
        case Available =>
          if (!Deadlines.before(now, expiresAt)) Left(Error.Expired)
          else Right(ReservationResult(copy(state = Reserved(invocationId, None)), ReservationDecision.Acquired))
        case Reserved(owner, _)  => retry(owner, invocationId, ReservationDecision.InProgress)
        case Unknown(owner, _)   => retry(owner, invocationId, ReservationDecision.Unknown)
        case Committed(owner)    => retry(owner, invocationId, ReservationDecision.Committed)
        case Invalidated(reason) => Left(invalidationError(reason))
      }

  /**
   * Records an already established commit outcome, including after
   * expiry/revocation. It must not be used to admit a new mutation. Recording
   * late completion is necessary because invalidation cannot undo an in-flight
   * business transaction.
   */
  def commit(invocationId: InvocationId): Either[Error, OperationAuthorization] =
    if (missing(invocationId)) Left(Error.MissingInvocation)
    else
      state match {
        case Reserved(owner, _)  => owned(owner, invocationId).map(_ => copy(state = Committed(owner)))
        case Unknown(owner, _)   => owned(owner, invocationId).map(_ => copy(state = Committed(owner)))
        case Committed(owner)    => owned(owner, invocationId).map(_ => this)
        case Available           => Left(Error.NotReserved)
        case Invalidated(reason) => Left(invalidationError(reason))
      }

  def markUnknown(invocationId: InvocationId): Either[Error, OperationAuthorization] =
    if (missing(invocationId)) Left(Error.MissingInvocation)
    else
      state match {
        case Reserved(owner, invalidated) =>
          owned(owner, invocationId).map(_ => copy(state = Unknown(owner, invalidated)))
        case Unknown(owner, _)   => owned(owner, invocationId).map(_ => this)
        case Committed(_)        => Left(Error.AlreadyCommitted)
        case Available           => Left(Error.NotReserved)
        case Invalidated(reason) => Left(invalidationError(reason))
      }

  /**
   * Caller must prove that no mutation occurred and no outstanding effect can
   * still commit.
   */
  def release(invocationId: InvocationId, now: Instant): Either[Error, OperationAuthorization] =
    if (missing(invocationId)) Left(Error.MissingInvocation)
    else
      state match {
        case Reserved(owner, invalidated) =>
          owned(owner, invocationId).map(_ => afterDefiniteFailure(invalidated, now))
        case Unknown(_, _)       => Left(Error.ReconciliationRequired)
        case Committed(_)        => Left(Error.AlreadyCommitted)
        case Available           => Left(Error.NotReserved)
        case Invalidated(reason) => Left(invalidationError(reason))
      }

  /**
   * Explicit reconciliation evidence is required; elapsed time or cancellation
   * is insufficient.
   */
  def reconcileNotCommitted(invocationId: InvocationId, now: Instant): Either[Error, OperationAuthorization] =
    if (missing(invocationId)) Left(Error.MissingInvocation)
    else
      state match {
        case Unknown(owner, invalidated) =>
          owned(owner, invocationId).map(_ => afterDefiniteFailure(invalidated, now))
        case Reserved(_, _)      => Left(Error.ReconciliationRequired)
        case Committed(_)        => Left(Error.AlreadyCommitted)
        case Available           => Left(Error.NotReserved)
        case Invalidated(reason) => Left(invalidationError(reason))
      }

  /**
   * Retain in-flight identity so a later authoritative commit outcome can be
   * reconciled.
   */
  def revoke: OperationAuthorization = state match {
    case Available                     => copy(state = Invalidated(GrantInvalidation.Revoked))
    case Reserved(owner, _)            => copy(state = Reserved(owner, Some(GrantInvalidation.Revoked)))
    case Unknown(owner, _)             => copy(state = Unknown(owner, Some(GrantInvalidation.Revoked)))
    case Committed(_) | Invalidated(_) => this
  }

  private def afterDefiniteFailure(invalidated: Option[GrantInvalidation], now: Instant): OperationAuthorization = {
    val reason = invalidated
      .orElse(Option.when(!Deadlines.before(now, expiresAt))(GrantInvalidation.Expired))
      .orElse(Option.when(policy == ReservationPolicy.ConsumeOnAttempt)(GrantInvalidation.Burned))
    copy(state = reason.fold[OperationAuthorizationState](Available)(Invalidated.apply))
  }

  private def retry(
    owner: InvocationId,
    invocationId: InvocationId,
    decision: ReservationDecision
  ): Either[Error, ReservationResult] =
    owned(owner, invocationId).map(_ => ReservationResult(this, decision))

  private def owned(owner: InvocationId, invocationId: InvocationId): Either[Error, Unit] =
    if (owner == invocationId) Right(()) else Left(Error.CompetingInvocation)

  // Every transition that takes an invocation id refuses a missing one before
  // any other check, so a caller gets the same answer whatever the state.
  private def missing(invocationId: InvocationId): Boolean = invocationId.toUuid == null

  private def invalidationError(reason: GrantInvalidation): Error = reason match {
    case GrantInvalidation.Expired => Error.Expired
    case GrantInvalidation.Revoked => Error.Revoked
    case GrantInvalidation.Burned  => Error.Burned
  }
}

object OperationAuthorization {
  import OperationAuthorizationState.*

  /**
   * A newly issued grant: available until it expires. Its definition is
   * trusted input, so a missing one or a missing value is a programming error
   * and throws `IllegalArgumentException`.
   */
  def create(definition: GrantDefinition): OperationAuthorization = {
    require(definition != null, "Missing grant definition")
    new OperationAuthorization(definition.id, definition.binding, definition.expiresAt, definition.policy, Available)
  }

  /**
   * The grant of a conditional attempt that is reconciled before it was ever
   * prepared: burned at once, so it can never admit an attempt. `None` unless
   * the definition's policy burns on attempt, and `None` for a missing
   * definition or one with a missing value, as `reconstitute` refuses it.
   */
  def burnedConditional(definition: GrantDefinition): Option[OperationAuthorization] =
    Option(definition)
      .filter(_.policy == ReservationPolicy.ConsumeOnAttempt)
      .flatMap(value =>
        reconstitute(value.id, value.binding, value.expiresAt, value.policy, Invalidated(GrantInvalidation.Burned))
      )

  /**
   * A grant read back from storage. `None` when a value is missing: an id, a
   * part of the binding, the expiry, the policy, the state, or an id or reason
   * inside the state. Every state the type allows is one the decisions handle.
   */
  def reconstitute(
    id: OperationAuthorizationId,
    binding: OperationBinding,
    expiresAt: Instant,
    policy: ReservationPolicy,
    state: OperationAuthorizationState
  ): Option[OperationAuthorization] =
    Option.when(valid(id, binding, expiresAt, policy, state))(
      new OperationAuthorization(id, binding, expiresAt, policy, state)
    )

  private def valid(
    id: OperationAuthorizationId,
    binding: OperationBinding,
    expiresAt: Instant,
    policy: ReservationPolicy,
    state: OperationAuthorizationState
  ): Boolean =
    id.toUuid != null && complete(binding) && expiresAt != null && policy != null && complete(state)

  // An opaque id cannot be compared with null; its UUID can.
  // The generation's own factory refuses a negative value, but the binding's
  // JVM constructor takes a plain long.
  private def complete(binding: OperationBinding): Boolean =
    binding != null && binding.subjectId.toUuid != null && binding.realmId.toUuid != null &&
      binding.sessionId.toUuid != null && binding.securityGeneration.toLong >= 0 && binding.purpose.toUuid != null &&
      binding.resourceScope.toUuid != null

  private def complete(state: OperationAuthorizationState): Boolean = state match {
    case null                         => false
    case Available                    => true
    case Reserved(owner, invalidated) => owner.toUuid != null && invalidated != null && !invalidated.contains(null)
    case Unknown(owner, invalidated)  => owner.toUuid != null && invalidated != null && !invalidated.contains(null)
    case Committed(owner)             => owner.toUuid != null
    case Invalidated(reason)          => reason != null
  }
}
