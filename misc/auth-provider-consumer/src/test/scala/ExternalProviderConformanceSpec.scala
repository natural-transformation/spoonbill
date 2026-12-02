package authconsumer

import java.time.Instant
import java.util.{Base64, UUID}
import java.util.concurrent.{CountDownLatch, TimeUnit}
import java.util.concurrent.atomic.{AtomicLong, AtomicReference}
import scala.concurrent.{Await, ExecutionContext, Future, Promise}
import scala.concurrent.duration.*
import scala.util.{Try, Using}
import spoonbill.Qsid
import spoonbill.auth.*
import spoonbill.auth.testkit.{BrowserPersistenceConformance, BrowserReplacementConformance, BrowserTestSecrets}
import spoonbill.core.auth.{
  BrowserChallenge,
  BrowserConfiguration,
  BrowserPersistenceLimits,
  BrowserProviderScope,
  BrowserRetentionPolicy,
  CeremonyId,
  HostPrincipal
}
import spoonbill.core.security.Identifiers.ConnectionId
import spoonbill.effect.Effect
import spoonbill.security.CredentialVault
import spoonbill.security.transaction.{OperationError, OperationProtocolException, TransactionFailure}
import spoonbill.server.BrowserSessionToken

/**
 * Runs every ordinary and replacement conformance law from outside
 * `spoonbill.*` against an independently implemented provider, plus explicit
 * regression tests for host-write rollback, collision rejection, deadline
 * rechecks, revoked recovery/delivery, callback reentry, idle refresh,
 * reclamation/limits, continuation selection, decorator hiding, and vault AAD.
 */
final class ExternalProviderConformanceSpec extends BrowserReplacementConformance {
  private given ExecutionContext            = ExecutionContext.global
  private given Effect[Future]              = Effect.futureEffect
  private def await[A](value: Future[A]): A = Await.result(value, 5.seconds)
  private def spawnWorker[A](name: String)(body: => A): (Thread, Promise[A]) = {
    val done = Promise[A]()
    val worker = new Thread((() => { done.complete(Try(body)); () }): Runnable, name)
    worker.setDaemon(true)
    worker.start()
    (worker, done)
  }
  private def stopWorker(worker: Thread): Unit =
    if (worker != null && worker.isAlive) {
      worker.interrupt()
      worker.join(2000L)
    }

  private final case class HostState(
    sessions: Map[UUID, HostPrincipal[String]] = Map.empty,
    revoked: Set[UUID] = Set.empty,
    auditWrites: Int = 0
  )

