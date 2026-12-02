package spoonbill.auth.testkit

import java.time.Instant
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.concurrent.{Await, ExecutionContext, Future}
import scala.concurrent.duration.*
import scala.util.Using
import spoonbill.core.auth.{BrowserChallenge, BrowserPersistenceLimits, BrowserRetentionPolicy}
import spoonbill.Qsid
import spoonbill.auth.*
import spoonbill.core.security.Identifiers.ConnectionId
import spoonbill.security.transaction.TransactionFailure
import spoonbill.server.BrowserBindingSecret

/**
 * Provider-independent laws. A provider's test project mixes them into a spec
 * and supplies a fixture: this kit's own tests do so for the in-memory
 * provider, and the PostgreSQL module's tests for theirs.
 * Fixtures use synthetic host sessions for subject "subject", policy version 1.
 * Actual host mutation and rollback are implemented by each provider fixture.
 */
object BrowserPersistenceConformance {
  val start: Instant  = Instant.parse("2026-10-11T00:00:00Z")
  val bindingText: String           = "b" * 43
  val binding: BrowserBindingSecret = BrowserTestSecrets.bindingSecret(bindingText)
  trait Fixture extends AutoCloseable {
    def persistence: BrowserPersistence[Future, String]
    def clock: AtomicReference[Instant]
    def prepare(
      ceremony: BrowserCeremony,
      fail: Boolean = false
    ): Future[Either[TransactionFailure, CommittedAuthentication]]
    def committedSessions: Int
    def deliveryMaterials: Long
    def exhaustedRecoveryFailure: BrowserFailure
    /** Seed only the counter; laws exercise release and reclamation through the provider. */
    def seedViewEpoch(view: BrowserView[String], epoch: Long): Unit
    def storedViewOwnership(view: BrowserView[String]): Option[(Long, Boolean)]
  }
}

trait BrowserPersistenceConformance extends AnyFlatSpec with Matchers {
  import BrowserPersistenceConformance.*
  import BrowserTestSecrets.bindingSecret
  protected def fixture(): Fixture
  protected def fixture(limits: BrowserPersistenceLimits): Fixture
  private def await[A](value: Future[A]): A = Await.result(value, 10.seconds)
  private def accepted[E, A](value: Either[E, A]): A =
    value.fold(error => fail(s"Unexpected rejection: $error"), identity)
  private def owner(id: Long): ConnectionId = ConnectionId.fromUuid(new UUID(0L, id))
  private val qsid                          = Qsid.of("device", "view")
  private def open(db: Fixture): BrowserView[String] = {
    val captured = accepted(await(db.persistence.capture(binding, None, activate = false)))
    accepted(await(db.persistence.claim(captured, qsid, owner(1), existingOnly = false)))
  }

  "A browser persistence provider" should "prepare once, deliver only to the bound browser, and activate on a fresh handshake" in
    Using.resource(fixture()) { db =>
      val view     = open(db)
      val ceremony = accepted(await(db.persistence.begin(view, "login")))
      val receipt  = accepted(await(db.prepare(ceremony)))
      db.persistence.accepts(receipt) shouldBe true
      db.committedSessions shouldBe 1
      await(db.persistence.deliver(receipt.completionId, bindingSecret("x" * 43))) shouldBe None
      val credential = await(db.persistence.deliver(receipt.completionId, binding)).get
      accepted(await(db.persistence.capture(binding, Some(credential), activate = false))).principal shouldBe None
      accepted(await(db.persistence.authorize(view))).principal shouldBe None
      val active = accepted(await(db.persistence.capture(binding, Some(credential), activate = true)))
      active.principal.map(_.subject) shouldBe Some("subject")
      accepted(await(db.persistence.capture(binding, Some(credential), activate = true)))
        .sameAuthority(active) shouldBe true
      await(db.persistence.authorize(view)).isLeft shouldBe true
      await(db.persistence.capture(binding, None, activate = false)).isLeft shouldBe true
      await(db.persistence.deliver(receipt.completionId, binding)) shouldBe None
      await(db.prepare(ceremony)).isLeft shouldBe true
      db.committedSessions shouldBe 1
    }

