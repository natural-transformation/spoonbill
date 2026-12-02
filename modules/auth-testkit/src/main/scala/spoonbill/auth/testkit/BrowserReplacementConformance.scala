package spoonbill.auth.testkit

import java.util.UUID
import scala.concurrent.{Await, ExecutionContext, Future}
import scala.concurrent.duration.*
import scala.util.Using
import spoonbill.core.auth.{BrowserChallenge, BrowserPersistenceLimits, BrowserRetentionPolicy}
import spoonbill.Qsid
import spoonbill.action.InvocationBinding
import spoonbill.auth.*
import spoonbill.effect.Effect
import spoonbill.core.security.Identifiers.{ConnectionId, InvocationId}
import spoonbill.security.transaction.TransactionFailure
import spoonbill.server.BrowserSessionToken

object BrowserReplacementConformance {
  trait Fixture extends BrowserPersistenceConformance.Fixture {
    // Laws always exercise the exact capability the provider advertises.
    final def replacementPersistence: BrowserReplacementCapability[Future, String] =
      persistence.replacement.getOrElse(
        throw new IllegalStateException("Provider does not expose BrowserPersistence.replacement")
      )
    def prepareReplacement(
      ceremony: BrowserReplacementCeremony,
      invocation: BrowserReplacementInvocation,
      predecessorSessionId: UUID,
      fail: Boolean = false
    ): Future[Either[TransactionFailure, CommittedReplacement]]
    def successorCompletion(view: BrowserView[String]): Future[Either[TransactionFailure, VerifiedSuccessorCompletion]]
    def revokeHost(view: BrowserView[String]): Unit
  }
}

/**
 * Identical replacement laws run against staged-memory and real PostgreSQL
 * fixtures. No fixture can infer replacement from an ordinary purpose string.
 */
trait BrowserReplacementConformance extends BrowserPersistenceConformance {
  import BrowserPersistenceConformance.binding
  import BrowserTestSecrets.{bindingSecret, sessionToken}
  import BrowserReplacementConformance.Fixture
  override protected def fixture(): Fixture
  // The replacement laws set their own limits, such as the delivery budget.
  override protected def fixture(limits: BrowserPersistenceLimits): Fixture

  /**
   * Apply the supplied limits and prepare replacement successors whose browser
   * session expires exactly this many seconds after preparation. Their host
   * principal must remain live at least until that expiry. Ordinary login
   * preparation retains the fixture's normal lifetime.
   */
  protected def fixture(limits: BrowserPersistenceLimits, successorSessionSeconds: Long): Fixture

  private given ExecutionContext            = ExecutionContext.parasitic
  private given Effect[Future]              = Effect.futureEffect
  private def await[A](value: Future[A]): A = Await.result(value, 10.seconds)
  private def accepted[E, A](value: Either[E, A]): A =
    value.fold(error => fail(s"Unexpected replacement rejection: $error"), identity)
  private def uuid(n: Long): UUID               = new UUID(7L, n)
  private def connection(n: Long): ConnectionId = ConnectionId.fromUuid(uuid(n))
  private val viewId                            = Qsid.of("replacement-device", "replacement-view")
  protected def replacementInvocation(view: BrowserView[String], id: Long = 100L): BrowserReplacementInvocation =
    invocation(view, id)
  private def invocation(view: BrowserView[String], id: Long = 100L): BrowserReplacementInvocation =
    BrowserReplacementInvocation.capture(
      view,
      new InvocationBinding(InvocationId.fromUuid(uuid(id)), view.connectionId)
    )

  private def login(db: Fixture): (BrowserView[String], BrowserSessionToken) = {
    val identity  = accepted(await(db.persistence.capture(binding, None, activate = false)))
    val anonymous = accepted(await(db.persistence.claim(identity, viewId, connection(1), existingOnly = false)))
    val receipt   = accepted(await(db.prepare(accepted(await(db.persistence.begin(anonymous, "login"))))))
    val token     = await(db.persistence.deliver(receipt.completionId, binding)).get
    val active    = accepted(await(db.persistence.capture(binding, Some(token), activate = true)))
    accepted(await(db.persistence.claim(active, viewId, connection(2), existingOnly = true))) -> token
  }