  private final class OutsideFixture(
    limits: BrowserPersistenceLimits = BrowserPersistenceLimits(),
    successorSessionSeconds: Long = 300L
  ) extends BrowserReplacementConformance.Fixture {
    val clock                  = new AtomicReference(BrowserPersistenceConformance.start)
    private val ids            = new AtomicLong()
    def nextId(): UUID         = new UUID(0L, ids.incrementAndGet())
    val onSeal                 = new AtomicReference[() => Unit](() => ())
    val onOpen                 = new AtomicReference[() => Unit](() => ())
    private val rawVault       = CredentialVault.aesGcm(Array.tabulate[Byte](32)(i => (i + 11).toByte))
    private val vault = new CredentialVault {
      def seal(plaintext: Array[Byte], associatedData: Array[Byte]): Array[Byte] = {
        val result = rawVault.seal(plaintext, associatedData)
        onSeal.getAndSet(() => ())()
        result
      }
      def open(ciphertext: Array[Byte], associatedData: Array[Byte]): Array[Byte] = {
        onOpen.getAndSet(() => ())()
        rawVault.open(ciphertext, associatedData)
      }
    }

    val persistence: ExternalBrowserPersistence[HostState, String] =
      new ExternalBrowserPersistence[HostState, String](
        HostState(),
        new ExternalBrowserPersistence.Host[HostState, String] {
          def resolve(state: HostState, id: UUID, now: Instant): Option[HostPrincipal[String]] =
            if (state.revoked.contains(id)) None else state.sessions.get(id)
        },
        () => clock.get(),
        () => nextId(),
        vault,
        limits
      )

    def stage(
      tx: ExternalBrowserPersistence.Transaction[HostState],
      sessionSeconds: Long,
      sessionId: UUID = nextId()
    ): HostSessionPrepared = {
      val hostDeadline  = clock.get().plusSeconds(math.max(sessionSeconds, 300L))
      val browserExpiry = clock.get().plusSeconds(sessionSeconds)
      tx.modify(s =>
        s.copy(
          sessions = s.sessions.updated(sessionId, HostPrincipal("name", "subject", 1L, 1L, hostDeadline)),
          auditWrites = s.auditWrites + 1
        )
      )
      val bytes = Array.tabulate[Byte](32)(index => (index + nextId().getLeastSignificantBits).toByte)
      val token =
        BrowserSessionToken.fromString(Base64.getUrlEncoder.withoutPadding().encodeToString(bytes)).toOption.get
      new HostSessionPrepared(sessionId, nextId(), browserExpiry, token)
    }

    def prepare(
      ceremony: BrowserCeremony,
      fail: Boolean = false
    ): Future[Either[TransactionFailure, CommittedAuthentication]] = persistence.prepare(ceremony) { tx =>
      val prepared = stage(tx, sessionSeconds = 300L)
      if (fail) throw new OperationProtocolException(OperationError.HostDenied)
      prepared
    }

    def prepareReplacement(
      ceremony: BrowserReplacementCeremony,
      invocation: BrowserReplacementInvocation,
      predecessorSessionId: UUID,
      fail: Boolean = false
    ): Future[Either[TransactionFailure, CommittedReplacement]] =
      persistence.prepareReplacement(ceremony, invocation) { tx =>
        val prepared = stage(tx, sessionSeconds = successorSessionSeconds)
        tx.modify(s => s.copy(revoked = s.revoked + predecessorSessionId))
        if (fail) throw new OperationProtocolException(OperationError.HostDenied)
        prepared
      }

    def successorCompletion(view: BrowserView[String]): Future[Either[TransactionFailure, VerifiedSuccessorCompletion]] =
      persistence.withSuccessorCompletion(view)((_, completion) => completion)

    def revokeHost(view: BrowserView[String]): Unit =
      view.identity.sessionId.foreach(id => persistence.mutateHost(s => s.copy(revoked = s.revoked + id)))

    def committedSessions: Int                   = persistence.hostSnapshot.sessions.size
    def deliveryMaterials: Long                  = persistence.deliveryMaterialCount
    def exhaustedRecoveryFailure: BrowserFailure = BrowserFailure.Used
    def seedViewEpoch(view: BrowserView[String], epoch: Long): Unit = persistence.seedViewEpoch(view.qsid, epoch)
    def storedViewOwnership(view: BrowserView[String]): Option[(Long, Boolean)] = persistence.storedViewOwnership(view.qsid)
    def close(): Unit = await(persistence.close())
  }

  protected def fixture(): BrowserReplacementConformance.Fixture = new OutsideFixture
  override protected def fixture(limits: BrowserPersistenceLimits): BrowserReplacementConformance.Fixture =
    new OutsideFixture(limits)
  override protected def fixture(
    limits: BrowserPersistenceLimits,
    successorSessionSeconds: Long
  ): BrowserReplacementConformance.Fixture =
    new OutsideFixture(limits, successorSessionSeconds)

