package spoonbill.state

import avocet.Id
import java.time.{DateTimeException, Instant}
import java.util.UUID
import java.util.concurrent.{CountDownLatch, TimeUnit}
import java.util.concurrent.atomic.AtomicReference
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.concurrent.{Await, Future, Promise}
import scala.concurrent.duration.*
import spoonbill.Qsid
import spoonbill.core.security.Identifiers.*
import spoonbill.core.security.Versions.*
import spoonbill.core.security.{Sha256Digest, ViewFence, ViewOwnership}
import spoonbill.state.BoundedPresentationStore.*
import spoonbill.state.javaSerialization.*
import spoonbill.testExecution.*

class BoundedPresentationStoreSpec extends AnyFlatSpec with Matchers {
  private val start   = Instant.parse("2026-10-11T00:00:00Z")
  private val viewKey = Qsid.of("device", "view")
  private val child   = Id("1_2")
  // A fence names the view that it claims.
  private def fence(epoch: Long, view: Qsid = viewKey): ViewFence = ViewFence(
    view.viewKey,
    ViewOwnerId.fromUuid(new UUID(0L, epoch)),
    ViewOwnershipEpoch.fromLong(epoch).toOption.get
  )
  private def await[A](value: Future[A]): A = Await.result(value, 2.seconds)
  private def rejected[A](value: => Future[A], error: Error): Unit =
    intercept[Rejected](await(value)).error shouldBe error

  "A bounded presentation store" should "retain component nodes but permanently detach predecessor managers and snapshots" in {
    val store        = new BoundedPresentationStore[Future, String](Limits(), () => start)
    val bootstrap    = await(store.bootstrap(viewKey, "root"))
    val bootSnapshot = await(bootstrap.snapshot)
    val first        = await(store.claim(viewKey, fence(1)))
    rejected(bootstrap.write(child, "late bootstrap"), Error.StaleOwner)
    intercept[Rejected](bootSnapshot.apply[String](Id.TopLevel)).error shouldBe Error.StaleOwner
    await(first.manager.write(child, "component"))
    await(first.publish())
    val snapshot = await(first.manager.snapshot)
    await(first.manager.write(child, "new component"))
    snapshot.apply[String](child) shouldBe Some("component")
    val second = await(store.claim(viewKey, fence(2)))
    await(second.manager.read[String](child)) shouldBe Some("new component")
    rejected(first.manager.read[String](child), Error.StaleOwner)
    rejected(first.manager.write(child, "stale"), Error.StaleOwner)
    rejected(first.publish(), Error.StaleOwner)
    intercept[Rejected](snapshot.apply[String](child)).error shouldBe Error.StaleOwner
    await(first.release())
    await(first.invalidate())
    await(second.publish())
    store.storage.remove(viewKey.deviceId, viewKey.sessionId)
    await(second.manager.read[String](child)) shouldBe Some("new component")
    await(store.resources).active shouldBe 1
  }

  it should "retain disconnected state within TTL and reject the released owner" in {
    val clock = new AtomicReference(start)
    val store = new BoundedPresentationStore[Future, String](Limits(reconnectSeconds = 5), () => clock.get())
    await(store.bootstrap(viewKey, "root"))
    val first = await(store.claim(viewKey, fence(1)))
    first.resetBrowser shouldBe false
    await(first.publish())
    await(first.release())
    await(first.release())
    rejected(first.manager.read[String](Id.TopLevel), Error.StaleOwner)
    await(store.resources).disconnected shouldBe 1
    val second = await(store.claim(viewKey, fence(2)))
    second.resetBrowser shouldBe false
    await(second.manager.read[String](Id.TopLevel)) shouldBe Some("root")
    await(second.publish())
    await(second.release())
    clock.set(start.plusSeconds(5))
    await(store.storage.exists(viewKey.deviceId, viewKey.sessionId)) shouldBe false
    await(store.resources).history shouldBe 1
    await(store.bootstrap(viewKey, "fresh"))
    rejected(store.claim(viewKey, fence(2)), Error.StaleOwner)
    val third = await(store.claim(viewKey, fence(3)))
    await(third.manager.read[String](Id.TopLevel)) shouldBe Some("fresh")
  }

