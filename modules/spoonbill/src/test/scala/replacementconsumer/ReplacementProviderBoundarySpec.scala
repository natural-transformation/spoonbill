package replacementconsumer

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.compiletime.testing.typeChecks

/** Compile-time checks deliberately outside spoonbill's trusted namespaces. */
class ReplacementProviderBoundarySpec extends AnyFlatSpec with Matchers {
  "The replacement provider boundary" should "expose the metadata and transport inputs needed by external providers" in {
    typeChecks("""
      import spoonbill.auth.*
      import spoonbill.core.auth.*
      def inspect(
        request: BrowserReplacementRequest,
        invocation: BrowserReplacementInvocation,
        handoff: CommittedReplacement,
        delivery: BrowserReplacementDelivery
      ): Unit = {
        val binding: spoonbill.server.BrowserBindingSecret = request.binding
        val token: Option[spoonbill.server.BrowserSessionToken] = request.token
        // A provider may hash the texts with its own scheme, through one access object.
        val bindingText: String = BrowserSecretAccess.reveal(request.binding)
        val tokenText: Option[String] = request.token.map(BrowserSecretAccess.reveal)
        val bindingKey: spoonbill.core.security.Sha256Digest = request.binding.digest
        val lookup: Option[CeremonyId] = request.ceremonyId
        val original: BrowserAuthorityStamp = invocation.authority
        val owner: spoonbill.core.security.ViewFence = invocation.fence
        val connection: spoonbill.core.security.Identifiers.ConnectionId = invocation.connectionId
        val committedOriginal: BrowserAuthorityStamp = handoff.authority
        val committedOwner: spoonbill.core.security.ViewFence = handoff.fence
        val committedConnection: spoonbill.core.security.Identifiers.ConnectionId = handoff.connectionId
        val ceremony: CeremonyId = handoff.ceremonyId
        val completion: java.util.UUID = handoff.completionId
        val deadline: java.time.Instant = handoff.expiresAt
        val deliveryLookup: java.util.UUID = delivery.completionId
        ()
      }
    """) shouldBe true
  }

  it should "allow trusted provider issuance through its own capability scope" in {
    typeChecks("""
      import spoonbill.auth.*
      import spoonbill.core.auth.*
      def issue(
        scope: BrowserCapabilityScope[String],
        view: BrowserView[String],
        invocation: BrowserReplacementInvocation,
        request: BrowserReplacementRequest,
        id: java.util.UUID,
        deadline: java.time.Instant
      ): Unit = {
        val ceremony = scope.replacementCeremony(view, CeremonyId(id), "replace", deadline, None)
        val admitted: Boolean = scope.admitReplacement(ceremony, invocation)
        val handoff = scope.committedReplacement(ceremony, invocation, id)
        val control = scope.replacementControl(handoff, invocation)
        val delivery = scope.replacementDelivery(request, id)
        val consumed: Boolean = scope.consumeReplacementDelivery(delivery, request)
        val metadata = scope.successorCompletion(id, id)
        ()
      }
    """) shouldBe true
  }

  it should "keep capability constructors and the invocation factory inaccessible" in {
    typeChecks("""
      new spoonbill.auth.BrowserReplacementRequest(null, None, None)
    """) shouldBe false
    typeChecks("""
      new spoonbill.auth.BrowserReplacementCeremony(null, null, null, "replace", null, None)
    """) shouldBe false
    typeChecks("""
      new spoonbill.auth.BrowserReplacementInvocation(null, null, null, null, null)
    """) shouldBe false
    typeChecks("""
      new spoonbill.auth.CommittedReplacement(null, null, null, null, null, null, null, null)
    """) shouldBe false
    typeChecks("""
      new spoonbill.auth.BrowserReplacementControl(null)
    """) shouldBe false
    typeChecks("""
      new spoonbill.auth.BrowserReplacementDelivery(null, null, null)
    """) shouldBe false
    typeChecks("""
      new spoonbill.auth.VerifiedSuccessorCompletion(null, null)
    """) shouldBe false
    typeChecks("""
      new spoonbill.auth.BrowserCapabilityScope[String].replacementInvocation(null, null)
    """) shouldBe false
    typeChecks("""
      spoonbill.auth.BrowserReplacementInvocation.capture(null, null)
    """) shouldBe false
  }