  "An independent external provider" should "roll back denied host writes and honor replacement decorators" in
    Using.resource(new OutsideFixture) { db =>
      val binding = BrowserPersistenceConformance.binding
      val qsid    = Qsid.of("external-device", "external-view")
      val anonId  = await(db.persistence.capture(binding, None, activate = false)).toOption.get
      val anon    = await(db.persistence.claim(anonId, qsid, ConnectionId.fromUuid(new UUID(1L, 1L)), existingOnly = false)).toOption.get

      val deniedOrdinary = await(db.persistence.begin(anon, "login")).toOption.get
      await(db.prepare(deniedOrdinary, fail = true)) shouldBe Left(TransactionFailure.Rejected(OperationError.HostDenied))
      db.persistence.hostSnapshot.auditWrites shouldBe 0
      db.committedSessions shouldBe 0
      db.deliveryMaterials shouldBe 0L

      val ordinary = await(db.persistence.begin(anon, "login")).toOption.get
      val receipt  = await(db.prepare(ordinary)).toOption.get
      val token    = await(db.persistence.deliver(receipt.completionId, binding)).get
      val active   = await(db.persistence.capture(binding, Some(token), activate = true)).toOption.get
      val view     = await(db.persistence.claim(active, qsid, ConnectionId.fromUuid(new UUID(1L, 2L)), existingOnly = true)).toOption.get
      db.persistence.hostSnapshot.auditWrites shouldBe 1
      db.committedSessions shouldBe 1

      val config = BrowserConfiguration.create(BrowserProviderScope("spoonbill", "session"), Set("https://example.test")).toOption.get
      val hidingDecorator = new BrowserPersistence[Future, String] {
        export db.persistence.{scope, capabilities, accepts, capture, claim, authorize, release, begin, bindChallenge,
          resume, pending, recover, deliver, logout, maintenance, close}
        def replacement: Option[BrowserReplacementCapability[Future, String]] = None
      }
      val hiddenBrowser = new BrowserAuthentication[Future, String, String](
        hidingDecorator,
        BrowserPresentation(() => "fresh", (_, _) => true, (s, _, _) => s),
        config,
        clock = () => db.clock.get()
      )
      val fullBrowser = new BrowserAuthentication[Future, String, String](
        db.persistence,
        BrowserPresentation(() => "fresh", (_, _) => true, (s, _, _) => s),
        config,
        clock = () => db.clock.get()
      )
      try {
        val id = CeremonyId(new UUID(0L, 99L))
        intercept[IllegalArgumentException](hiddenBrowser.recoverReplacementOutcome(id))
        fullBrowser.recoverReplacementOutcome(id) should not be null
        await(db.persistence.authorize(view)).isRight shouldBe true
      } finally {
        await(hiddenBrowser.close())
        await(fullBrowser.close())
      }
    }

  it should "reject reused host session IDs atomically while keeping the original session intact" in
    Using.resource(new OutsideFixture) { db =>
      val binding = BrowserPersistenceConformance.binding
      val qsid    = Qsid.of("reuse-device", "reuse-view")
      val anonId  = await(db.persistence.capture(binding, None, activate = false)).toOption.get
      val anon    = await(db.persistence.claim(anonId, qsid, ConnectionId.fromUuid(new UUID(2L, 1L)), existingOnly = false)).toOption.get
      val first   = await(db.persistence.begin(anon, "login")).toOption.get
      val receipt = await(db.prepare(first)).toOption.get
      val token   = await(db.persistence.deliver(receipt.completionId, binding)).get
      val active  = await(db.persistence.capture(binding, Some(token), activate = true)).toOption.get
      val view    = await(db.persistence.claim(active, qsid, ConnectionId.fromUuid(new UUID(2L, 2L)), existingOnly = true)).toOption.get
      val existingId = active.sessionId.get

      val second = await(db.persistence.begin(view, "login")).toOption.get
      await(db.persistence.prepare(second) { tx =>
        db.stage(tx, sessionSeconds = 300L, sessionId = existingId)
      }) shouldBe Left(TransactionFailure.Rejected(OperationError.CapacityOrConflict))
      db.persistence.hostSnapshot.auditWrites shouldBe 1
      db.deliveryMaterials shouldBe 0L
      await(db.persistence.authorize(view)).isRight shouldBe true
    }

