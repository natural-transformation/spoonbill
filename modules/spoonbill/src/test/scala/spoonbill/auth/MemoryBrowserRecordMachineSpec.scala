package spoonbill.auth

import java.time.Instant
import java.util.UUID
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import spoonbill.core.auth.{BrowserPersistenceLimits, BrowserRetentionPolicy, BrowserSlot}
import spoonbill.Qsid
import spoonbill.core.security.Identifiers.{ConnectionId, ViewOwnerId}
import spoonbill.core.security.Versions.ViewOwnershipEpoch
import spoonbill.core.security.{Sha256Digest, ViewOwnership}

class MemoryBrowserRecordMachineSpec extends AnyFlatSpec with Matchers {
  import MemoryBrowserRecordMachine.*
  private val start      = Instant.parse("2026-01-01T00:00:00Z")
  private val bindingKey = Sha256Digest.ofUtf8("binding")
  private val qsid       = Qsid.of("device", "view")
  private val owner      = new UUID(1L, 1L)
  private val connection = ConnectionId.fromUuid(new UUID(2L, 2L))
  private def slot(generation: Long, current: Option[UUID]): BrowserSlot =
    BrowserSlot.reconstitute(generation, current, None).getOrElse(fail("Not a slot"))
  private def view(id: Qsid, epoch: Long, heldBy: Option[UUID] = Some(owner)): View =
    View(ViewOwnership.reconstitute(id.viewKey, bindingKey, ViewOwnershipEpoch.fromLong(epoch).toOption.get,
      heldBy.map(ViewOwnerId.fromUuid)).getOrElse(fail("Not a view ownership")), connection, start)
  private val limits = BrowserPersistenceLimits(retention =
    BrowserRetentionPolicy(idleBindingSeconds = 3, idleViewSeconds = 4, historySeconds = 2, maxSessionSeconds = 600)
  )
  private val original = Records[Int, String](
    0,
    slots = Map(bindingKey -> slot(4L, None)),
    views = Map(qsid -> view(qsid, 7L)),
    bindingActivity = Map(bindingKey -> start)
  )

  "Memory reclamation" should "retain a live owner and advance fences when its idle history is removed" in {
    reap(original, start.plusSeconds(3), limits, 0, 1).toOption.get.records shouldBe original
    val retired = reap(original, start.plusSeconds(4), limits, 0, 1).toOption.get
    retired.records.views shouldBe empty
    retired.records.slots shouldBe empty
    retired.bindingFloor shouldBe 5L
    retired.viewFloor shouldBe 9L
    retired.removedViews shouldBe Set(qsid)
    original.views(qsid).owner shouldBe Some(ViewOwnerId.fromUuid(owner))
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
    expired.views(qsid).epoch shouldBe 8L
    expired.sessions.keySet shouldBe Set(id)
    expired.completions(completionId).delivery shouldBe Delivery.Erased
    expired.completions(completionId).hasMaterial shouldBe false
    expired.credentials shouldBe authenticated.credentials
    val later = reap(expired, start.plusSeconds(2), limits, 0, 1).toOption.get.records
    later.sessions shouldBe empty
    later.completions shouldBe empty
    later.credentials shouldBe empty
  }

  it should "release the views of an expired final-generation slot while reclaiming other bindings" in {
    val sessionId = new UUID(3L, 3L)
    val completionId = new UUID(4L, 4L)
    val credential = Sha256Digest.ofUtf8("credential")
    val otherBinding = Sha256Digest.ofUtf8("idle binding")
    val expires = start.plusSeconds(limits.retention.idleBindingSeconds)
    val exhausted = slot(Long.MaxValue, Some(sessionId))
    val records = original.copy(
      slots = Map(bindingKey -> exhausted, otherBinding -> slot(4L, None)),
      sessions = Map(sessionId ->
        Session(sessionId, bindingKey, credential, Long.MaxValue - 1L, expires, completionId, Some(Long.MaxValue))),
      credentials = Map(credential -> sessionId),
      completions = Map(completionId -> Completion(sessionId, completionId, expires, Delivery.Acknowledged)),
      bindingActivity = Map(bindingKey -> start, otherBinding -> start),
      views = Map(qsid -> view(qsid, 7L).copy(touchedAt = expires))
    )
    val swept = reap(records, expires, limits, 0, 1).toOption.get
    swept.records.slots shouldBe Map(bindingKey -> exhausted)
    swept.records.bindingActivity shouldBe Map(bindingKey -> start)
    swept.records.views(qsid).owner shouldBe None
    swept.records.views(qsid).epoch shouldBe 8L
    swept.bindingFloor shouldBe 5L
    swept.removedViews shouldBe empty
    val repeated = reap(swept.records, expires.plusSeconds(1), limits, swept.bindingFloor, swept.viewFloor)
    repeated shouldBe Right(swept)

    val afterHistory = reap(swept.records, expires.plusSeconds(limits.retention.historySeconds), limits,
      swept.bindingFloor, swept.viewFloor).toOption.get
    afterHistory.records.slots shouldBe Map(bindingKey -> exhausted)
    afterHistory.records.sessions shouldBe empty
    afterHistory.records.credentials shouldBe empty
    afterHistory.records.completions shouldBe empty
    afterHistory.records.views shouldBe swept.records.views
  }

