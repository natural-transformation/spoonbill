package spoonbill.core.auth

import java.time.Instant
import java.util.UUID
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import spoonbill.core.security.Identifiers.ViewOwnerId
import spoonbill.core.security.Versions.ViewOwnershipEpoch
import spoonbill.core.security.{DeviceId, SessionId, Sha256Digest, ViewFence, ViewKey}

class BrowserReplacementModelsSpec extends AnyFlatSpec with Matchers {
  private def uuid(value: Long): UUID = new UUID(0L, value)
  private val now                     = Instant.parse("2026-10-16T00:00:00Z")
  private val scope                   = BrowserProviderScope("realm", "browser")
  private val binding                 = Sha256Digest.ofUtf8("binding")
  private val oldCredential           = Sha256Digest.ofUtf8("old credential")
  private val newCredential           = Sha256Digest.ofUtf8("new credential")
  private val principal               = HostPrincipalStamp("subject", 7L, 2L, now.plusSeconds(600))
  private val fence = ViewFence(
    ViewKey(DeviceId.fromString("device").get, SessionId.fromString("view").get),
    ViewOwnerId.fromUuid(uuid(2)),
    ViewOwnershipEpoch.fromLong(1L).toOption.get
  )
  private val predecessor = BrowserReplacementPredecessor(
    scope,
    BrowserAuthorityStamp(binding, 3L, Some(uuid(3)), Some(principal)),
    oldCredential,
    fence
  )
  private val ceremony = BrowserCeremonyRecord(
    CeremonyId(uuid(4)),
    uuid(5),
    binding,
    3L,
    "regenerate-recovery",
    now.plusSeconds(120),
    Some(BrowserChallenge("subject", 11L, 2L, "proof")),
    BrowserCeremonyPhase.Admitted
  )
  private val attempt = BrowserReplacementAttempt(ceremony, predecessor)
  private val successor = BrowserReplacementSuccessor(
    uuid(6),
    newCredential,
    principal.copy(securityVersion = 8L, policyVersion = 3L),
    now.plusSeconds(300)
  )
  private val deliveryDeadline = now.plusSeconds(60)

  private def prepare(
    value: BrowserReplacementAttempt = attempt,
    next: BrowserReplacementSuccessor = successor,
    predecessorAuthorized: Boolean = false,
    deadline: Instant = deliveryDeadline,
    time: Instant = now
  ): Either[BrowserCeremonyError, BrowserReplacementReservation] =
    value.prepare(next, predecessorAuthorized, deadline, time)

  private def accepted[E, A](result: Either[E, A]): A =
    result.fold(error => fail(s"Unexpected rejection: $error"), identity)

  private def slot(generation: Long, current: Option[UUID], reservation: Option[SlotReservation] = None): BrowserSlot =
    BrowserSlot.reconstitute(generation, current, reservation).getOrElse(fail("Not a slot"))

  // The slot that a reservation holds: its predecessor's, at the captured generation.
  private def pendingSlot(reservation: BrowserReplacementReservation): BrowserSlot =
    slot(3L, Some(uuid(3)), Some(reservation.slotReservation))

  private def recover(reservation: BrowserReplacementReservation)(
    observed: BrowserSlot = pendingSlot(reservation),
    observedScope: BrowserProviderScope = scope,
    observedBinding: Sha256Digest = binding,
    host: Option[HostPrincipalStamp] = Some(successor.principal),
    credential: Option[Sha256Digest] = None,
    material: Boolean = true,
    remaining: Int = 3,
    time: Instant = now
  ): Either[BrowserCeremonyError, BrowserReplacementAvailability] =
    reservation.recover(
      observedScope,
      observedBinding,
      observed,
      host,
      credential,
      material,
      remaining,
      time
    )