  it should "reject ordinary preparation if the clock reaches the ceremony deadline during the callback" in
    Using.resource(new OutsideFixture) { db =>
      val binding  = BrowserPersistenceConformance.binding
      val qsid     = Qsid.of("deadline-device", "deadline-view")
      val anonId   = await(db.persistence.capture(binding, None, activate = false)).toOption.get
      val anon     = await(db.persistence.claim(anonId, qsid, ConnectionId.fromUuid(new UUID(3L, 1L)), existingOnly = false)).toOption.get
      val ceremony = await(db.persistence.begin(anon, "login")).toOption.get
      await(db.persistence.prepare(ceremony) { tx =>
        val prepared = db.stage(tx, sessionSeconds = 300L)
        db.clock.set(ceremony.expiresAt)
        prepared
      }) shouldBe Left(TransactionFailure.Rejected(OperationError.Expired))
      db.committedSessions shouldBe 0
      db.persistence.hostSnapshot.auditWrites shouldBe 0
      db.deliveryMaterials shouldBe 0L
    }

  it should "refuse recovery and direct delivery for a host-revoked prepared session without spending delivery budget" in
    Using.resource(new OutsideFixture(BrowserPersistenceLimits(maxDeliveries = 1))) { db =>
      val binding  = BrowserPersistenceConformance.binding
      val qsid     = Qsid.of("revoked-device", "revoked-view")
      val anonId   = await(db.persistence.capture(binding, None, activate = false)).toOption.get
      val anon     = await(db.persistence.claim(anonId, qsid, ConnectionId.fromUuid(new UUID(4L, 1L)), existingOnly = false)).toOption.get
      val ceremony = await(db.persistence.begin(anon, "login")).toOption.get
      val receipt  = await(db.prepare(ceremony)).toOption.get
      val preparedId = db.persistence.hostSnapshot.sessions.keys.head
      db.persistence.mutateHost(s => s.copy(revoked = s.revoked + preparedId))
      await(db.persistence.recover(anon, ceremony.id)) shouldBe Left(BrowserFailure.Denied)
      await(db.persistence.deliver(receipt.completionId, binding)) shouldBe None
      // Budget stays intact on rejection: unrevoking still allows the single delivery.
      db.deliveryMaterials shouldBe 1L
      db.persistence.mutateHost(s => s.copy(revoked = s.revoked - preparedId))
      await(db.persistence.deliver(receipt.completionId, binding)).isDefined shouldBe true
      db.deliveryMaterials shouldBe 0L
    }

  it should "refuse nested provider calls inside a host callback and keep predecessor authorized on rollback" in
    Using.resource(new OutsideFixture) { db =>
      val binding  = BrowserPersistenceConformance.binding
      val qsid     = Qsid.of("reentry-device", "reentry-view")
      val anonId   = await(db.persistence.capture(binding, None, activate = false)).toOption.get
      val anon     = await(db.persistence.claim(anonId, qsid, ConnectionId.fromUuid(new UUID(5L, 1L)), existingOnly = false)).toOption.get
      val ceremony = await(db.persistence.begin(anon, "login")).toOption.get
      await(db.persistence.prepare(ceremony) { tx =>
        db.stage(tx, sessionSeconds = 300L)
        db.persistence.logout(binding, None)
        throw new OperationProtocolException(OperationError.HostDenied)
      }) shouldBe Left(TransactionFailure.Rejected(OperationError.TransactionRequired))
      db.committedSessions shouldBe 0
      db.persistence.hostSnapshot.auditWrites shouldBe 0
      await(db.persistence.authorize(anon)).isRight shouldBe true
    }

  it should "refresh active views across idle intervals and expire genuinely idle views" in
    Using.resource(new OutsideFixture(BrowserPersistenceLimits(retention = BrowserRetentionPolicy(idleViewSeconds = 10)))) { db =>
      val binding = BrowserPersistenceConformance.binding
      val qsid    = Qsid.of("idle-device", "idle-view")
      val anonId  = await(db.persistence.capture(binding, None, activate = false)).toOption.get
      val view    = await(db.persistence.claim(anonId, qsid, ConnectionId.fromUuid(new UUID(6L, 1L)), existingOnly = false)).toOption.get
      for (step <- 1 to 3) {
        db.clock.set(BrowserPersistenceConformance.start.plusSeconds(step * 6L))
        await(db.persistence.authorize(view)).isRight shouldBe true
      }
      db.clock.set(BrowserPersistenceConformance.start.plusSeconds(18L + 10L))
      await(db.persistence.authorize(view)).isLeft shouldBe true
    }

