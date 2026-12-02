package authconsumer

import java.time.Instant
import java.util.{Base64, UUID}
import java.util.concurrent.atomic.{AtomicLong, AtomicReference}
import scala.concurrent.{Await, ExecutionContext, Future}
import scala.concurrent.duration.*
import scala.util.Using
import spoonbill.Qsid
import spoonbill.auth.*
import spoonbill.auth.testkit.{BrowserPersistenceConformance, BrowserReplacementConformance, BrowserTestSecrets}
import spoonbill.core.auth.{BrowserConfiguration, BrowserPersistenceLimits, BrowserProviderScope, HostPrincipal}
import spoonbill.core.security.Identifiers.ConnectionId
import spoonbill.effect.Effect
import spoonbill.security.CredentialVault
import spoonbill.security.transaction.{OperationError, OperationProtocolException, TransactionFailure}
import spoonbill.server.BrowserSessionToken

/**
 * Runs every ordinary and replacement conformance law from outside
 * `spoonbill.*` against an independently implemented provider, plus explicit
 * host-write rollback, decorator capability hiding, and CredentialVault checks.
 */
final class ExternalProviderConformanceSpec extends BrowserReplacementConformance {
  private given ExecutionContext            = ExecutionContext.global
  private given Effect[Future]              = Effect.futureEffect
  private def await[A](value: Future[A]): A = Await.result(value, 5.seconds)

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
    private def nextId(): UUID = new UUID(0L, ids.incrementAndGet())
    private val vault          = CredentialVault.aesGcm(Array.tabulate[Byte](32)(i => (i + 11).toByte))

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

    private def stage(tx: ExternalBrowserPersistence.Transaction[HostState], sessionSeconds: Long): HostSessionPrepared = {
      val id            = nextId()
      val hostDeadline  = clock.get().plusSeconds(math.max(sessionSeconds, 300L))
      val browserExpiry = clock.get().plusSeconds(sessionSeconds)
      tx.modify(s =>
        s.copy(
          sessions = s.sessions.updated(id, HostPrincipal("name", "subject", 1L, 1L, hostDeadline)),
          auditWrites = s.auditWrites + 1
        )
      )
      val bytes = Array.tabulate[Byte](32)(index => (index + id.getLeastSignificantBits).toByte)
      val token =
        BrowserSessionToken.fromString(Base64.getUrlEncoder.withoutPadding().encodeToString(bytes)).toOption.get
      new HostSessionPrepared(id, nextId(), browserExpiry, token)
    }

    def prepare(
      ceremony: BrowserCeremony,
      fail: Boolean = false
    ): Future[Either[TransactionFailure, CommittedAuthentication]] = persistence.prepare(ceremony) { tx =>
      val prepared = stage(tx, sessionSeconds = 300L)
      if (fail) throw new OperationProtocolException(OperationError.HostDenied)
      prepared
    }

    def replacementPersistence: BrowserReplacementCapability[Future, String] = persistence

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

  "An independent external provider" should "roll back denied host writes after exercising ordinary and replacement flows" in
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
        val id = spoonbill.core.auth.CeremonyId(new UUID(0L, 99L))
        intercept[IllegalArgumentException](hiddenBrowser.recoverReplacementOutcome(id))
        fullBrowser.recoverReplacementOutcome(id) should not be null
        await(db.persistence.authorize(view)).isRight shouldBe true
      } finally {
        await(hiddenBrowser.close())
        await(fullBrowser.close())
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