  it should "retain a recovered baseline requirement across failed claim admission and disconnect" in {
    val store = new BoundedPresentationStore[Future, String](Limits(active = 2, pending = 1), () => start)
    val other = Qsid.of("device", "other")
    await(store.bootstrap(other, "ordinary HTTP baseline"))
    val pending = await(store.claim(other, fence(1, other)))
    pending.resetBrowser shouldBe false

    val recovered = await(store.bootstrap(viewKey, "fresh recovery presentation", resetBrowser = true))
    rejected(store.claim(viewKey, fence(1)), Error.Capacity)
    await(recovered.read[String](Id.TopLevel)) shouldBe Some("fresh recovery presentation")
    await(store.resources).bootstrap shouldBe 1
    await(pending.publish())

    val first = await(store.claim(viewKey, fence(1)))
    first.resetBrowser shouldBe true
    await(first.manager.read[String](Id.TopLevel)) shouldBe Some("fresh recovery presentation")
    await(first.manager.write(child, "authenticated component"))
    await(first.publish())
    await(first.release())
    rejected(first.manager.write(child, "late output"), Error.StaleOwner)

    val resumed = await(store.claim(viewKey, fence(2)))
    resumed.resetBrowser shouldBe true
    await(resumed.manager.read[String](Id.TopLevel)) shouldBe Some("fresh recovery presentation")
    await(resumed.manager.read[String](child)) shouldBe Some("authenticated component")
    await(resumed.publish())
    await(store.close())
  }

  it should "invalidate retained state without allowing same-epoch resurrection" in {
    val store = new BoundedPresentationStore[Future, String](Limits(), () => start)
    await(store.bootstrap(viewKey, "revoked"))
    val first = await(store.claim(viewKey, fence(1)))
    await(first.publish())
    await(first.release())
    await(first.invalidate())
    await(store.storage.exists(viewKey.deviceId, viewKey.sessionId)) shouldBe false
    await(store.bootstrap(viewKey, "fresh"))
    rejected(store.claim(viewKey, fence(1)), Error.StaleOwner)
    rejected(store.claim(viewKey, fence(2, Qsid.of("device", "elsewhere"))), Error.WrongView)
    val next = await(store.claim(viewKey, fence(2)))
    await(next.manager.read[String](Id.TopLevel)) shouldBe Some("fresh")
  }

  it should "reject delayed publication after invalidation without touching a new owner" in {
    val store = new BoundedPresentationStore[Future, String](Limits(), () => start)
    await(store.bootstrap(viewKey, "old"))
    val first   = await(store.claim(viewKey, fence(1)))
    val setup   = Promise[Unit]()
    val delayed = setup.future.flatMap(_ => first.publish())
    await(first.invalidate())
    await(store.bootstrap(viewKey, "new"))
    val second = await(store.claim(viewKey, fence(2)))
    await(second.publish())
    setup.success(())
    rejected(delayed, Error.StaleOwner)
    await(first.release())
    await(second.manager.read[String](Id.TopLevel)) shouldBe Some("new")
  }

  it should "bound every retained category and keep failure from detaching a valid owner" in {
    val store = new BoundedPresentationStore[Future, String](
      Limits(active = 2, pending = 1, bootstrap = 1, disconnected = 1, history = 2, nodesPerView = 2),
      () => start
    )
    val other = Qsid.of("device", "other")
    val third = Qsid.of("device", "third")
    await(store.bootstrap(viewKey, "root"))
    rejected(store.bootstrap(other, "other"), Error.Capacity)
    val first = await(store.claim(viewKey, fence(1)))
    await(store.bootstrap(other, "other"))
    rejected(store.claim(other, fence(1, other)), Error.Capacity)
    await(first.publish())
    val second = await(store.claim(other, fence(1, other)))
    rejected(store.claim(viewKey, fence(2)), Error.Capacity)
    await(first.manager.read[String](Id.TopLevel)) shouldBe Some("root")
    await(first.manager.write(child, "child"))
    rejected(first.manager.write(Id("1_3"), "overflow"), Error.Capacity)
    await(first.manager.write(child, "updated"))
    await(second.publish())
    await(store.bootstrap(third, "third"))
    rejected(store.claim(third, fence(1, third)), Error.Capacity)
    await(first.release())
    await(second.release())
    await(store.resources).disconnected shouldBe 1
    await(store.resources).history shouldBe 2
    rejected(store.claim(third, fence(1, third)), Error.Capacity)
    await(store.close())
    await(store.close())
    await(store.resources) shouldBe Resources(0, 0, 0, 0, 0, 0)
    rejected(first.manager.read[String](Id.TopLevel), Error.Closed)
  }

