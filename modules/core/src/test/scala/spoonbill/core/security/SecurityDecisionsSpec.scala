package spoonbill.core.security

import Identifiers.*
import Versions.*
import java.time.Instant
import java.util.UUID
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class SecurityDecisionsSpec extends AnyFlatSpec with Matchers {
  private def uuid(n: Long): UUID = new UUID(0L, n)
  private val now                 = Instant.parse("2026-10-05T12:00:00Z")
  private val deadline            = now.plusSeconds(60)
  private val sessionA            = AuthSessionId.fromUuid(uuid(5))
  private val sessionB            = AuthSessionId.fromUuid(uuid(6))
  private val invocationA         = InvocationId.fromUuid(uuid(9))
  private val invocationB         = InvocationId.fromUuid(uuid(10))

  private def accepted[E, A](result: Either[E, A]): A = result match {
    case Right(value) => value
    case Left(error)  => fail(s"Unexpected decision rejection: $error")
  }

  "View ownership" should "fence a live previous owner after transfer without changing authentication generations" in {
    val viewId   = ViewSessionId.fromUuid(uuid(11))
    val ownerA   = ViewOwnerId.fromUuid(uuid(12))
    val ownerB   = ViewOwnerId.fromUuid(uuid(13))
    val first    = accepted(ViewOwnership.unowned(viewId).acquire(ViewOwnershipEpoch.initial, ownerA))
    val oldFence = accepted(first.fence)
    val second   = accepted(first.acquire(first.epoch, ownerB))
    second.validate(oldFence) shouldBe Left(OwnershipError.StaleEpoch)
    second.release(oldFence) shouldBe Left(OwnershipError.StaleEpoch)
    second.acquire(first.epoch, ownerA) shouldBe Left(OwnershipError.StaleEpoch)
    second.validate(accepted(second.fence)) shouldBe Right(())
    second.epoch.toLong shouldBe 2L
  }

  it should "invalidate a released fence and reject wrong owners and views" in {
    val viewId  = ViewSessionId.fromUuid(uuid(11))
    val unowned = ViewOwnership.unowned(viewId)
    unowned.fence shouldBe Left(OwnershipError.Unowned)
    val owned = accepted(unowned.acquire(unowned.epoch, ViewOwnerId.fromUuid(uuid(12))))
    val fence = accepted(owned.fence)
    owned.validate(fence.copy(ownerId = ViewOwnerId.fromUuid(uuid(13)))) shouldBe Left(OwnershipError.WrongOwner)
    owned.validate(fence.copy(viewId = ViewSessionId.fromUuid(uuid(14)))) shouldBe Left(OwnershipError.WrongView)
    val released = accepted(owned.release(fence))
    released.fence shouldBe Left(OwnershipError.Unowned)
    released.validate(fence) shouldBe Left(OwnershipError.StaleEpoch)
  }

  it should "fail closed when the epoch counter is exhausted" in {
    val record =
      ViewOwnership(ViewSessionId.fromUuid(uuid(11)), accepted(ViewOwnershipEpoch.fromLong(Long.MaxValue)), None)
    record.acquire(record.epoch, ViewOwnerId.fromUuid(uuid(12))) shouldBe Left(OwnershipError.EpochExhausted)
  }

  private val operationBinding = OperationBinding(
    SubjectId.fromUuid(uuid(20)),
    RealmId.fromUuid(uuid(3)),
    sessionA,
    SecurityGeneration.initial,
    OperationPurpose.fromUuid(uuid(21)),
    ResourceScope.fromUuid(uuid(22))
  )
  private val grant = OperationAuthorization(
    OperationAuthorizationId.fromUuid(uuid(23)),
    operationBinding,
    deadline,
    ReservationPolicy.ReleaseAfterDefiniteFailure,
    OperationAuthorizationState.Available
  )

  "Operation authorizations" should "admit only one invocation and distinguish retries from new execution" in {
    val reserved = accepted(grant.reserve(operationBinding, invocationA, now))
    reserved.decision shouldBe ReservationDecision.Acquired
    reserved.authorization.reserve(operationBinding, invocationB, now) shouldBe Left(
      OperationAuthorizationError.CompetingInvocation
    )
    accepted(
      reserved.authorization.reserve(operationBinding, invocationA, now)
    ).decision shouldBe ReservationDecision.InProgress
    val committed = accepted(reserved.authorization.commit(invocationA))
    accepted(committed.reserve(operationBinding, invocationA, now)).decision shouldBe ReservationDecision.Committed
    committed.commit(invocationA) shouldBe Right(committed)
    committed.reserve(operationBinding, invocationB, now) shouldBe Left(OperationAuthorizationError.CompetingInvocation)
    committed.release(invocationA, now) shouldBe Left(OperationAuthorizationError.AlreadyCommitted)
  }

  it should "check every operation binding and enforce the exact expiry boundary" in {
    val wrongBindings = List(
      operationBinding.copy(subjectId = SubjectId.fromUuid(uuid(100))),
      operationBinding.copy(realmId = RealmId.fromUuid(uuid(100))),
      operationBinding.copy(sessionId = sessionB),
      operationBinding.copy(securityGeneration = accepted(SecurityGeneration.initial.next)),
      operationBinding.copy(purpose = OperationPurpose.fromUuid(uuid(100))),
      operationBinding.copy(resourceScope = ResourceScope.fromUuid(uuid(100)))
    )
    wrongBindings.foreach { wrong =>
      grant.reserve(wrong, invocationA, now) shouldBe Left(OperationAuthorizationError.BindingMismatch)
    }
    grant.reserve(operationBinding, invocationA, deadline) shouldBe Left(OperationAuthorizationError.Expired)
    grant.commit(invocationA) shouldBe Left(OperationAuthorizationError.NotReserved)
  }

  it should "keep unknown commits unavailable until the same invocation is reconciled" in {
    val reserved = accepted(grant.reserve(operationBinding, invocationA, now)).authorization
    val unknown  = accepted(reserved.markUnknown(invocationA))
    unknown.release(invocationA, now) shouldBe Left(OperationAuthorizationError.ReconciliationRequired)
    unknown.reserve(operationBinding, invocationB, now) shouldBe Left(OperationAuthorizationError.CompetingInvocation)
    accepted(unknown.reserve(operationBinding, invocationA, deadline)).decision shouldBe ReservationDecision.Unknown
    unknown.commit(invocationB) shouldBe Left(OperationAuthorizationError.CompetingInvocation)
    unknown.reconcileNotCommitted(invocationB, now) shouldBe Left(OperationAuthorizationError.CompetingInvocation)
    val committed = accepted(unknown.commit(invocationA))
    committed.state shouldBe OperationAuthorizationState.Committed(invocationA)
    val released = accepted(unknown.reconcileNotCommitted(invocationA, now))
    accepted(released.reserve(operationBinding, invocationB, now)).decision shouldBe ReservationDecision.Acquired
  }

  it should "release only definite failures and burn consume-on-attempt grants" in {
    val reserved = accepted(grant.reserve(operationBinding, invocationA, now)).authorization
    reserved.release(invocationB, now) shouldBe Left(OperationAuthorizationError.CompetingInvocation)
    accepted(reserved.release(invocationA, now)).state shouldBe OperationAuthorizationState.Available
    val consumed = accepted(
      grant.copy(policy = ReservationPolicy.ConsumeOnAttempt).reserve(operationBinding, invocationA, now)
    ).authorization
    val burned = accepted(consumed.release(invocationA, now))
    burned.state shouldBe OperationAuthorizationState.Invalidated(GrantInvalidation.Burned)
    burned.reserve(operationBinding, invocationB, now) shouldBe Left(OperationAuthorizationError.Burned)
  }

  it should "never revive expired or revoked grants through release or reconciliation" in {
    val reserved = accepted(grant.reserve(operationBinding, invocationA, now)).authorization
    accepted(reserved.release(invocationA, deadline)).state shouldBe OperationAuthorizationState.Invalidated(
      GrantInvalidation.Expired
    )
    accepted(reserved.revoke.release(invocationA, now)).state shouldBe OperationAuthorizationState.Invalidated(
      GrantInvalidation.Revoked
    )
    val unknown = accepted(reserved.markUnknown(invocationA)).revoke
    // A retry of the invocation in flight still learns its status after revocation and expiry.
    accepted(unknown.reserve(operationBinding, invocationA, deadline.plusSeconds(10))).decision shouldBe
      ReservationDecision.Unknown
    unknown.reserve(operationBinding, invocationB, deadline.plusSeconds(10)) shouldBe Left(
      OperationAuthorizationError.CompetingInvocation
    )
    accepted(unknown.reconcileNotCommitted(invocationA, now)).state shouldBe OperationAuthorizationState.Invalidated(
      GrantInvalidation.Revoked
    )
    // Invalidation cannot undo a domain transaction that already committed.
    accepted(unknown.commit(invocationA)).state shouldBe OperationAuthorizationState.Committed(invocationA)
    grant.revoke.reserve(operationBinding, invocationA, now) shouldBe Left(OperationAuthorizationError.Revoked)
  }
}