  it should "reclaim idle bindings and enforce replacement ceremony and delivery material limits" in {
    val limits = BrowserPersistenceLimits(
      retainedBindings = 1,
      anonymousBindings = 1,
      retainedCeremonies = 2,
      ceremoniesPerBinding = 1,
      deliveryMaterials = 1,
      retention = BrowserRetentionPolicy(idleBindingSeconds = 10, idleViewSeconds = 10, historySeconds = 10)
    )
    Using.resource(new OutsideFixture(limits)) { db =>
      val firstBinding  = BrowserPersistenceConformance.binding
      val secondBinding = BrowserTestSecrets.bindingSecret("c" * 43)
      await(db.persistence.capture(firstBinding, None, activate = false)).isRight shouldBe true
      await(db.persistence.capture(secondBinding, None, activate = false)) shouldBe Left(BrowserFailure.Capacity)
      db.clock.set(BrowserPersistenceConformance.start.plusSeconds(10))
      await(db.persistence.maintenance())
      val second = await(db.persistence.capture(secondBinding, None, activate = false)).toOption.get
      second.generation shouldBe 1L

      val qsid = Qsid.of("cap-device", "cap-view")
      val anon = await(db.persistence.claim(second, qsid, ConnectionId.fromUuid(new UUID(7L, 1L)), existingOnly = false)).toOption.get
      val c1   = await(db.persistence.begin(anon, "login")).toOption.get
      await(db.persistence.begin(anon, "login")) shouldBe Left(BrowserFailure.Capacity)
      val receipt = await(db.prepare(c1)).toOption.get
      db.deliveryMaterials shouldBe 1L
      val token  = await(db.persistence.deliver(receipt.completionId, secondBinding)).get
      val active = await(db.persistence.capture(secondBinding, Some(token), activate = true)).toOption.get
      val view   = await(db.persistence.claim(active, qsid, ConnectionId.fromUuid(new UUID(7L, 2L)), existingOnly = true)).toOption.get
      // Existing ceremony record still consumes ceremoniesPerBinding = 1 until history expires.
      await(db.persistence.beginReplacement(view, "rotate")) shouldBe Left(BrowserFailure.Capacity)
    }

    Using.resource(new OutsideFixture(BrowserPersistenceLimits(deliveryMaterials = 1))) { db =>
      val binding = BrowserPersistenceConformance.binding
      val qsid    = Qsid.of("mat-device", "mat-view")
      val anonId  = await(db.persistence.capture(binding, None, activate = false)).toOption.get
      val anon    = await(db.persistence.claim(anonId, qsid, ConnectionId.fromUuid(new UUID(8L, 1L)), existingOnly = false)).toOption.get
      val c1      = await(db.persistence.begin(anon, "login")).toOption.get
      val c2      = await(db.persistence.begin(anon, "login")).toOption.get
      await(db.prepare(c1)).isRight shouldBe true
      await(db.prepare(c2)) shouldBe Left(TransactionFailure.Rejected(OperationError.CapacityExceeded))
    }
  }