  it should "give a secret's text only through the access object" in {
    typeChecks("""
      def text(value: spoonbill.server.BrowserBindingSecret): String = value.reveal
    """) shouldBe false
    typeChecks("""
      def text(value: spoonbill.server.BrowserSessionToken): String = value.reveal
    """) shouldBe false
    typeChecks("""
      def text(value: spoonbill.server.BrowserBindingSecret): String = spoonbill.auth.BrowserSecretAccess.reveal(value)
    """) shouldBe true
    typeChecks("""
      def text(value: spoonbill.server.BrowserSessionToken): String = spoonbill.auth.BrowserSecretAccess.reveal(value)
    """) shouldBe true
  }

  it should "keep provenance keys and use flags inaccessible" in {
    typeChecks("""
      def key(value: spoonbill.auth.BrowserReplacementInvocation): AnyRef = value.invocationKey
    """) shouldBe false
    typeChecks("""
      def issuer(value: spoonbill.auth.CommittedReplacement): AnyRef = value.issuer
    """) shouldBe false
    typeChecks("""
      def key(value: spoonbill.auth.BrowserReplacementRequest): AnyRef = value.requestKey
    """) shouldBe false
    typeChecks("""
      def consume(value: spoonbill.auth.BrowserReplacementDelivery): Boolean = value.consumed.compareAndSet(false, true)
    """) shouldBe false
  }

  it should "keep ordinary and replacement ceremonies, receipts and provider support distinct" in {
    typeChecks("""
      def ordinary(value: spoonbill.auth.BrowserReplacementCeremony): spoonbill.auth.BrowserCeremony = value
    """) shouldBe false
    typeChecks("""
      def replacement(value: spoonbill.auth.CommittedAuthentication): spoonbill.auth.CommittedReplacement = value
    """) shouldBe false
    typeChecks("""
      def supported[F[_], G[_], P](value: spoonbill.auth.TransactionalBrowserPersistence[F, G, P]):
        spoonbill.auth.ReplacementBrowserPersistence[F, G, P] = value
    """) shouldBe false
    typeChecks("""
      def asPersistence[F[_], P](value: spoonbill.auth.BrowserReplacementCapability[F, P]):
        spoonbill.auth.BrowserPersistence[F, P] = value
    """) shouldBe false
    typeChecks("""
      import scala.concurrent.Future
      import spoonbill.auth.*
      final class MissingReplacement(inner: BrowserPersistence[Future, String]) extends BrowserPersistence[Future, String] {
        export inner.{scope, capabilities, accepts, capture, claim, authorize, release, begin, bindChallenge, resume,
          pending, recover, deliver, logout, maintenance, close}
      }
    """) shouldBe false
    typeChecks("""
      import scala.concurrent.Future
      import spoonbill.auth.*
      final class ExplicitReplacement(inner: BrowserPersistence[Future, String]) extends BrowserPersistence[Future, String] {
        export inner.{scope, capabilities, accepts, capture, claim, authorize, release, begin, bindChallenge, resume,
          pending, recover, deliver, logout, maintenance, close}
        def replacement: Option[BrowserReplacementCapability[Future, String]] = None
      }
    """) shouldBe true
  }

  it should "keep prepared credentials, issuance and ceremony views behind BrowserCapabilityScope" in {
    typeChecks("""
      def raw(prepared: spoonbill.auth.HostSessionPrepared): spoonbill.server.BrowserSessionToken = prepared.credential
    """) shouldBe false
    typeChecks("""
      def raw(scope: spoonbill.auth.BrowserCapabilityScope[String], prepared: spoonbill.auth.HostSessionPrepared):
        spoonbill.server.BrowserSessionToken = scope.preparedCredential(prepared)
    """) shouldBe false
    typeChecks("""
      def issuance(): Array[Byte] = spoonbill.auth.BrowserIssuance.newKey()
    """) shouldBe false
    typeChecks("""
      def identitySecrets(id: spoonbill.auth.BrowserIdentity[String]): Any = id.binding
    """) shouldBe false
    typeChecks("""
      def identityToken(id: spoonbill.auth.BrowserIdentity[String]): Any = id.token
    """) shouldBe false
    typeChecks("""
      def ceremonyView(c: spoonbill.auth.BrowserCeremony): Any = c.view
    """) shouldBe false
    typeChecks("""
      def replacementView(c: spoonbill.auth.BrowserReplacementCeremony): Any = c.view
    """) shouldBe false
    typeChecks("""
      import java.util.UUID
      import spoonbill.auth.*
      import spoonbill.core.auth.*
      import spoonbill.core.security.Sha256Digest
      import spoonbill.server.BrowserSessionToken
      def providerHelpers(
        scope: BrowserCapabilityScope[String],
        prepared: HostSessionPrepared,
        identity: BrowserIdentity[String],
        ceremony: BrowserCeremony,
        replacement: BrowserReplacementCeremony,
        invocation: BrowserReplacementInvocation,
        providerScope: BrowserProviderScope,
        key: Array[Byte],
        id: UUID,
        availability: BrowserReplacementAvailability,
        delivery: BrowserReplacementDelivery
      ): Unit = {
        val digestOfPrepared: Sha256Digest = scope.preparedCredentialDigest(prepared)
        val derived: BrowserSessionToken = scope.deriveCredential(ceremony, key, prepared, providerScope, id)
        val derivedRep: BrowserSessionToken =
          scope.deriveReplacementCredential(replacement, invocation, key, prepared, providerScope, id)
        val refreshed: BrowserIdentity[String] = scope.reauthorize(identity, 1L, None, None)
        val digest: Option[Sha256Digest] = scope.tokenDigest(identity)
        val view1: Option[BrowserView[String]] = scope.viewOf(ceremony)
        val view2: Option[BrowserView[String]] = scope.viewOf(replacement)
        val mapped: (BrowserReplacementRecovery, Boolean) =
          BrowserReplacementRecovery.fromAvailability(availability, delivery)
        val vault: spoonbill.security.CredentialVault = spoonbill.security.CredentialVault.aesGcm(key)
        val _ = (digestOfPrepared, derived, derivedRep, refreshed, digest, view1, view2, mapped, vault)
      }
    """) shouldBe true
  }