  "Replacement preparation decisions" should "retain exact attempt facts while permitting legitimate version advancement" in {
    val reservation = accepted(prepare())
    reservation.attempt.ceremony shouldBe ceremony.copy(phase = BrowserCeremonyPhase.Committed)
    reservation.attempt.predecessor shouldBe predecessor
    reservation.successor shouldBe successor
    reservation.expiresAt shouldBe deliveryDeadline
    attempt.ceremony.phase shouldBe BrowserCeremonyPhase.Admitted
    accepted(prepare(next = successor.copy(principal = principal))).successor.principal shouldBe principal
  }

  it should "reject invalid captured authority and a predecessor still authorized after mutation" in {
    // A binding key or credential hash of the wrong length cannot be built at all (Sha256DigestSpec);
    // a missing one is refused here.
    val invalid = Vector(
      predecessor.copy(authority = predecessor.authority.copy(bindingKey = null)),
      predecessor.copy(authority = predecessor.authority.copy(generation = -1L)),
      predecessor.copy(authority = predecessor.authority.copy(sessionId = None)),
      predecessor.copy(authority = predecessor.authority.copy(host = None)),
      predecessor.copy(authority = predecessor.authority.copy(host = Some(principal.copy(expiresAt = now)))),
      predecessor.copy(credentialHash = null)
    )
    invalid.foreach { captured =>
      val value = attempt.copy(
        predecessor = captured,
        ceremony = ceremony.copy(challenge = None)
      )
      prepare(value = value) shouldBe Left(BrowserCeremonyError.Denied)
    }
    prepare(predecessorAuthorized = true) shouldBe Left(BrowserCeremonyError.Denied)
    // A captured host stamp that no principal has cannot be built at all: the stamp refuses it itself.
    an[IllegalArgumentException] should be thrownBy principal.copy(subject = "")
    an[IllegalArgumentException] should be thrownBy principal.copy(securityVersion = -1L)
    an[IllegalArgumentException] should be thrownBy principal.copy(policyVersion = -1L)
  }

  it should "reject mismatched ceremony facts and attempts that were not admitted" in {
    Vector(
      ceremony.copy(bindingKey = Sha256Digest.ofUtf8("other binding")),
      ceremony.copy(generation = 4L),
      ceremony.copy(challenge = Some(BrowserChallenge("other", 11L, 2L, "proof"))),
      ceremony.copy(challenge = Some(BrowserChallenge("subject", 11L, 3L, "proof")))
    ).foreach(changed => prepare(value = attempt.copy(ceremony = changed)) shouldBe Left(BrowserCeremonyError.Denied))
    Vector(
      BrowserCeremonyPhase.Begun,
      BrowserCeremonyPhase.Challenged,
      BrowserCeremonyPhase.Committed,
      BrowserCeremonyPhase.NotCommitted
    ).foreach { phase =>
      // A begun ceremony has no challenge yet.
      val challenge = if (phase == BrowserCeremonyPhase.Begun) None else ceremony.challenge
      prepare(value = attempt.copy(ceremony = ceremony.copy(phase = phase, challenge = challenge))) shouldBe
        Left(BrowserCeremonyError.Used)
    }
  }

  it should "reject account switching, reused credentials or sessions, backward versions and invalid successor lifetime" in {
    // A successor hash of the wrong length cannot be built at all (Sha256DigestSpec); a missing one is refused.
    Vector(
      successor.copy(sessionId = uuid(3)),
      successor.copy(credentialHash = oldCredential),
      successor.copy(credentialHash = null),
      successor.copy(principal = successor.principal.copy(subject = "other")),
      successor.copy(principal = successor.principal.copy(securityVersion = 6L)),
      successor.copy(principal = successor.principal.copy(policyVersion = 1L)),
      successor.copy(expiresAt = principal.expiresAt.plusSeconds(1))
    ).foreach(next => prepare(next = next) shouldBe Left(BrowserCeremonyError.Denied))
    prepare(next = successor.copy(expiresAt = now)) shouldBe Left(BrowserCeremonyError.Expired)
    prepare(time = ceremony.expiresAt) shouldBe Left(BrowserCeremonyError.Expired)
    prepare(deadline = now) shouldBe Left(BrowserCeremonyError.Expired)
    prepare(deadline = ceremony.expiresAt.plusSeconds(1)) shouldBe Left(BrowserCeremonyError.Expired)
    prepare(next = successor.copy(expiresAt = now.plusSeconds(30))) shouldBe Left(BrowserCeremonyError.Expired)
  }