  it should "select only resumable continuations deterministically in pending" in
    Using.resource(new OutsideFixture(BrowserPersistenceLimits(maxDeliveries = 1))) { db =>
      val binding = BrowserPersistenceConformance.binding
      val qsid    = Qsid.of("pending-device", "pending-view")
      val anonId  = await(db.persistence.capture(binding, None, activate = false)).toOption.get
      val anon    = await(db.persistence.claim(anonId, qsid, ConnectionId.fromUuid(new UUID(9L, 1L)), existingOnly = false)).toOption.get

      // Unchallenged ceremony must not appear as pending.
      val unchallenged = await(db.persistence.begin(anon, "login")).toOption.get
      await(db.persistence.pending(anon)) shouldBe Right(None)

      // Exhausted committed ceremony must not displace a live challenge.
      val exhausted = await(db.persistence.begin(anon, "login")).toOption.get
      val receipt   = await(db.prepare(exhausted)).toOption.get
      await(db.persistence.deliver(receipt.completionId, binding)).isDefined shouldBe true
      await(db.persistence.pending(anon)) shouldBe Right(None)

      // Actionable challenged ceremony is selected even alongside the ineligible records above.
      val challenged = await(db.persistence.bindChallenge(unchallenged, BrowserChallenge("subject", 1L, 1L, "proof"))).toOption.get
      val continuation = await(db.persistence.pending(anon)).toOption.get
      continuation.map(_.id) shouldBe Some(challenged.id)
      continuation.map(_.preparationPending) shouldBe Some(false)
    }

  it should "reject ordinary and replacement preparation if vault sealing crosses the effective deadline" in {
    val limits = BrowserPersistenceLimits(ceremonySeconds = 120, deliverySeconds = 45)
    Using.resource(new OutsideFixture(limits)) { db =>
      val binding  = BrowserPersistenceConformance.binding
      val qsid     = Qsid.of("seal-device", "seal-view")
      val anonId   = await(db.persistence.capture(binding, None, activate = false)).toOption.get
      val anon     = await(db.persistence.claim(anonId, qsid, ConnectionId.fromUuid(new UUID(10L, 1L)), existingOnly = false)).toOption.get

      val ordinary = await(db.persistence.begin(anon, "login")).toOption.get
      val ordinaryDeadline = db.clock.get().plusSeconds(limits.deliverySeconds)
      db.onSeal.set(() => db.clock.set(ordinaryDeadline))
      await(db.prepare(ordinary)) shouldBe Left(TransactionFailure.Rejected(OperationError.Expired))
      db.committedSessions shouldBe 0
      db.persistence.hostSnapshot.auditWrites shouldBe 0
      db.deliveryMaterials shouldBe 0L

      // Now complete an ordinary login cleanly, then cross the replacement deadline during vault sealing.
      val okOrdinary = await(db.persistence.begin(anon, "login")).toOption.get
      val receipt    = await(db.prepare(okOrdinary)).toOption.get
      val token      = await(db.persistence.deliver(receipt.completionId, binding)).get
      val active     = await(db.persistence.capture(binding, Some(token), activate = true)).toOption.get
      val view       = await(db.persistence.claim(active, qsid, ConnectionId.fromUuid(new UUID(10L, 2L)), existingOnly = true)).toOption.get
      db.committedSessions shouldBe 1

      val rep = await(db.persistence.beginReplacement(view, "rotate")).toOption.get
      val repDeadline = db.clock.get().plusSeconds(limits.deliverySeconds)
      db.onSeal.set(() => db.clock.set(repDeadline))
      await(db.prepareReplacement(rep, replacementInvocation(view), view.identity.sessionId.get)) shouldBe
        Left(TransactionFailure.Rejected(OperationError.Expired))
      db.committedSessions shouldBe 1
      db.persistence.hostSnapshot.auditWrites shouldBe 1
      db.deliveryMaterials shouldBe 0L
      await(db.persistence.authorize(view)).isRight shouldBe true
    }
  }