  private def prepare(
    db: Fixture,
    view: BrowserView[String]
  ): (BrowserReplacementCeremony, BrowserReplacementInvocation, CommittedReplacement) = {
    val ceremony = accepted(await(db.replacementPersistence.beginReplacement(view, "regenerate-recovery")))
    val call     = invocation(view)
    val handoff  = accepted(await(db.prepareReplacement(ceremony, call, view.identity.sessionId.get)))
    (ceremony, call, handoff)
  }

  private def activateReplacement(
    db: Fixture
  ): (BrowserReplacementCeremony, BrowserView[String], BrowserSessionToken) = {
    val (view, _)              = login(db)
    val (ceremony, _, handoff) = prepare(db, view)
    val token = await(db.persistence.deliver(handoff.completionId, binding)).get
    val active = accepted(await(db.persistence.capture(binding, Some(token), activate = true)))
    val successor = accepted(await(db.persistence.claim(active, viewId, connection(3), existingOnly = true)))
    (ceremony, successor, token)
  }

  private def assertRecoveryUnavailable(
    db: Fixture,
    ceremony: BrowserReplacementCeremony,
    token: BrowserSessionToken
  ): Unit = {
    val named = new BrowserReplacementRequest(binding, Some(token), Some(ceremony.id))
    val unnamed = new BrowserReplacementRequest(binding, Some(token), None)
    accepted(await(db.replacementPersistence.recoverReplacement(named))) shouldBe
      BrowserReplacementRecovery.CommittedUnavailable
    val refused = Set[Either[BrowserFailure, BrowserReplacementRecovery]](
      Left(BrowserFailure.Missing),
      Right(BrowserReplacementRecovery.CommittedUnavailable)
    )
    refused should contain(await(db.replacementPersistence.recoverReplacement(unnamed)))
    accepted(await(db.replacementPersistence.replacementPending(named))) shouldBe false
    accepted(await(db.replacementPersistence.replacementPending(unnamed))) shouldBe false
  }

  "An authenticated replacement provider" should "commit one successor while immediately fencing all ordinary predecessor authority" in
    Using.resource(fixture()) { db =>
      db.persistence.replacement.isDefined shouldBe true
      val (view, oldToken)          = login(db)
      val (ceremony, call, handoff) = prepare(db, view)
      db.committedSessions shouldBe 2
      await(db.persistence.authorize(view)).isLeft shouldBe true
      await(db.persistence.capture(binding, Some(oldToken), activate = true)).isLeft shouldBe true
      await(db.persistence.capture(binding, None, activate = false)).isLeft shouldBe true
      await(db.persistence.admitOutput(view, "ordinary output")).isLeft shouldBe true
      await(db.prepareReplacement(ceremony, call, view.identity.sessionId.get)).isLeft shouldBe true
      await(db.replacementPersistence.admitReplacementCompletion(handoff, invocation(view))).isLeft shouldBe true
      await(db.replacementPersistence.admitReplacementCompletion(handoff, call)).isRight shouldBe true
      await(db.replacementPersistence.admitReplacementCompletion(handoff, call)).isLeft shouldBe true
      val token = await(db.persistence.deliver(handoff.completionId, binding)).get
      await(db.persistence.capture(binding, Some(token), activate = false)).isLeft shouldBe true
      val active = accepted(await(db.persistence.capture(binding, Some(token), activate = true)))
      active.principal.map(_.subject) shouldBe Some("subject")
      active.sessionId should not be view.identity.sessionId
      accepted(await(db.persistence.capture(binding, Some(token), activate = true))).sameAuthority(active) shouldBe true
      val successor  = accepted(await(db.persistence.claim(active, viewId, connection(3), existingOnly = true)))
      val completion = accepted(await(db.successorCompletion(successor)))
      completion.successorSessionId shouldBe active.sessionId.get
      completion.hostCompletionId should not be handoff.completionId
      await(db.successorCompletion(view)).isLeft shouldBe true
      await(db.persistence.release(view))
      await(db.persistence.authorize(successor)).isRight shouldBe true
      db.committedSessions shouldBe 2
    }