  "Committed replacement recovery decisions" should "permit bounded delivery with missing or known predecessor credentials" in {
    val reservation = accepted(prepare())
    val delivered =
      Right(BrowserReplacementAvailability.DeliveryAvailable)
    recover(reservation)() shouldBe delivered
    recover(reservation)(credential = Some(oldCredential)) shouldBe delivered
    (1 to 5).foreach(_ => recover(reservation)() shouldBe delivered)
    reservation.attempt.ceremony.expiresAt shouldBe ceremony.expiresAt
    reservation.expiresAt shouldBe deliveryDeadline
  }

  it should "recognize the held active successor past the handoff deadline only while its authority is live" in {
    val reservation = accepted(prepare())
    def active(
      observed: BrowserSlot = slot(4L, Some(successor.sessionId)),
      host: Option[HostPrincipalStamp] = Some(successor.principal),
      credential: Option[Sha256Digest] = Some(newCredential),
      time: Instant = ceremony.expiresAt
    ) = recover(reservation)(
      observed = observed,
      host = host,
      credential = credential,
      material = false,
      remaining = 0,
      time = time
    )

    active() shouldBe Right(BrowserReplacementAvailability.AlreadyActive)
    Vector(
      active(observed = slot(3L, Some(successor.sessionId))),
      active(observed = slot(5L, Some(successor.sessionId))),
      active(observed = slot(4L, Some(uuid(3)))),
      // The successor is current, but another replacement holds its slot.
      active(observed = slot(4L, Some(successor.sessionId), Some(SlotReservation(CeremonyId(uuid(9)), uuid(10), now)))),
      active(host = None),
      active(host = Some(successor.principal.copy(policyVersion = 4L))),
      active(credential = Some(oldCredential)),
      active(credential = None),
      active(time = successor.expiresAt),
      active(time = null)
    ).foreach(_ shouldBe Right(BrowserReplacementAvailability.Unavailable))
    active(credential = Some(Sha256Digest.ofUtf8("foreign"))) shouldBe Left(BrowserCeremonyError.Denied)
  }

  "Replacement slot decisions" should "reserve the predecessor and activate only its exact successor once" in {
    val reservation = accepted(prepare())
    val original    = slot(3L, Some(uuid(3)))
    val pending     = accepted(original.reserve(reservation))
    pending shouldBe slot(3L, Some(uuid(3)), Some(reservation.slotReservation))
    pending.reserve(reservation) shouldBe Left(BrowserSlotError.Denied)
    original.activateReplacement(reservation, now) shouldBe Left(BrowserSlotError.Denied)
    slot(3L, Some(uuid(9)), Some(reservation.slotReservation)).activateReplacement(reservation, now) shouldBe
      Left(BrowserSlotError.Denied)
    slot(4L, Some(uuid(3)), Some(reservation.slotReservation)).activateReplacement(reservation, now) shouldBe
      Left(BrowserSlotError.Denied)
    pending.activateReplacement(reservation, deliveryDeadline) shouldBe Left(BrowserSlotError.Expired)
    val activated = accepted(pending.activateReplacement(reservation, now))
    activated shouldBe slot(4L, Some(successor.sessionId))
    activated.activateReplacement(reservation, now) shouldBe Left(BrowserSlotError.Denied)
    val loggedOut = accepted(pending.retire)
    loggedOut shouldBe slot(4L, None)
    loggedOut.reserve(reservation) shouldBe Left(BrowserSlotError.Denied)
    slot(Long.MaxValue, None).retire shouldBe Left(BrowserSlotError.Exhausted)
  }

