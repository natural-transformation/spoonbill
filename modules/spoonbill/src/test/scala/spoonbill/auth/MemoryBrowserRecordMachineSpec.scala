package spoonbill.auth

import java.time.Instant
import java.util.UUID
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import spoonbill.core.auth.{BrowserPersistenceLimits, BrowserRetentionPolicy, BrowserSlot}
import spoonbill.Qsid
import spoonbill.core.security.Identifiers.ConnectionId
import spoonbill.core.security.Sha256Digest

class MemoryBrowserRecordMachineSpec extends AnyFlatSpec with Matchers {
  import MemoryBrowserRecordMachine.*
  private val start      = Instant.parse("2026-01-01T00:00:00Z")
  private val bindingKey = Sha256Digest.ofUtf8("binding")
  private val qsid       = Qsid.of("device", "view")
  private val owner      = new UUID(1L, 1L)
  private val connection = ConnectionId.fromUuid(new UUID(2L, 2L))
  private def slot(generation: Long, current: Option[UUID]): BrowserSlot =
    BrowserSlot.reconstitute(generation, current, None).getOrElse(fail("Not a slot"))
  private val limits = BrowserPersistenceLimits(retention =
    BrowserRetentionPolicy(idleBindingSeconds = 3, idleViewSeconds = 4, historySeconds = 2, maxSessionSeconds = 600)
  )
  private val original = Records[Int, String](
    0,
    slots = Map(bindingKey -> slot(4L, None)),
    views = Map(qsid -> View(bindingKey, Some(owner), 7L, connection, start)),
    bindingActivity = Map(bindingKey -> start)
  )

  "Memory reclamation" should "retain a live owner and advance fences when its idle history is removed" in {
    reap(original, start.plusSeconds(3), limits, 0, 1).toOption.get.records shouldBe original
    val retired = reap(original, start.plusSeconds(4), limits, 0, 1).toOption.get
    retired.records.views shouldBe empty
    retired.records.slots shouldBe empty
    retired.bindingFloor shouldBe 5L
    retired.viewFloor shouldBe 8L
    retired.removedViews shouldBe Set(qsid)
    original.views(qsid).owner shouldBe Some(owner)
  }

  it should "retire expired authority before reclaiming its retained session history" in {
    val id           = new UUID(3L, 3L)
    val completionId = new UUID(4L, 4L)
    val credential   = Sha256Digest.ofUtf8("credential")
    val authenticated = original.copy(
      slots = Map(bindingKey -> slot(4L, Some(id))),
      sessions = Map(id -> Session(id, bindingKey, credential, 4L, start, completionId, Some(4L))),
      credentials = Map(credential -> id),
      completions = Map(completionId -> Completion(id, completionId, start, Delivery.Available("delivery")))
    )
    val expired = reap(authenticated, start.plusSeconds(1), limits, 0, 1).toOption.get.records
    expired.slots(bindingKey) shouldBe slot(5L, None)
    expired.views(qsid).owner shouldBe None
    expired.sessions.keySet shouldBe Set(id)
    expired.completions(completionId).delivery shouldBe Delivery.Erased
    expired.completions(completionId).hasMaterial shouldBe false
    expired.credentials shouldBe authenticated.credentials
    val later = reap(expired, start.plusSeconds(2), limits, 0, 1).toOption.get.records
    later.sessions shouldBe empty
    later.completions shouldBe empty
    later.credentials shouldBe empty
    // Expired authority at the last generation cannot be retired, so the sweep changes nothing.
    val exhausted = authenticated.copy(slots = Map(bindingKey -> slot(Long.MaxValue, Some(id))))
    reap(exhausted, start.plusSeconds(1), limits, 0, 1) shouldBe Left(BrowserFailure.Capacity)
  }

  it should "refuse exhausted binding and view fences without producing a partial state" in {
    val bindingExhausted = original.copy(slots = Map(bindingKey -> slot(Long.MaxValue, None)))
    val viewExhausted    = original.copy(views = Map(qsid -> original.views(qsid).copy(epoch = Long.MaxValue)))
    for (records <- List(bindingExhausted, viewExhausted))
      reap(records, start.plusSeconds(4), limits, 0, 1) shouldBe Left(BrowserFailure.Capacity)
  }

  "Binding admission" should "retain existing slots and refuse new ones before exceeding capacity" in {
    val bounded = limits.copy(retainedBindings = 1, anonymousBindings = 1)
    captureBinding(original, bindingKey, true, bounded, 10) shouldBe Right(original)
    captureBinding(original, Sha256Digest.ofUtf8("other binding"), true, bounded, 10) shouldBe Left(BrowserFailure.Denied)
    captureBinding(original, Sha256Digest.ofUtf8("other binding"), false, bounded, 10) shouldBe Left(BrowserFailure.Capacity)
  }