  it should "recover and consume delivery only for the original browser and the exact HTTP request" in Using.resource(
    fixture()
  ) { db =>
    val (view, oldToken)       = login(db)
    val (ceremony, _, handoff) = prepare(db, view)
    val request                = new BrowserReplacementRequest(binding, Some(oldToken), Some(ceremony.id))
    for (foreign <- Seq(
      new BrowserReplacementRequest(bindingSecret("x" * 43), None, Some(ceremony.id)),
      new BrowserReplacementRequest(binding, Some(sessionToken("x" * 43)), Some(ceremony.id))
    )) {
      await(db.replacementPersistence.recoverReplacement(foreign)) shouldBe Left(BrowserFailure.Denied)
      await(db.replacementPersistence.replacementPending(foreign)) shouldBe Left(BrowserFailure.Denied)
    }
    val delivery = accepted(await(db.replacementPersistence.recoverReplacement(request))) match {
      case BrowserReplacementRecovery.Deliver(value) => value
      case other                                     => fail(s"Expected original replacement delivery: $other")
    }
    delivery.completionId shouldBe handoff.completionId
    val copied = new BrowserReplacementRequest(binding, Some(oldToken), Some(ceremony.id))
    await(db.replacementPersistence.deliverReplacement(copied, delivery)).isLeft shouldBe true
    val token = accepted(await(db.replacementPersistence.deliverReplacement(request, delivery)))
    await(db.replacementPersistence.deliverReplacement(request, delivery)).isLeft shouldBe true
    accepted(
      await(db.persistence.capture(binding, Some(token), activate = true))
    ).principal.nonEmpty shouldBe true
    db.committedSessions shouldBe 2
  }

  it should "bootstrap a held successor after the final delivery without issuing another credential" in {
    val limits = BrowserPersistenceLimits(maxDeliveries = 2, deliverySeconds = 45)
    Using.resource(fixture(limits, successorSessionSeconds = 300)) { db =>
      val (view, oldToken)       = login(db)
      val (ceremony, _, handoff) = prepare(db, view)
      val pendingDeadline       = db.clock.get().plusSeconds(limits.deliverySeconds)
      // The budget is two deliveries: this one and the next; a third is refused.
      val token = await(db.persistence.deliver(handoff.completionId, binding)).get
      await(db.persistence.deliver(handoff.completionId, binding)).nonEmpty shouldBe true
      await(db.persistence.deliver(handoff.completionId, binding)) shouldBe None
      val held = new BrowserReplacementRequest(binding, Some(token), None)
      // Both providers can represent the final microsecond before the deadline.
      db.clock.set(pendingDeadline.minusNanos(1000))
      accepted(await(db.replacementPersistence.replacementPending(held))) shouldBe true
      accepted(
        await(db.replacementPersistence.recoverReplacement(held))
      ) shouldBe BrowserReplacementRecovery.ActivateExistingCookie
      await(db.persistence.deliver(handoff.completionId, binding)) shouldBe None
      accepted(
        await(
          db.replacementPersistence.recoverReplacement(
            new BrowserReplacementRequest(binding, Some(oldToken), Some(ceremony.id))
          )
        )
      ) shouldBe BrowserReplacementRecovery.CommittedUnavailable
      val active = accepted(await(db.persistence.capture(binding, Some(token), activate = true)))
      active.principal.nonEmpty shouldBe true
      accepted(await(db.replacementPersistence.replacementPending(held))) shouldBe false
      db.committedSessions shouldBe 2
    }
  }

  it should "recover an active successor with retained linkage even after the delivery deadline" in {
    val limits = BrowserPersistenceLimits(ceremonySeconds = 120, deliverySeconds = 45)
    Using.resource(fixture(limits, successorSessionSeconds = limits.ceremonySeconds + 60)) { db =>
      val (view, oldToken)       = login(db)
      val (ceremony, _, handoff) = prepare(db, view)
      val pendingDeadline       = db.clock.get().plusSeconds(limits.deliverySeconds)
      val token                 = await(db.persistence.deliver(handoff.completionId, binding)).get
      val active                = accepted(await(db.persistence.capture(binding, Some(token), activate = true)))
      for (time <- Seq(db.clock.get(), pendingDeadline.plusSeconds(1), ceremony.expiresAt.plusSeconds(1))) {
        db.clock.set(time)
        for (id <- Seq(Some(ceremony.id), None)) {
          val request = new BrowserReplacementRequest(binding, Some(token), id)
          accepted(await(db.replacementPersistence.recoverReplacement(request))) shouldBe
            BrowserReplacementRecovery.ActivateExistingCookie
          accepted(await(db.replacementPersistence.replacementPending(request))) shouldBe false
        }
        val retried = accepted(await(db.persistence.capture(binding, Some(token), activate = true)))
        retried.sameAuthority(active) shouldBe true
        accepted(await(db.replacementPersistence.recoverReplacement(
          new BrowserReplacementRequest(binding, Some(oldToken), Some(ceremony.id))
        ))) shouldBe BrowserReplacementRecovery.CommittedUnavailable
        await(db.replacementPersistence.recoverReplacement(
          new BrowserReplacementRequest(binding, Some(oldToken), None)
        )) shouldBe Left(BrowserFailure.Missing)
        await(db.persistence.deliver(handoff.completionId, binding)) shouldBe None
        db.committedSessions shouldBe 2
      }
      for (request <- Seq(
        new BrowserReplacementRequest(binding, Some(sessionToken("x" * 43)), Some(ceremony.id)),
        new BrowserReplacementRequest(bindingSecret("x" * 43), Some(token), Some(ceremony.id))
      )) {
        await(db.replacementPersistence.recoverReplacement(request)) shouldBe Left(BrowserFailure.Denied)
        await(db.replacementPersistence.replacementPending(request)) shouldBe Left(BrowserFailure.Denied)
      }
    }
  }