  it should "activate only the reserved successor, at the reserved deadline" in {
    // Two reservations prepared from one admitted ceremony, for other successors and deadlines.
    // A provider stores the committed ceremony, so it never prepares the second; the slot does not
    // rely on that.
    val first    = accepted(prepare(next = successor.copy(sessionId = uuid(6)), deadline = now.plusSeconds(60)))
    val second   = accepted(prepare(next = successor.copy(sessionId = uuid(8)), deadline = now.plusSeconds(90)))
    val reserved = accepted(slot(3L, Some(uuid(3))).reserve(first))
    reserved.activateReplacement(second, now.plusSeconds(30)) shouldBe Left(BrowserSlotError.Denied)
    reserved.activateReplacement(second, now.plusSeconds(70)) shouldBe Left(BrowserSlotError.Denied)
    reserved.activateReplacement(first, now.plusSeconds(70)) shouldBe Left(BrowserSlotError.Expired)
    accepted(reserved.activateReplacement(first, now.plusSeconds(30))).current shouldBe Some(uuid(6))
  }

  it should "keep a pending reservation against ordinary activation and a second reservation" in {
    val reservation = accepted(prepare())
    val pending     = accepted(slot(3L, Some(uuid(3))).reserve(reservation))
    pending.activate(uuid(9), 3L) shouldBe Left(BrowserSlotError.Denied)
    pending.activate(successor.sessionId, 3L) shouldBe Left(BrowserSlotError.Denied)
  }

  it should "refuse to reserve an anonymous slot" in {
    val reservation = accepted(prepare())
    slot(3L, None).reserve(reservation) shouldBe Left(BrowserSlotError.Denied)
  }

  it should "build no replacement whose identifiers are missing" in {
    prepare(next = successor.copy(sessionId = null)) shouldBe Left(BrowserCeremonyError.Denied)
    val reservation = accepted(prepare())
    an[IllegalArgumentException] should be thrownBy reservation.attempt.ceremony.copy(id = null)
    an[IllegalArgumentException] should be thrownBy reservation.attempt.ceremony.copy(id = CeremonyId(null))
    val missing = successor.copy(sessionId = null)
    BrowserReplacementReservation.reconstitute(reservation.attempt, missing, deliveryDeadline) shouldBe None
  }

  it should "reject a reservation whose generation cannot advance at activation" in {
    val exhausted   = predecessor.copy(authority = predecessor.authority.copy(generation = Long.MaxValue))
    val value       = attempt.copy(ceremony = ceremony.copy(generation = Long.MaxValue), predecessor = exhausted)
    val reservation = accepted(prepare(value = value))
    slot(Long.MaxValue, exhausted.authority.sessionId).reserve(reservation) shouldBe
      Left(BrowserSlotError.Exhausted)
  }

  it should "allow an already-held valid successor after material removal or exhaustion until the fixed deadline" in {
    val reservation = accepted(prepare())
    val activation =
      Right(BrowserReplacementAvailability.ActivationAvailable)
    recover(reservation)(credential = Some(newCredential), material = false, remaining = 0) shouldBe activation
    recover(reservation)(
      credential = Some(newCredential),
      material = false,
      remaining = 0,
      time = deliveryDeadline.minusNanos(1)
    ) shouldBe activation
    recover(reservation)(credential = Some(newCredential), time = deliveryDeadline) shouldBe
      Right(BrowserReplacementAvailability.Unavailable)
    recover(reservation)(credential = Some(newCredential), time = ceremony.expiresAt) shouldBe
      Right(BrowserReplacementAvailability.Unavailable)
  }