  it should "prevent a foreign capability scope from reading another scope's ceremony views or token digests" in {
    import java.time.Instant
    import java.util.UUID
    import spoonbill.Qsid
    import spoonbill.auth.*
    import spoonbill.core.auth.*
    import spoonbill.core.security.Identifiers.ConnectionId
    import spoonbill.server.{BrowserBindingSecret, BrowserSessionToken}
    val owner   = new BrowserCapabilityScope[String]
    val foreign = new BrowserCapabilityScope[String]
    val binding = BrowserBindingSecret.fromString("b" * 43).toOption.get
    val token   = BrowserSessionToken.fromString("t" * 43).toOption.get
    val now     = Instant.parse("2026-10-11T00:00:00Z")
    val principal = HostPrincipal("name", "subject", 1L, 1L, now.plusSeconds(60))
    val id      = owner.identity(binding, Some(token), 1L, Some(principal), Some(new UUID(0L, 1L)))
    val view    = owner.view(id, Qsid.of("d", "s"), ConnectionId.fromUuid(new UUID(0L, 2L)), new UUID(0L, 3L), 1L)
    val ord     = owner.ceremony(view, CeremonyId(new UUID(0L, 4L)), "login", now.plusSeconds(60), None)
    val rep     = owner.replacementCeremony(view, CeremonyId(new UUID(0L, 5L)), "replace", now.plusSeconds(60), None)
    owner.tokenDigest(id) shouldBe Some(token.digest)
    foreign.tokenDigest(id) shouldBe None
    owner.viewOf(ord) shouldBe Some(view)
    foreign.viewOf(ord) shouldBe None
    owner.viewOf(rep) shouldBe Some(view)
    foreign.viewOf(rep) shouldBe None
    val refreshed = owner.reauthorize(id, 1L, Some(principal.copy(value = "updated")), Some(new UUID(0L, 1L)))
    refreshed.sameAuthority(id) shouldBe true
    refreshed.principal.map(_.value) shouldBe Some("updated")
    intercept[IllegalArgumentException](foreign.reauthorize(id, 1L, None, None))
    val prepared = new HostSessionPrepared(new UUID(0L, 6L), new UUID(0L, 7L), now.plusSeconds(60), token)
    owner.preparedCredentialDigest(prepared) shouldBe token.digest
    val providerScope = BrowserProviderScope("test", "session")
    val key = Array.fill[Byte](32)(9)
    val completionId = new UUID(0L, 8L)
    // Unadmitted ceremony and foreign scope must both be refused.
    intercept[IllegalArgumentException](owner.deriveCredential(ord, key, prepared, providerScope, completionId))
    owner.admit(ord) shouldBe true
    intercept[IllegalArgumentException](foreign.deriveCredential(ord, key, prepared, providerScope, completionId))
    val derived = owner.deriveCredential(ord, key, prepared, providerScope, completionId)
    derived should not be token
    owner.close()
    owner.viewOf(ord) shouldBe None
    owner.viewOf(rep) shouldBe None
    owner.tokenDigest(id) shouldBe None
    intercept[IllegalArgumentException](owner.preparedCredentialDigest(prepared))
    intercept[IllegalArgumentException](owner.deriveCredential(ord, key, prepared, providerScope, completionId))
  }
}