  "View claiming" should "allow a fresh owner at the same bounded slot but never reuse a live connection" in {
    val bounded = limits.copy(activeViewsPerBinding = 1)
    claimEpoch(original, qsid, bindingKey, connection, false, bounded, 1) shouldBe Left(BrowserFailure.Denied)
    val fresh = ConnectionId.fromUuid(new UUID(5L, 5L))
    claimEpoch(original, qsid, bindingKey, fresh, true, bounded, 1) shouldBe Right(8L)
    claimEpoch(original, Qsid.of("other", "view"), bindingKey, fresh, true, bounded, 1) shouldBe Left(
      BrowserFailure.Missing
    )
    claimEpoch(original, Qsid.of("other", "view"), bindingKey, fresh, false, bounded, 1) shouldBe Left(
      BrowserFailure.Capacity
    )
  }

  "Completion delivery" should "erase delivery material at its limit and enforce Delivery transitions" in {
    val available = Completion(new UUID(3L, 3L), new UUID(4L, 4L), start, Delivery.Available("delivery", 1))
    val (second, tok2) = deliver(available, 3).toOption.get
    tok2 shouldBe "delivery"
    second.delivery shouldBe Delivery.Available("delivery", 2)
    second.hasMaterial shouldBe true
    remainingDeliveries(second, 3) shouldBe 1
    recoverCompletion(second, 3, start.minusSeconds(1)) shouldBe Right(())
    pendingActivation(second, start.minusSeconds(1)) shouldBe true

    val (third, tok3) = deliver(second, 3).toOption.get
    tok3 shouldBe "delivery"
    third.delivery shouldBe Delivery.Exhausted(3)
    third.hasMaterial shouldBe false
    remainingDeliveries(third, 3) shouldBe 0
    deliver(third, 3) shouldBe Left(BrowserFailure.Used)
    recoverCompletion(third, 3, start.minusSeconds(1)) shouldBe Left(BrowserFailure.Used)
    recoverCompletion(third, 3, start) shouldBe Left(BrowserFailure.Expired)
    pendingActivation(third, start.minusSeconds(1)) shouldBe true
    pendingActivation(third, start) shouldBe false

    val acked = acknowledge(third)
    acked.delivery shouldBe Delivery.Acknowledged
    acked.hasMaterial shouldBe false
    deliver(acked, 3) shouldBe Left(BrowserFailure.Denied)
    pendingActivation(acked, start.minusSeconds(1)) shouldBe false
    recoverCompletion(acked, 3, start.minusSeconds(1)) shouldBe Left(BrowserFailure.Expired)

    val erased = expireMaterial(Map(available.hostCompletionId -> third), start)(available.hostCompletionId)
    erased.delivery shouldBe Delivery.Erased
    deliver(erased, 3) shouldBe Left(BrowserFailure.Denied)
    pendingActivation(erased, start.minusSeconds(1)) shouldBe false
    recoverCompletion(erased, 3, start.minusSeconds(1)) shouldBe Left(BrowserFailure.Expired)
  }

  "Ordinary logout" should "advance authority and erase unacknowledged completions while preserving acknowledged ones" in {
    val sessionId  = new UUID(3L, 3L)
    val availId    = new UUID(4L, 4L)
    val exhaustId  = new UUID(5L, 5L)
    val ackedId    = new UUID(6L, 6L)
    val withCompletions = original.copy(
      sessions = Map(sessionId -> Session(sessionId, bindingKey, Sha256Digest.ofUtf8("credential"), 4L, start.plusSeconds(10), availId)),
      completions = Map(
        availId   -> Completion(sessionId, availId, start.plusSeconds(10), Delivery.Available("secret")),
        exhaustId -> Completion(sessionId, exhaustId, start.plusSeconds(10), Delivery.Exhausted(3)),
        ackedId   -> Completion(sessionId, ackedId, start.plusSeconds(10), Delivery.Acknowledged)
      )
    )
    val loggedOut = logout(withCompletions, bindingKey).toOption.flatten.get
    loggedOut.slots(bindingKey) shouldBe slot(5L, None)
    loggedOut.views shouldBe original.views
    loggedOut.completions(availId).delivery shouldBe Delivery.Erased
    loggedOut.completions(exhaustId).delivery shouldBe Delivery.Erased
    loggedOut.completions(ackedId).delivery shouldBe Delivery.Acknowledged
    logout(original, Sha256Digest.ofUtf8("other binding")) shouldBe Right(None)
    logout(original.copy(slots = Map(bindingKey -> slot(Long.MaxValue, None))), bindingKey) shouldBe
      Left(BrowserFailure.Capacity)
  }
}