  it should "bind pending and active credentials to the browser that prepared them" in Using.resource(fixture()) { db =>
    val provider = db.persistence
    val ceremony = accepted(await(provider.begin(open(db), "login")))
    val receipt = accepted(await(db.prepare(ceremony)))
    val credential = await(provider.deliver(receipt.completionId, binding)).get
    val otherBinding = bindingSecret("c" * 43)
    val other = accepted(await(provider.capture(otherBinding, None, activate = false)))
    def assertOtherBrowserRefused(): Unit = {
      for (activate <- Seq(false, true)) {
        val result = await(provider.capture(otherBinding, Some(credential), activate))
        Set(Left(BrowserFailure.Denied), Left(BrowserFailure.Missing)) should contain(result)
      }
      accepted(await(provider.capture(otherBinding, None, activate = false))).sameAuthority(other) shouldBe true
    }

    assertOtherBrowserRefused()
    val active = accepted(await(provider.capture(binding, Some(credential), activate = true)))
    active.principal.map(_.subject) shouldBe Some("subject")
    assertOtherBrowserRefused()
    accepted(await(provider.capture(binding, Some(credential), activate = false))).sameAuthority(active) shouldBe true
  }

  it should "resume the original challenge through a new owner without refreshing its deadline" in Using.resource(
    fixture()
  ) { db =>
    val view      = open(db)
    val ceremony  = accepted(await(db.persistence.begin(view, "login")))
    val challenge = BrowserChallenge("subject", 7L, 1L, "challenge")
    val bound     = accepted(await(db.persistence.bindChallenge(ceremony, challenge)))
    val next      = accepted(await(db.persistence.claim(view.identity, qsid, owner(2), existingOnly = true)))
    val resumed   = accepted(await(db.persistence.resume(next, ceremony.id, "login")))
    resumed.challenge shouldBe Some(challenge)
    resumed.expiresAt shouldBe bound.expiresAt
    await(db.persistence.resume(next, ceremony.id, "different-purpose")).isLeft shouldBe true
    await(db.persistence.release(view))
    await(db.persistence.authorize(next)).isRight shouldBe true
    await(db.prepare(bound)).isLeft shouldBe true
    await(db.prepare(resumed)).isRight shouldBe true
    db.committedSessions shouldBe 1
  }

  it should "rollback every staged host mutation and forbid same-attempt proof replay" in Using.resource(fixture()) {
    db =>
      val view     = open(db)
      val ceremony = accepted(await(db.persistence.begin(view, "login")))
      await(db.prepare(ceremony, fail = true)).isLeft shouldBe true
      db.committedSessions shouldBe 0
      await(db.prepare(ceremony)).isLeft shouldBe true
      await(db.persistence.resume(view, ceremony.id, "login")).isLeft shouldBe true
      accepted(await(db.persistence.recover(view, ceremony.id))) shouldBe BrowserRecovery.NotCommitted
      await(db.prepare(ceremony)).isLeft shouldBe true
      db.committedSessions shouldBe 0
  }

  it should "fence preparation with logout even when the ceremony was previously authorized" in Using.resource(
    fixture()
  ) { db =>
    val view     = open(db)
    val ceremony = accepted(await(db.persistence.begin(view, "login")))
    accepted(await(db.persistence.logout(binding, None)))
    await(db.prepare(ceremony)).isLeft shouldBe true
    db.committedSessions shouldBe 0
    await(db.persistence.authorize(view)).isLeft shouldBe true
  }