  it should "expire abandoned bootstrap and pending claims without reviving them after a backward clock" in {
    val clock = new AtomicReference(start)
    val store = new BoundedPresentationStore[Future, String](
      Limits(bootstrapSeconds = 2, pendingSeconds = 2),
      () => clock.get()
    )
    val boot     = await(store.bootstrap(viewKey, "root"))
    val snapshot = await(boot.snapshot)
    clock.set(start.plusSeconds(2))
    intercept[Rejected](snapshot.apply[String](Id.TopLevel)).error shouldBe Error.StaleOwner
    clock.set(start)
    rejected(boot.read[String](Id.TopLevel), Error.StaleOwner)
    await(store.bootstrap(viewKey, "fresh"))
    val lease = await(store.claim(viewKey, fence(1)))
    clock.set(start.plusSeconds(4))
    rejected(lease.publish(), Error.StaleOwner)
    await(store.resources).pending shouldBe 0
    await(store.resources).history shouldBe 1
  }

  it should "reclaim absent guarded history without reviving managers, snapshots, or leases for a reused fence" in {
    val clock = new AtomicReference(start)
    val store = new BoundedPresentationStore[Future, String](Limits(history = 1, reconnectSeconds = 2), () => clock.get())
    val bootstrap = await(store.bootstrap(viewKey, "old bootstrap"))
    val old = await(store.claim(viewKey, fence(1)))
    await(old.publish())
    val snapshot = await(old.manager.snapshot)
    await(old.release())
    clock.set(start.plusSeconds(2))
    await(store.reclaimAbsentHistory()) shouldBe Set.empty
    await(store.resources).history shouldBe 0

    await(store.bootstrap(viewKey, "fresh"))
    // Only the guarded caller can authorize this input. Even if it deliberately
    // reuses every fence field, stale local capabilities cannot affect it.
    val fresh = await(store.claim(viewKey, fence(1)))
    await(fresh.publish())
    rejected(bootstrap.read[String](Id.TopLevel), Error.StaleOwner)
    rejected(old.manager.read[String](Id.TopLevel), Error.StaleOwner)
    rejected(old.manager.write(child, "stale"), Error.StaleOwner)
    rejected(old.manager.delete(Id.TopLevel), Error.StaleOwner)
    rejected(old.publish(), Error.StaleOwner)
    intercept[Rejected](snapshot.apply[String](Id.TopLevel)).error shouldBe Error.StaleOwner
    await(old.release())
    await(old.invalidate())
    await(fresh.manager.read[String](Id.TopLevel)) shouldBe Some("fresh")
    await(fresh.release())
    await(old.invalidate())
    await(store.resources).disconnected shouldBe 1
    // Its actual owning lease can still invalidate disconnected presentation.
    await(fresh.invalidate())
    await(store.resources).disconnected shouldBe 0
    await(store.reclaimAbsentHistory()) shouldBe Set.empty
  }

  it should "preserve active and reconnectable history while reclaiming only expired entries" in {
    val clock = new AtomicReference(start)
    val store = new BoundedPresentationStore[Future, String](
      Limits(active = 3, pending = 3, history = 3, reconnectSeconds = 5, pendingSeconds = 2), () => clock.get())
    val disconnectedKey = Qsid.of("device", "disconnected")
    val expiredKey = Qsid.of("device", "expired")
    await(store.bootstrap(viewKey, "active"))
    val active = await(store.claim(viewKey, fence(1)))
    await(active.publish())
    await(store.bootstrap(disconnectedKey, "reconnectable"))
    val disconnected = await(store.claim(disconnectedKey, fence(1, disconnectedKey)))
    await(disconnected.publish())
    await(disconnected.release())
    await(store.bootstrap(expiredKey, "pending"))
    val expired = await(store.claim(expiredKey, fence(1, expiredKey)))
    clock.set(start.plusSeconds(2))
    await(store.reclaimAbsentHistory()) shouldBe Set(viewKey, disconnectedKey)
    await(store.resources).history shouldBe 2
    await(active.manager.read[String](Id.TopLevel)) shouldBe Some("active")
    rejected(store.claim(viewKey, fence(1)), Error.StaleOwner)
    rejected(store.claim(disconnectedKey, fence(1, disconnectedKey)), Error.StaleOwner)
    rejected(expired.publish(), Error.StaleOwner)
    val reconnected = await(store.claim(disconnectedKey, fence(2, disconnectedKey)))
    await(reconnected.manager.read[String](Id.TopLevel)) shouldBe Some("reconnectable")
    val freshKey = Qsid.of("device", "new")
    await(store.bootstrap(freshKey, "new"))
    val fresh = await(store.claim(freshKey, fence(1, freshKey)))
    await(fresh.publish())
    await(store.resources).history shouldBe 3
  }

  it should "retain ownership history when a pending deadline overflows" in {
    val time = Instant.MAX.minusSeconds(1)
    val store = new BoundedPresentationStore[Future, String](
      Limits(bootstrapSeconds = 1, pendingSeconds = 2), () => time)
    await(store.bootstrap(viewKey, "root"))
    intercept[DateTimeException](await(store.claim(viewKey, fence(1))))
    await(store.resources) shouldBe Resources(0, 0, 1, 0, 1, 1)
    rejected(store.claim(viewKey, fence(1)), Error.StaleOwner)
  }