  it should "preserve committed disposition after expiry, revocation, logout, reservation loss and exhausted delivery" in {
    val reservation = accepted(prepare())
    val unavailable = Right(BrowserReplacementAvailability.Unavailable)
    Vector(
      recover(reservation)(material = false),
      recover(reservation)(remaining = 0),
      recover(reservation)(time = deliveryDeadline),
      recover(reservation)(time = ceremony.expiresAt),
      recover(reservation)(host = None),
      recover(reservation)(host = Some(successor.principal.copy(securityVersion = 9L))),
      recover(reservation)(observed = slot(4L, Some(uuid(3)), Some(reservation.slotReservation))),
      recover(reservation)(observed = slot(3L, None)),
      recover(reservation)(observed = slot(3L, Some(uuid(3)))),
      recover(reservation)(observed = slot(3L, Some(uuid(3)), Some(reservation.slotReservation.copy(ceremonyId = CeremonyId(uuid(9)))))),
      // The slot holds another successor or another deadline: it is not this reservation's.
      recover(reservation)(observed = slot(3L, Some(uuid(3)), Some(reservation.slotReservation.copy(successorSessionId = uuid(8))))),
      recover(reservation)(observed = slot(3L, Some(uuid(3)), Some(reservation.slotReservation.copy(expiresAt = deliveryDeadline.plusSeconds(1)))))
    ).foreach(_ shouldBe unavailable)
    reservation.attempt.ceremony.phase shouldBe BrowserCeremonyPhase.Committed
  }

  it should "deny foreign recovery and supplied unrelated or missing credentials without a missing-cookie fallback" in {
    val reservation = accepted(prepare())
    recover(reservation)(observedScope = scope.copy(cookieNamespace = "other")) shouldBe Left(
      BrowserCeremonyError.Denied
    )
    recover(reservation)(observedBinding = Sha256Digest.ofUtf8("other binding")) shouldBe Left(
      BrowserCeremonyError.Denied
    )
    // A credential hash of the wrong length cannot reach this decision: a digest holds exactly 32 bytes.
    // A supplied but missing one is refused like an unrelated one, never treated as no credential.
    Vector(Sha256Digest.ofUtf8("unrelated credential"), null).foreach { hash =>
      recover(reservation)(credential = Some(hash)) shouldBe Left(BrowserCeremonyError.Denied)
      recover(reservation)(credential = Some(hash), material = false, remaining = 0) shouldBe Left(
        BrowserCeremonyError.Denied
      )
    }
  }

  "Reconstituting a replacement reservation" should "rebuild what prepare built and nothing that it refuses" in {
    val reservation = accepted(prepare())
    val committed   = reservation.attempt.ceremony
    def rebuilt(
      value: BrowserReplacementAttempt = reservation.attempt,
      next: BrowserReplacementSuccessor = successor,
      deadline: Instant = deliveryDeadline
    ) = BrowserReplacementReservation.reconstitute(value, next, deadline)
    rebuilt() shouldBe Some(reservation)
    // Only a committed ceremony holds a reservation.
    rebuilt(value = attempt) shouldBe None
    Vector(
      reservation.attempt.copy(ceremony = committed.copy(bindingKey = Sha256Digest.ofUtf8("other binding"))),
      reservation.attempt.copy(ceremony = committed.copy(generation = 4L)),
      reservation.attempt.copy(ceremony =
        committed.copy(challenge = Some(BrowserChallenge("other", 11L, 2L, "proof")))
      ),
      reservation.attempt.copy(predecessor = predecessor.copy(credentialHash = null)),
      // An anonymous predecessor has nothing to replace.
      reservation.attempt.copy(predecessor =
        predecessor.copy(authority = predecessor.authority.copy(sessionId = None))
      ),
      reservation.attempt.copy(predecessor = predecessor.copy(authority = predecessor.authority.copy(host = None))),
      // The predecessor names its provider scope and its view owner.
      reservation.attempt.copy(predecessor = predecessor.copy(scope = BrowserProviderScope(null, "browser"))),
      reservation.attempt.copy(predecessor = predecessor.copy(scope = BrowserProviderScope("bad scope", "browser"))),
      // A fence checks its own fields, so a predecessor only needs one.
      reservation.attempt.copy(predecessor = predecessor.copy(viewFence = null)),
      reservation.attempt.copy(predecessor = null),
      reservation.attempt.copy(ceremony = null),
      null
    ).foreach(value => rebuilt(value = value) shouldBe None)
    Vector(
      successor.copy(sessionId = uuid(3)),
      successor.copy(credentialHash = oldCredential),
      successor.copy(credentialHash = null),
      successor.copy(principal = successor.principal.copy(subject = "other")),
      successor.copy(principal = successor.principal.copy(securityVersion = 6L)),
      successor.copy(principal = null),
      successor.copy(expiresAt = successor.principal.expiresAt.plusSeconds(1)),
      null
    ).foreach(next => rebuilt(next = next) shouldBe None)
    // The deadline is no later than the ceremony's and the successor's; the
    // clock is not checked, since a stored reservation may have expired since.
    rebuilt(deadline = committed.expiresAt) shouldBe Some(reservation.copy(expiresAt = committed.expiresAt))
    rebuilt(deadline = committed.expiresAt.plusSeconds(1)) shouldBe None
    val shorter = successor.copy(expiresAt = now.plusSeconds(90))
    rebuilt(next = shorter, deadline = now.plusSeconds(90)).map(_.expiresAt) shouldBe Some(now.plusSeconds(90))
    rebuilt(next = shorter, deadline = now.plusSeconds(91)) shouldBe None
    rebuilt(deadline = null) shouldBe None
  }