  it should "fence already prepared delivery and cookies on logout" in Using.resource(fixture()) { db =>
    val view       = open(db)
    val receipt    = accepted(await(db.prepare(accepted(await(db.persistence.begin(view, "login"))))))
    val credential = await(db.persistence.deliver(receipt.completionId, binding)).get
    accepted(await(db.persistence.logout(binding, None)))
    await(db.persistence.deliver(receipt.completionId, binding)) shouldBe None
    await(db.persistence.capture(binding, Some(credential), activate = true)).isLeft shouldBe true
    db.committedSessions shouldBe 1
  }

  it should "recover delivery without rerunning the host mutation" in Using.resource(fixture()) { db =>
    val view     = open(db)
    val ceremony = accepted(await(db.persistence.begin(view, "login")))
    val receipt  = accepted(await(db.prepare(ceremony)))
    val recovered = accepted(await(db.persistence.recover(view, ceremony.id))) match {
      case BrowserRecovery.Committed(value) => value
      case _                                => fail("Expected a committed preparation")
    }
    recovered.completionId shouldBe receipt.completionId
    db.persistence.accepts(recovered) shouldBe true
    await(db.persistence.deliver(recovered.completionId, binding)).isDefined shouldBe true
    db.committedSessions shouldBe 1
  }

  it should "retain expiry across a backward clock observation within the same issuer" in Using.resource(fixture()) {
    db =>
      val view     = open(db)
      val ceremony = accepted(await(db.persistence.begin(view, "login")))
      db.clock.set(ceremony.expiresAt)
      await(db.persistence.resume(view, ceremony.id, "login")).isLeft shouldBe true
      db.clock.set(start)
      await(db.prepare(ceremony)).isLeft shouldBe true
      db.committedSessions shouldBe 0
  }

  it should "refuse unknown resume views without allocating an owned view" in Using.resource(fixture()) { db =>
    val identity = accepted(await(db.persistence.capture(binding, None, activate = false)))
    await(db.persistence.claim(identity, Qsid.of("device", "missing"), owner(1), existingOnly = true)).isLeft shouldBe true
    accepted(await(db.persistence.claim(identity, qsid, owner(2), existingOnly = false)))
  }

  it should "advance a released epoch and fence a stale release after takeover" in Using.resource(fixture()) { db =>
    val first = open(db)
    first.epoch shouldBe 1L
    await(db.persistence.release(first))
    db.storedViewOwnership(first) shouldBe Some((first.epoch + 1L, false))
    await(db.persistence.authorize(first)).isLeft shouldBe true
    val next = accepted(await(db.persistence.claim(first.identity, qsid, owner(2), existingOnly = true)))
    next.epoch shouldBe first.epoch + 2L
    await(db.persistence.release(first))
    db.storedViewOwnership(next) shouldBe Some((next.epoch, true))
    await(db.persistence.authorize(next)).isRight shouldBe true
    await(db.persistence.release(next))
    db.storedViewOwnership(next) shouldBe Some((next.epoch + 1L, false))
  }

  Vector(42L, Long.MaxValue).foreach { floor =>
    it should s"claim a fresh view at the persisted floor $floor after real reclamation" in Using.resource(
      fixture(BrowserPersistenceLimits(retention = BrowserRetentionPolicy(idleViewSeconds = 1)))
    ) { db =>
      val retired = open(db)
      await(db.persistence.release(retired))
      // Reaching this counter naturally would require billions of acquisitions.
      // Seed the idle record, never the floor: maintenance must derive the floor.
      db.seedViewEpoch(retired, floor - 1L)
      db.clock.set(start.plusSeconds(1))
      await(db.persistence.maintenance())
      db.storedViewOwnership(retired) shouldBe None
      val identity = accepted(await(db.persistence.capture(binding, None, activate = false)))
      val fresh = accepted(await(db.persistence.claim(identity, qsid, owner(2), existingOnly = false)))
      fresh.epoch shouldBe floor
      await(db.persistence.release(retired))
      await(db.persistence.authorize(fresh)).isRight shouldBe true
      await(db.persistence.release(fresh))
      db.storedViewOwnership(fresh) shouldBe Some((if (floor == Long.MaxValue) floor else floor + 1L, false))
      await(db.persistence.authorize(fresh)).isLeft shouldBe true
      if (floor == Long.MaxValue) {
        for (existingOnly <- Seq(true, false))
          await(db.persistence.claim(identity, qsid, owner(3), existingOnly)) shouldBe Left(BrowserFailure.Capacity)
        val otherKey = Qsid.of("device", "fresh-at-final-epoch")
        val other = accepted(await(db.persistence.claim(identity, otherKey, owner(4), existingOnly = false)))
        other.epoch shouldBe Long.MaxValue
        await(db.persistence.authorize(other)).isRight shouldBe true
      } else {
        val reclaimed = accepted(await(db.persistence.claim(identity, qsid, owner(3), existingOnly = true)))
        reclaimed.epoch shouldBe floor + 2L
        await(db.persistence.release(fresh))
        await(db.persistence.authorize(reclaimed)).isRight shouldBe true
      }
    }
  }