  it should "retain removal and sweep when a reconnect deadline overflows" in {
    val clock = new AtomicReference(start)
    val store = new BoundedPresentationStore[Future, String](Limits(reconnectSeconds = 2), () => clock.get())
    await(store.bootstrap(viewKey, "root"))
    val active = await(store.claim(viewKey, fence(1)))
    await(active.publish())
    val other = Qsid.of("device", "expired-on-release")
    await(store.bootstrap(other, "expired"))
    clock.set(Instant.MAX.minusSeconds(1))
    intercept[DateTimeException](await(active.release()))
    await(store.resources) shouldBe Resources(0, 0, 0, 0, 1, 0)
  }

  it should "reject stale tokens before expiring their successor's entry" in {
    val clock = new AtomicReference(start)
    val store = new BoundedPresentationStore[Future, String](Limits(pendingSeconds = 2), () => clock.get())
    val old = await(store.bootstrap(viewKey, "root"))
    await(store.claim(viewKey, fence(1)))
    clock.set(start.plusSeconds(2))
    rejected(old.read[String](Id.TopLevel), Error.StaleOwner)
    // The stale caller did not remove the entry: its first current lookup still
    // finds it and rejects expiry, whereas the following lookup sees absence.
    rejected(store.storage.get(viewKey.deviceId, viewKey.sessionId), Error.StaleOwner)
    rejected(store.storage.get(viewKey.deviceId, viewKey.sessionId), Error.Missing)
  }

  it should "keep expiry sweeping even when later bootstrap admission is rejected" in {
    val clock = new AtomicReference(start)
    val store = new BoundedPresentationStore[Future, String](Limits(bootstrapSeconds = 2), () => clock.get())
    await(store.bootstrap(viewKey, "root"))
    val active = await(store.claim(viewKey, fence(1)))
    await(active.publish())
    val other = Qsid.of("device", "expired-before-rejection")
    await(store.bootstrap(other, "expired"))
    clock.set(start.plusSeconds(2))
    rejected(store.bootstrap(viewKey, "duplicate"), Error.AlreadyExists)
    rejected(store.storage.get(other.deviceId, other.sessionId), Error.Missing)
  }

  it should "sample the clock before taking its monitor and reject a close that wins meanwhile" in {
    val entered = new CountDownLatch(1)
    val release = new CountDownLatch(1)
    val pause = new java.util.concurrent.atomic.AtomicBoolean(false)
    val store = new BoundedPresentationStore[Future, String](Limits(), () => {
      if (pause.get()) {
        entered.countDown()
        if (!release.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("Clock fixture was not released")
      }
      start
    })
    val manager = await(store.bootstrap(viewKey, "root"))
    pause.set(true)
    val reading = Future(await(manager.read[String](Id.TopLevel)))(scala.concurrent.ExecutionContext.global)
    try {
      entered.await(2, TimeUnit.SECONDS) shouldBe true
      await(Future(await(store.close()))(scala.concurrent.ExecutionContext.global))
    } finally release.countDown()
    rejected(reading, Error.Closed)
  }

  "A first claim" should "refuse a fence of another view and leave the view to its own fence" in {
    val store = new BoundedPresentationStore[Future, Int](Limits(), () => start)
    await(store.bootstrap(viewKey, 0))
    val elsewhere = Qsid.of("device", "elsewhere")
    val foreign   = ViewFence(elsewhere.viewKey, ViewOwnerId.fromUuid(new UUID(0L, 9L)), ViewOwnershipEpoch.fromLong(1L).toOption.get)
    rejected(store.claim(viewKey, foreign), Error.WrongView)
    val own = ViewFence(viewKey.viewKey, ViewOwnerId.fromUuid(new UUID(0L, 1L)), ViewOwnershipEpoch.fromLong(1L).toOption.get)
    await(store.claim(viewKey, own))
  }

  it should "accept the first fence that the core ownership model gives, also from floor 0" in {
    val store = new BoundedPresentationStore[Future, Int](Limits(), () => start)
    await(store.bootstrap(viewKey, 0))
    val binding = Sha256Digest.ofUtf8("binding")
    val created = ViewOwnership.create(viewKey.viewKey, binding, ViewOwnershipEpoch.initial)
    val first   = created.acquire(binding, ViewOwnershipEpoch.initial, ViewOwnerId.fromUuid(new UUID(0L, 1L)))
    await(store.claim(viewKey, first.flatMap(_.fence).toOption.get))
  }
}