  it should "refuse a held pending successor at the pending deadline even with exhausted delivery material" in {
    val limits = BrowserPersistenceLimits(maxDeliveries = 1, ceremonySeconds = 120, deliverySeconds = 60)
    for (sessionSeconds <- Seq(30L, 300L)) Using.resource(fixture(limits, sessionSeconds)) { db =>
      val (view, oldToken)       = login(db)
      val (ceremony, _, handoff) = prepare(db, view)
      val pendingDeadline       = db.clock.get().plusSeconds(math.min(limits.deliverySeconds, sessionSeconds))
      // The public handoff keeps the ceremony upper bound even when the
      // stored reservation is shortened by the successor's lifetime.
      handoff.expiresAt shouldBe ceremony.expiresAt
      val token                 = await(db.persistence.deliver(handoff.completionId, binding)).get
      db.clock.set(pendingDeadline.minusNanos(1000))
      val held = new BrowserReplacementRequest(binding, Some(token), None)
      accepted(await(db.replacementPersistence.recoverReplacement(held))) shouldBe
        BrowserReplacementRecovery.ActivateExistingCookie
      accepted(await(db.replacementPersistence.replacementPending(held))) shouldBe true
      db.clock.set(pendingDeadline)
      for (credential <- Seq(oldToken, token); id <- Seq(Some(ceremony.id), None)) {
        val request = new BrowserReplacementRequest(binding, Some(credential), id)
        accepted(await(db.replacementPersistence.recoverReplacement(request))) shouldBe
          BrowserReplacementRecovery.CommittedUnavailable
        accepted(await(db.replacementPersistence.replacementPending(request))) shouldBe false
      }
      await(db.persistence.capture(binding, Some(token), activate = true)).isLeft shouldBe true
    }
  }

  it should "refuse active-cookie recovery after host revocation" in Using.resource(fixture()) { db =>
    val (ceremony, successor, token) = activateReplacement(db)
    db.revokeHost(successor)
    assertRecoveryUnavailable(db, ceremony, token)
  }

  it should "refuse active-cookie recovery at principal expiry" in Using.resource(fixture()) { db =>
    val (ceremony, successor, token) = activateReplacement(db)
    db.clock.set(successor.identity.principal.get.expiresAt)
    assertRecoveryUnavailable(db, ceremony, token)
  }

  it should "refuse active-cookie recovery after logout" in Using.resource(fixture()) { db =>
    val (ceremony, _, token) = activateReplacement(db)
    accepted(await(db.persistence.logout(binding, Some(token))))
    assertRecoveryUnavailable(db, ceremony, token)
  }

  it should "refuse active-cookie recovery after another session takes the slot" in Using.resource(fixture()) { db =>
    val (ceremony, successor, token) = activateReplacement(db)
    // An ordinary login advances the slot without revoking the old host
    // session, isolating the generation check from host validity.
    val next = accepted(await(db.prepare(accepted(await(db.persistence.begin(successor, "login"))))))
    val nextToken = await(db.persistence.deliver(next.completionId, binding)).get
    val nextIdentity = accepted(await(db.persistence.capture(binding, Some(nextToken), activate = true)))
    nextIdentity.generation shouldBe successor.identity.generation + 1
    nextIdentity.sessionId should not be successor.identity.sessionId
    assertRecoveryUnavailable(db, ceremony, token)
  }