  it should "own a view whose key has the full 192 characters and every punctuation mark" in Using.resource(fixture()) {
    db =>
      val identity = accepted(await(db.persistence.capture(binding, None, activate = false)))
      val longest  = Qsid.of("._~-" + "d" * 124, "-~_." + "s" * 56)
      longest.viewKey.value.length shouldBe 192
      val view = accepted(await(db.persistence.claim(identity, longest, owner(1), existingOnly = false)))
      await(db.persistence.authorize(view)).isRight shouldBe true
      accepted(await(db.persistence.claim(identity, longest, owner(2), existingOnly = true)))
  }

  it should "bound active views per binding while permitting takeover, release, and other bindings" in Using.resource(
    fixture(BrowserPersistenceLimits(activeViewsPerBinding = 1, retainedViews = 4, retainedBindings = 2))
  ) { db =>
    val secondBinding = bindingSecret("c" * 43)
    val firstId       = accepted(await(db.persistence.capture(binding, None, activate = false)))
    val firstView     = accepted(await(db.persistence.claim(firstId, qsid, owner(1), existingOnly = false)))
    val secondQsid    = Qsid.of("device", "second-view")
    await(db.persistence.claim(firstId, secondQsid, owner(2), existingOnly = false)) shouldBe Left(
      BrowserFailure.Capacity
    )
    val secondId  = accepted(await(db.persistence.capture(secondBinding, None, activate = false)))
    val otherView = accepted(await(db.persistence.claim(secondId, Qsid.of("other-device", "view"), owner(3), false)))
    val takeover  = accepted(await(db.persistence.claim(firstId, qsid, owner(4), existingOnly = true)))
    await(db.persistence.release(firstView))
    await(db.persistence.authorize(takeover)).isRight shouldBe true
    await(db.persistence.authorize(otherView)).isRight shouldBe true
    await(db.persistence.release(takeover))
    accepted(await(db.persistence.claim(firstId, secondQsid, owner(5), existingOnly = false)))
  }

  it should "bound retained ceremonies per binding and globally without consuming another binding's personal quota" in Using
    .resource(
      fixture(BrowserPersistenceLimits(retainedCeremonies = 4, ceremoniesPerBinding = 2, retainedBindings = 3))
    ) { db =>
      given ExecutionContext = ExecutionContext.global
      val secondBinding      = bindingSecret("c" * 43)
      val thirdBinding       = bindingSecret("d" * 43)
      val firstView          = open(db)
      val secondView = accepted(
        await(
          db.persistence.claim(
            accepted(await(db.persistence.capture(secondBinding, None, activate = false))),
            Qsid.of("other-device", "view"),
            owner(2),
            existingOnly = false
          )
        )
      )
      val thirdView = accepted(
        await(
          db.persistence.claim(
            accepted(await(db.persistence.capture(thirdBinding, None, activate = false))),
            Qsid.of("third-device", "view"),
            owner(3),
            existingOnly = false
          )
        )
      )
      val attempts = await(Future.sequence(Vector.fill(6)(db.persistence.begin(firstView, "login"))))
      attempts.count(_.isRight) shouldBe 2
      attempts.count(_ == Left(BrowserFailure.Capacity)) shouldBe 4
      accepted(await(db.persistence.begin(secondView, "login")))
      accepted(await(db.persistence.begin(secondView, "login")))
      await(db.persistence.begin(secondView, "login")) shouldBe Left(BrowserFailure.Capacity)
      // Global cap (4 = 2 + 2) is now exhausted even though thirdBinding has used 0 of its personal quota.
      await(db.persistence.begin(thirdView, "login")) shouldBe Left(BrowserFailure.Capacity)
    }