  it should "retain exhausted idle bindings while reclaiming eligible views and bindings" in {
    val otherBinding = Sha256Digest.ofUtf8("other binding")
    val bindingExhausted = original.copy(slots = Map(bindingKey -> slot(Long.MaxValue, None)))
    val mixed = bindingExhausted.copy(
      slots = bindingExhausted.slots.updated(otherBinding, slot(4L, None)),
      bindingActivity = bindingExhausted.bindingActivity.updated(otherBinding, start)
    )
    val reclaimed = reap(mixed, start.plusSeconds(4), limits, 0, 1).toOption.get
    reclaimed.records.slots shouldBe Map(bindingKey -> slot(Long.MaxValue, None))
    reclaimed.records.views shouldBe empty
    reclaimed.bindingFloor shouldBe 5L
    reclaimed.viewFloor shouldBe 9L
    reclaimed.removedViews shouldBe Set(qsid)
  }

  it should "release exhausted idle owners and reclaim other views without wrapping the floor" in {
    val otherQsid = Qsid.of("other", "view")
    val endingQsid = Qsid.of("ending", "view")
    for (owner <- List(Some(this.owner), None)) {
      val mixed = original.copy(views = Map(
        qsid -> view(qsid, Long.MaxValue, owner),
        otherQsid -> view(otherQsid, Long.MaxValue - 1L, None),
        endingQsid -> view(endingQsid, Long.MaxValue - 1L)
      ))
      val reclaimed = reap(mixed, start.plusSeconds(4), limits, 0, 1).toOption.get
      reclaimed.records.views shouldBe Map(
        qsid -> view(qsid, Long.MaxValue, None),
        endingQsid -> view(endingQsid, Long.MaxValue, None)
      )
      reclaimed.records.slots shouldBe original.slots
      reclaimed.viewFloor shouldBe Long.MaxValue
      reclaimed.removedViews shouldBe Set(otherQsid)
      reap(reclaimed.records, start.plusSeconds(5), limits, 0, reclaimed.viewFloor).toOption.get.records shouldBe
        reclaimed.records
    }
  }

  "Binding admission" should "retain existing slots and refuse new ones before exceeding capacity" in {
    val bounded = limits.copy(retainedBindings = 1, anonymousBindings = 1)
    captureBinding(original, bindingKey, true, bounded, 10) shouldBe Right(original)
    captureBinding(original, Sha256Digest.ofUtf8("other binding"), true, bounded, 10) shouldBe Left(BrowserFailure.Denied)
    captureBinding(original, Sha256Digest.ofUtf8("other binding"), false, bounded, 10) shouldBe Left(BrowserFailure.Capacity)
  }

  "View claiming" should "allow a fresh owner at the same bounded slot but never reuse a live connection" in {
    val bounded = limits.copy(activeViewsPerBinding = 1)
    admitClaim(original, qsid, bindingKey, connection, false, bounded) shouldBe Left(BrowserFailure.Denied)
    val fresh = ConnectionId.fromUuid(new UUID(5L, 5L))
    admitClaim(original, qsid, bindingKey, fresh, true, bounded) shouldBe Right(Some(original.views(qsid).ownership))
    admitClaim(original, Qsid.of("other", "view"), bindingKey, fresh, true, bounded) shouldBe Left(
      BrowserFailure.Missing
    )
    admitClaim(original, Qsid.of("other", "view"), bindingKey, fresh, false, bounded) shouldBe Left(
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