  it should "report missing after maintenance reaps replacement linkage" in {
    val limits = BrowserPersistenceLimits(retention = BrowserRetentionPolicy(historySeconds = 3600))
    Using.resource(fixture(limits, successorSessionSeconds = 90)) { db =>
      val (view, oldToken)       = login(db)
      val (ceremony, _, handoff) = prepare(db, view)
      val token                 = await(db.persistence.deliver(handoff.completionId, binding)).get
      val active                = accepted(await(db.persistence.capture(binding, Some(token), activate = true)))
      val latestExpiry =
        Seq(ceremony.expiresAt, view.identity.principal.get.expiresAt, active.principal.get.expiresAt).max
      db.clock.set(latestExpiry.plusSeconds(limits.retention.historySeconds + 1))
      await(db.persistence.maintenance())
      for (credential <- Seq(oldToken, token); id <- Seq(Some(ceremony.id), None)) {
        val request = new BrowserReplacementRequest(binding, Some(credential), id)
        await(db.replacementPersistence.recoverReplacement(request)) shouldBe Left(BrowserFailure.Missing)
        accepted(await(db.replacementPersistence.replacementPending(request))) shouldBe false
      }
    }
  }

  it should "discover consecutive replacements without a handle while retaining the same committed successor" in Using
    .resource(fixture(BrowserPersistenceLimits(maxDeliveries = 2))) { db =>
      val (initial, initialToken) = login(db)
      var view                    = initial
      var token                   = initialToken
      for (index <- 1 to 3) {
        val predecessor = view
        val ceremony    = accepted(await(db.replacementPersistence.beginReplacement(view, "replace-factor")))
        val handoff = accepted(
          await(db.prepareReplacement(ceremony, invocation(view, 100L + index), view.identity.sessionId.get))
        )
        val request = new BrowserReplacementRequest(binding, Some(token), None)
        // Discovery must remain read-only, and prior activated lineage must not
        // turn the current reservation into an ambiguous recovery request.
        accepted(await(db.replacementPersistence.replacementPending(request))) shouldBe true
        accepted(await(db.replacementPersistence.replacementPending(request))) shouldBe true
        db.committedSessions shouldBe index + 1
        await(db.persistence.authorize(predecessor)).isLeft shouldBe true
        val delivery = accepted(await(db.replacementPersistence.recoverReplacement(request))) match {
          case BrowserReplacementRecovery.Deliver(value) => value
          case other                                     => fail(s"Expected chained replacement delivery: $other")
        }
        delivery.completionId shouldBe handoff.completionId
        token = accepted(await(db.replacementPersistence.deliverReplacement(request, delivery)))
        val held = new BrowserReplacementRequest(binding, Some(token), None)
        if (index == 3) {
          // The budget is two deliveries: the replacement's and one more; a third is refused.
          await(db.persistence.deliver(handoff.completionId, binding)).nonEmpty shouldBe true
          await(db.persistence.deliver(handoff.completionId, binding)) shouldBe None
          accepted(await(db.replacementPersistence.recoverReplacement(request))) shouldBe
            BrowserReplacementRecovery.CommittedUnavailable
        }
        accepted(await(db.replacementPersistence.replacementPending(held))) shouldBe true
        accepted(await(db.replacementPersistence.recoverReplacement(held))) shouldBe
          BrowserReplacementRecovery.ActivateExistingCookie
        val active = accepted(await(db.persistence.capture(binding, Some(token), activate = true)))
        active.sessionId should not be predecessor.identity.sessionId
        view = accepted(await(db.persistence.claim(active, viewId, connection(10L + index), existingOnly = true)))
        accepted(await(db.successorCompletion(view))).successorSessionId shouldBe active.sessionId.get
        accepted(await(db.replacementPersistence.replacementPending(held))) shouldBe false
        accepted(await(db.replacementPersistence.recoverReplacement(held))) shouldBe
          BrowserReplacementRecovery.ActivateExistingCookie
        accepted(await(db.replacementPersistence.recoverReplacement(
          new BrowserReplacementRequest(binding, Some(token), Some(ceremony.id))
        ))) shouldBe BrowserReplacementRecovery.ActivateExistingCookie
        accepted(await(db.persistence.capture(binding, Some(token), activate = true)))
          .sameAuthority(active) shouldBe true
        await(db.persistence.release(predecessor))
        await(db.persistence.authorize(view)).isRight shouldBe true
        db.committedSessions shouldBe index + 1
      }
    }