  it should "let only one competing preparation activate the captured generation" in Using.resource(fixture()) { db =>
    val view     = open(db)
    val a        = accepted(await(db.persistence.begin(view, "login")))
    val b        = accepted(await(db.persistence.begin(view, "login")))
    val receiptA = accepted(await(db.prepare(a)))
    val receiptB = accepted(await(db.prepare(b)))
    val credA    = await(db.persistence.deliver(receiptA.completionId, binding)).get
    val credB    = await(db.persistence.deliver(receiptB.completionId, binding)).get
    val active   = accepted(await(db.persistence.capture(binding, Some(credA), activate = true)))
    active.principal.map(_.subject) shouldBe Some("subject")
    await(db.persistence.capture(binding, Some(credB), activate = true)).isLeft shouldBe true
    await(db.persistence.deliver(receiptB.completionId, binding)) shouldBe None
    accepted(await(db.persistence.capture(binding, Some(credA), activate = true)))
      .sameAuthority(active) shouldBe true
  }

  it should "bound redelivery and erase delivery material without invalidating the issued cookie" in Using.resource(
    fixture(BrowserPersistenceLimits(maxDeliveries = 2))
  ) { db =>
    val view     = open(db)
    val ceremony = accepted(await(db.persistence.begin(view, "login")))
    val receipt  = accepted(await(db.prepare(ceremony)))
    db.deliveryMaterials shouldBe 1L
    val first = await(db.persistence.deliver(receipt.completionId, binding)).get
    db.deliveryMaterials shouldBe 1L
    val second = await(db.persistence.deliver(receipt.completionId, binding)).get
    second shouldBe first
    db.deliveryMaterials shouldBe 0L
    await(db.persistence.deliver(receipt.completionId, binding)) shouldBe None
    val pending = accepted(await(db.persistence.capture(binding, Some(first), activate = false)))
    pending.principal shouldBe None
    accepted(await(db.persistence.inspectPrincipal(binding, Some(first)))) shouldBe None
    await(db.persistence.recover(view, ceremony.id)) shouldBe Left(db.exhaustedRecoveryFailure)
    accepted(await(db.persistence.capture(binding, Some(first), activate = true)))
      .principal.map(_.subject) shouldBe Some("subject")
  }

  it should "refuse a missing binding or token as denied" in Using.resource(fixture()) { db =>
    // A null secret is a caller's error, not a storage failure.
    await(db.persistence.capture(null, None, activate = false)) shouldBe Left(BrowserFailure.Denied)
    await(db.persistence.capture(binding, null, activate = false)) shouldBe Left(BrowserFailure.Denied)
    await(db.persistence.capture(binding, Some(null), activate = true)) shouldBe Left(BrowserFailure.Denied)
    await(db.persistence.inspectPrincipal(null, None)) shouldBe Left(BrowserFailure.Denied)
    await(db.persistence.inspectPrincipal(binding, Some(null))) shouldBe Left(BrowserFailure.Denied)
    await(db.persistence.deliver(UUID.randomUUID(), null)) shouldBe None
    await(db.persistence.logout(null, None)) shouldBe Left(BrowserFailure.Denied)
    await(db.persistence.logout(binding, Some(null))) shouldBe Left(BrowserFailure.Denied)
  }
}