  it should "check the same rules when built by the mirror or the JVM constructor" in {
    val reservation = accepted(prepare())
    // The case-class mirror's fromProduct is public, even to Scala code.
    BrowserReplacementReservation.fromProduct((reservation.attempt, successor, deliveryDeadline)) shouldBe reservation
    // A missing successor or predecessor used to reach the slot and recover and throw there.
    an[IllegalArgumentException] should be thrownBy
      BrowserReplacementReservation.fromProduct((reservation.attempt, null, deliveryDeadline))
    an[IllegalArgumentException] should be thrownBy
      BrowserReplacementReservation.fromProduct(
        (reservation.attempt.copy(predecessor = null), successor, deliveryDeadline)
      )
    an[IllegalArgumentException] should be thrownBy BrowserReplacementReservation.fromProduct(
      (attempt, successor, deliveryDeadline)
    )
    // Scala's private constructor is public in bytecode, so Java code can call it.
    val constructor = classOf[BrowserReplacementReservation].getDeclaredConstructors.head
    constructor.setAccessible(true)
    constructor.newInstance(reservation.attempt, successor, deliveryDeadline) shouldBe reservation
    val refused = intercept[java.lang.reflect.InvocationTargetException](
      constructor.newInstance(reservation.attempt, null, deliveryDeadline)
    )
    refused.getCause shouldBe an[IllegalArgumentException]
  }

  "Replacement decisions" should "refuse a missing input, never throw for it" in {
    val denied = Left(BrowserCeremonyError.Denied)
    // A missing ceremony or deadline is denied, as a missing successor is. So is a
    // missing time: it cannot show that the predecessor's principal is still live.
    prepare(value = attempt.copy(ceremony = null)) shouldBe denied
    prepare(deadline = null) shouldBe denied
    prepare(time = null) shouldBe denied
    val reservation = accepted(prepare())
    // A missing observation or credential option is denied.
    Vector(
      recover(reservation)(observed = null),
      recover(reservation)(host = null),
      recover(reservation)(credential = null)
    ).foreach(_ shouldBe denied)
    // A missing time is past every deadline.
    recover(reservation)(time = null) shouldBe Right(BrowserReplacementAvailability.Unavailable)
    val original = slot(3L, Some(uuid(3)))
    val pending  = accepted(original.reserve(reservation))
    original.reserve(null) shouldBe Left(BrowserSlotError.Denied)
    pending.activateReplacement(null, now) shouldBe Left(BrowserSlotError.Denied)
    pending.activateReplacement(reservation, null) shouldBe Left(BrowserSlotError.Expired)
  }
}