  it should "retain committed disposition after expiry or logout without reviving old prepared completions" in Using
    .resource(fixture()) { db =>
      val (view, oldToken) = login(db)
      val competing        = accepted(await(db.prepare(accepted(await(db.persistence.begin(view, "ordinary-login"))))))
      val (_, _, handoff)  = prepare(db, view)
      await(db.persistence.deliver(competing.completionId, binding)) shouldBe None
      val request = new BrowserReplacementRequest(binding, Some(oldToken), Some(handoff.ceremonyId))
      db.clock.set(handoff.expiresAt)
      await(db.persistence.maintenance())
      accepted(
        await(db.replacementPersistence.recoverReplacement(request))
      ) shouldBe BrowserReplacementRecovery.CommittedUnavailable
      await(db.persistence.deliver(competing.completionId, binding)) shouldBe None
      await(db.persistence.capture(binding, None, activate = false)).isLeft shouldBe true
      accepted(await(db.persistence.logout(binding, Some(oldToken))))
      accepted(
        await(db.replacementPersistence.recoverReplacement(request))
      ) shouldBe BrowserReplacementRecovery.CommittedUnavailable
      await(db.persistence.capture(binding, Some(oldToken), activate = true)).isLeft shouldBe true
      accepted(await(db.persistence.capture(binding, None, activate = false))).principal shouldBe None
    }

  it should "roll back replacement effects and reconcile failure without replaying its proof" in Using.resource(
    fixture()
  ) { db =>
    val (view, oldToken) = login(db)
    val ceremony         = accepted(await(db.replacementPersistence.beginReplacement(view, "replace-factor")))
    val call             = invocation(view)
    await(db.prepareReplacement(ceremony, call, view.identity.sessionId.get, fail = true)).isLeft shouldBe true
    db.committedSessions shouldBe 1
    await(db.persistence.authorize(view)).isRight shouldBe true
    val request = new BrowserReplacementRequest(binding, Some(oldToken), Some(ceremony.id))
    accepted(
      await(db.replacementPersistence.recoverReplacement(request))
    ) shouldBe BrowserReplacementRecovery.NotCommitted
    await(db.prepareReplacement(ceremony, call, view.identity.sessionId.get)).isLeft shouldBe true
    db.committedSessions shouldBe 1
  }

  it should "resume an uncommitted ceremony only under the current physical owner without refreshing proof facts" in Using
    .resource(fixture()) { db =>
      val (view, _) = login(db)
      val ceremony  = accepted(await(db.replacementPersistence.beginReplacement(view, "replace-factor")))
      val challenge = BrowserChallenge("subject", 7L, 1L, "original-proof")
      val bound     = accepted(await(db.replacementPersistence.bindReplacementChallenge(ceremony, challenge)))
      val next      = accepted(await(db.persistence.claim(view.identity, viewId, connection(3), existingOnly = true)))
      val resumed   = accepted(await(db.replacementPersistence.resumeReplacement(next, ceremony.id, ceremony.purpose)))
      resumed.expiresAt shouldBe bound.expiresAt
      resumed.challenge shouldBe bound.challenge
      await(db.prepareReplacement(bound, invocation(view), view.identity.sessionId.get)).isLeft shouldBe true
      await(db.prepareReplacement(resumed, invocation(next), next.identity.sessionId.get)).isRight shouldBe true
      db.committedSessions shouldBe 2
    }

  it should "free replacement successor ownership on logout so a new page can claim immediately" in Using
    .resource(fixture(BrowserPersistenceLimits(activeViewsPerBinding = 1))) { db =>
      val (_, successor, token) = activateReplacement(db)
      // Provider-level logout occurs without any prior transport release or idle sweep.
      accepted(await(db.persistence.logout(binding, Some(token))))
      val anonymous = accepted(await(db.persistence.capture(binding, None, activate = false)))
      val fresh = accepted(
        await(
          db.persistence.claim(
            anonymous,
            Qsid.of("replacement-device", "fresh-after-successor-logout"),
            connection(4),
            existingOnly = false
          )
        )
      )
      await(db.persistence.release(successor))
      await(db.persistence.authorize(fresh)).isRight shouldBe true
    }
}