  it should "enforce pendingJobs before waiting for the transaction monitor without consuming the second ceremony" in
    Using.resource(new OutsideFixture(BrowserPersistenceLimits(pendingJobs = 1))) { db =>
      val binding = BrowserPersistenceConformance.binding
      val qsid    = Qsid.of("jobs-device", "jobs-view")
      val anonId  = await(db.persistence.capture(binding, None, activate = false)).toOption.get
      val anon    = await(db.persistence.claim(anonId, qsid, ConnectionId.fromUuid(new UUID(11L, 1L)), existingOnly = false)).toOption.get
      val first   = await(db.persistence.begin(anon, "login")).toOption.get
      val second  = await(db.persistence.begin(anon, "login")).toOption.get
      val entered = new CountDownLatch(1)
      val release = new CountDownLatch(1)
      val (prepareWorker, prepareDone) = spawnWorker("pending-jobs-prepare") {
        await(db.persistence.prepare(first) { tx =>
          val prepared = db.stage(tx, sessionSeconds = 300L)
          entered.countDown()
          if (!release.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("Missing release")
          prepared
        })
      }
      try {
        entered.await(5, TimeUnit.SECONDS) shouldBe true
        await(db.prepare(second)) shouldBe Left(TransactionFailure.Rejected(OperationError.CapacityExceeded))
        release.countDown()
        await(prepareDone.future).isRight shouldBe true
        await(db.prepare(second)).isRight shouldBe true
        db.committedSessions shouldBe 2
      } finally {
        release.countDown()
        stopWorker(prepareWorker)
      }
    }

  it should "preserve ordinary logout view ownership while replacement successor logout frees it" in
    Using.resource(new OutsideFixture(BrowserPersistenceLimits(activeViewsPerBinding = 1))) { db =>
      val binding = BrowserPersistenceConformance.binding
      val qsid    = Qsid.of("logout-device", "logout-view")
      val anonId  = await(db.persistence.capture(binding, None, activate = false)).toOption.get
      val anon    = await(db.persistence.claim(anonId, qsid, ConnectionId.fromUuid(new UUID(12L, 1L)), existingOnly = false)).toOption.get
      val receipt = await(db.prepare(await(db.persistence.begin(anon, "login")).toOption.get)).toOption.get
      val token   = await(db.persistence.deliver(receipt.completionId, binding)).get
      val active  = await(db.persistence.capture(binding, Some(token), activate = true)).toOption.get
      await(db.persistence.claim(active, qsid, ConnectionId.fromUuid(new UUID(12L, 2L)), existingOnly = true)).isRight shouldBe true
      await(db.persistence.logout(binding, Some(token))).isRight shouldBe true
      val freshAnon = await(db.persistence.capture(binding, None, activate = false)).toOption.get
      await(
        db.persistence.claim(
          freshAnon,
          Qsid.of("logout-device", "other-view"),
          ConnectionId.fromUuid(new UUID(12L, 3L)),
          existingOnly = false
        )
      ) shouldBe Left(BrowserFailure.Capacity)
    }

  it should "reject replacement publication if the captured predecessor expires during vault sealing" in {
    val limits = BrowserPersistenceLimits(ceremonySeconds = 120, deliverySeconds = 45)
    Using.resource(new OutsideFixture(limits, successorSessionSeconds = 300L)) { db =>
      val binding = BrowserPersistenceConformance.binding
      val qsid    = Qsid.of("pred-exp-device", "pred-exp-view")
      val anonId  = await(db.persistence.capture(binding, None, activate = false)).toOption.get
      val anon    = await(db.persistence.claim(anonId, qsid, ConnectionId.fromUuid(new UUID(13L, 1L)), existingOnly = false)).toOption.get

      // Predecessor expires at start + 300s (both host and browser session).
      val receipt = await(db.prepare(await(db.persistence.begin(anon, "login")).toOption.get)).toOption.get
      val token   = await(db.persistence.deliver(receipt.completionId, binding)).get
      val active  = await(db.persistence.capture(binding, Some(token), activate = true)).toOption.get
      val view    = await(db.persistence.claim(active, qsid, ConnectionId.fromUuid(new UUID(13L, 2L)), existingOnly = true)).toOption.get
      val predecessorExpiry = view.identity.principal.get.expiresAt
      db.committedSessions shouldBe 1

      // Begin replacement 10s before predecessor expiry so ceremony (+120s),
      // delivery (+45s) and successor (+300s) all outlive the predecessor.
      db.clock.set(predecessorExpiry.minusSeconds(10))
      val rep = await(db.persistence.beginReplacement(view, "rotate")).toOption.get
      db.onSeal.set(() => db.clock.set(predecessorExpiry))
      await(db.prepareReplacement(rep, replacementInvocation(view), view.identity.sessionId.get)) shouldBe
        Left(TransactionFailure.Rejected(OperationError.Expired))
      db.committedSessions shouldBe 1
      db.persistence.hostSnapshot.revoked shouldBe empty
      db.persistence.hostSnapshot.auditWrites shouldBe 1
      db.deliveryMaterials shouldBe 0L
    }
  }

  it should "reject same-thread close from inside delivery while still draining cross-thread shutdown" in
    Using.resource(new OutsideFixture(BrowserPersistenceLimits(pendingJobs = 1))) { db =>
      val binding  = BrowserPersistenceConformance.binding
      val qsid     = Qsid.of("close-device", "close-view")
      val anonId   = await(db.persistence.capture(binding, None, activate = false)).toOption.get
      val anon     = await(db.persistence.claim(anonId, qsid, ConnectionId.fromUuid(new UUID(14L, 1L)), existingOnly = false)).toOption.get
      val ceremony = await(db.persistence.begin(anon, "login")).toOption.get
      val receipt  = await(db.prepare(ceremony)).toOption.get

      // 1. Reentrant close() from CredentialVault.open runs on its own interruptible worker
      // so any regression back to self-deadlock fails within the test timeout.
      val reentrantError = new AtomicReference(Option.empty[OperationError])
      db.onOpen.set { () =>
        val error = intercept[OperationProtocolException](db.persistence.close())
        reentrantError.set(Some(error.error))
      }
      val (deliveryWorker, deliveryDone) = spawnWorker("reentrant-delivery") {
        await(db.persistence.deliver(receipt.completionId, binding))
      }
      try {
        await(deliveryDone.future).isDefined shouldBe true
        reentrantError.get() shouldBe Some(OperationError.TransactionRequired)
        // Provider remains usable after the refused reentrant close.
        await(db.persistence.authorize(anon)).isRight shouldBe true
      } finally stopWorker(deliveryWorker)

      // 2. Cross-thread close() runs on dedicated workers (independent of ExecutionContext.global)
      // and waits for an already admitted callback to drain.
      val second  = await(db.persistence.begin(anon, "login")).toOption.get
      val entered = new CountDownLatch(1)
      val release = new CountDownLatch(1)
      val (prepareWorker, prepareDone) = spawnWorker("shutdown-prepare") {
        await(db.persistence.prepare(second) { tx =>
          val prepared = db.stage(tx, sessionSeconds = 300L)
          entered.countDown()
          if (!release.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("Missing release")
          prepared
        })
      }
      var closeWorker: Thread = null
      try {
        entered.await(5, TimeUnit.SECONDS) shouldBe true
        val (worker, closeDone) = spawnWorker("shutdown-close") {
          await(db.persistence.close())
        }
        closeWorker = worker
        // Wait until close() has entered the closing state and rejects new operations.
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (await(db.persistence.authorize(anon)) != Left(BrowserFailure.Closed) && System.nanoTime() < deadline)
          Thread.sleep(5)
        await(db.persistence.authorize(anon)) shouldBe Left(BrowserFailure.Closed)
        closeDone.isCompleted shouldBe false
        release.countDown()
        await(prepareDone.future).isRight shouldBe true
        await(closeDone.future)
      } finally {
        release.countDown()
        stopWorker(prepareWorker)
        stopWorker(closeWorker)
      }
    }

  it should "authenticate associated data through spoonbill.security.CredentialVault without JDBC" in {
    val vault = CredentialVault.aesGcm(Array.tabulate[Byte](32)(i => (i + 3).toByte))
    val aad   = "authconsumer-aad".getBytes("UTF-8")
    val plain = BrowserSecretAccess.reveal(BrowserTestSecrets.sessionToken("t" * 43)).getBytes("UTF-8")
    val sealedBytes = vault.seal(plain, aad)
    vault.open(sealedBytes, aad).toVector shouldBe plain.toVector
    intercept[Throwable](vault.open(sealedBytes, "tampered-aad".getBytes("UTF-8")))
  }
}
