package spoonbill.auth

import java.time.Instant
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import spoonbill.core.auth.{
  BrowserAuthorityStamp,
  BrowserChallenge,
  BrowserContinuation,
  BrowserPersistenceUsage,
  BrowserProviderCapabilities,
  BrowserProviderScope,
  CeremonyId,
  HostPrincipal
}
import spoonbill.Qsid
import spoonbill.core.security.Identifiers.{ConnectionId, ViewOwnerId}
import spoonbill.core.security.Versions.ViewOwnershipEpoch
import spoonbill.core.security.{Sha256Digest, ViewFence}
import spoonbill.security.transaction.TransactionFailure
import spoonbill.server.{BrowserBindingSecret, BrowserSecrets, BrowserSessionToken}

enum BrowserFailure {
  case Denied, Missing, Expired, Used, Capacity, Closed, StorageFailure
  case Settlement(value: TransactionFailure)
}

/**
 * Transport-only capture. It is intentionally neither Product nor Serializable.
 */
final class BrowserIdentity[P] private[auth] (
  private[spoonbill] val issuer: AnyRef,
  private[spoonbill] val binding: BrowserBindingSecret,
  private[spoonbill] val token: Option[BrowserSessionToken],
  val generation: Long,
  val host: Option[HostPrincipal[P]],
  val sessionId: Option[UUID]
) {
  // Checked here too: the JVM can call this constructor, and the capability
  // scope's public factory passes its arguments on.
  require(BrowserSecrets.present(binding, token), "Missing browser secret")
  def principal: Option[HostPrincipal[P]] = host
  lazy val authorityStamp: BrowserAuthorityStamp = BrowserAuthorityStamp(
    binding.digest,
    generation,
    sessionId,
    host.map(_.stamp)
  )
  // The secrets compare by value in constant time, so separate parses of the
  // same cookies have the same authority.
  def sameAuthority(other: BrowserIdentity[?]): Boolean =
    (issuer eq other.issuer) && binding == other.binding && token == other.token &&
      generation == other.generation && sessionId == other.sessionId && host.map(_.stamp) == other.host.map(_.stamp)
  override def toString: String = "BrowserIdentity(<redacted>)"
}

/** One physical owner. A reconnect must acquire a new view capability. */
final class BrowserView[P] private[auth] (
  private[spoonbill] val issuer: AnyRef,
  val identity: BrowserIdentity[P],
  val qsid: Qsid,
  val connectionId: ConnectionId,
  val ownerId: UUID,
  val epoch: Long
) {
  def principal: Option[HostPrincipal[P]] = identity.principal
  def fence: ViewFence = ViewFence(
    qsid.viewKey,
    ViewOwnerId.fromUuid(ownerId),
    ViewOwnershipEpoch.fromLong(epoch).toOption.get
  )
  override def toString: String = "BrowserView(<redacted>)"
}

object BrowserView {
  // The providers store a view under this key, at most 192 characters.
  def key(qsid: Qsid): String = qsid.viewKey.value
}

/**
 * Provider-owned live ceremony, distinct from its browser-visible lookup ID.
 * Possession alone never authorizes preparation: providers recheck its durable
 * record, captured browser generation, physical owner, purpose and deadline.
 */
final class BrowserCeremony private[auth] (
  private[spoonbill] val issuer: AnyRef,
  private[spoonbill] val view: BrowserView[?],
  val id: CeremonyId,
  val purpose: String,
  val expiresAt: Instant,
  val challenge: Option[BrowserChallenge]
) {
  private[auth] val admitted = new AtomicBoolean()

  /** Non-bearer lookup key for application rate policy; never a login proof. */
  def browserKey: Sha256Digest  = view.identity.authorityStamp.bindingKey
  override def toString: String = "BrowserCeremony(<redacted>)"
}

/**
 * Restricted successful settlement; contains no execution authority or token.
 */
final class CommittedAuthentication private[auth] (private[spoonbill] val issuer: AnyRef, val completionId: UUID) {
  override def toString: String = "CommittedAuthentication(<redacted>)"
}

enum BrowserRecovery {
  case Committed(receipt: CommittedAuthentication)
  case NotCommitted
}

/**
 * Returned only inside the host transaction. The credential never belongs in UI
 * state, a case class product, an action input or an application log.
 */
final class HostSessionPrepared(
  val sessionId: UUID,
  val completionId: UUID,
  val expiresAt: Instant,
  private[spoonbill] val credential: BrowserSessionToken
) {
  require(
    sessionId != null && completionId != null && expiresAt != null && credential != null,
    "Missing prepared host session field"
  )
  override def toString: String = "HostSessionPrepared(<redacted>)"
}

/**
 * A provider's opt-in to concurrent authority checks. The coordinator then
 * runs checks in concurrent read turns keyed by the browser binding, at most
 * maxConcurrentChecks at once plus one for maintenance revalidation, which
 * revalidates one view at a time. Every other coordinator turn stays
 * exclusive. A provider returns it only when its own calls and the host's
 * session resolution are safe to run concurrently. Only Spoonbill's providers
 * create it; a provider decorator can forward the inner provider's value.
 */
final case class BrowserCheckConcurrency private[spoonbill] (maxConcurrentChecks: Int) {
  require(maxConcurrentChecks > 0, "maxConcurrentChecks must be positive")
}

/**
 * SPI implemented by authority providers, not application action handlers. All
 * captures derive from transport cookies; browser lookup IDs never grant
 * authentication. Every returned principal is current at its transaction's
 * authorization boundary. Later protected mutations must reauthorize in their
 * own transaction. Implementations own bounded admission and settlement-aware
 * release; close must wait for their already admitted transactions.
 */
trait BrowserPersistence[F[_], P] {
  def scope: BrowserProviderScope
  def capabilities: BrowserProviderCapabilities
  /**
   * Concurrent checks are an opt-in, never inherited: None keeps every
   * coordinator turn exclusive. A provider returns a setting only when its
   * checks, and the host's session resolution, are safe to run concurrently.
   * The coordinator reads it from the provider it is given, so a decorator
   * keeps concurrent checks only by returning the inner provider's value, and
   * it may do so only when its own calls are safe to run concurrently too.
   */
  def checkConcurrency: Option[BrowserCheckConcurrency] = None
  def accepts(receipt: CommittedAuthentication): Boolean
  def capture(
    binding: BrowserBindingSecret,
    token: Option[BrowserSessionToken],
    activate: Boolean
  ): F[Either[BrowserFailure, BrowserIdentity[P]]]
  /**
   * Aggregate monitoring only. None means no new sample (unsupported or
   * deliberately throttled); consumers preserve their previous warning state.
   * This observation is never an authorization or admission decision.
   */
  def capacity(using F: spoonbill.effect.Effect[F]): F[Either[BrowserFailure, Option[BrowserPersistenceUsage]]] =
    F.pure(Right(None))

  /**
   * Observe HTTP presentation authority without admitting a new binding or
   * issuing a view capability. Built-in providers override this to avoid
   * retaining history for ordinary public/denied HTTP requests. The fallback
   * preserves the contract of existing third-party providers.
   */
  def inspectPrincipal(binding: BrowserBindingSecret, token: Option[BrowserSessionToken])(using
    F: spoonbill.effect.Effect[F]
  ): F[Either[BrowserFailure, Option[P]]] =
    F.map(capture(binding, token, activate = false))(_.map(_.principal.map(_.value)))

  /**
   * Register a server-generated HTTP bootstrap for first attachment on another
   * serving node. Unknown client view IDs must still be rejected by resume.
   */
  def registerView(identity: BrowserIdentity[P], qsid: Qsid)(using
    F: spoonbill.effect.Effect[F]
  ): F[Either[BrowserFailure, Unit]] =
    F.pure(Left(BrowserFailure.Denied))
  def claim(
    identity: BrowserIdentity[P],
    qsid: Qsid,
    connectionId: ConnectionId,
    existingOnly: Boolean
  ): F[Either[BrowserFailure, BrowserView[P]]]
  def authorize(view: BrowserView[P]): F[Either[BrowserFailure, BrowserIdentity[P]]]

  /**
   * Admit one already materialized immutable output at the ownership boundary.
   * A successful result applies only to this value, never to future rendering,
   * callbacks, streams or subsequent frames. Shared providers serialize this
   * check with takeover and expose success only after known settlement. Bytes
   * admitted before takeover may subsequently arrive over the network.
   */
  def admitOutput[A](view: BrowserView[P], output: A)(using
    F: spoonbill.effect.Effect[F]
  ): F[Either[BrowserFailure, A]] =
    F.map(authorize(view))(_.map(_ => output))

  /**
   * Admit a fixed output and a pure, bounded presentation predicate against the
   * same fresh authority observation. The predicate must not perform I/O,
   * retain authority or grant permission for a later output.
   */
  def admitOutputIf[A](view: BrowserView[P], output: A)(allowed: BrowserIdentity[P] => Boolean)(using
    F: spoonbill.effect.Effect[F]
  ): F[Either[BrowserFailure, A]] =
    F.map(authorize(view))(_.flatMap(identity => Either.cond(allowed(identity), output, BrowserFailure.Denied)))

  /**
   * Optional: the observation the coordinator pairs with a snapshot session
   * that skips unchanged projections in its queued top-level write. None, the
   * default, keeps the ordinary authorization and commit of every such write.
   * A decorator forwards the inner provider's value only when it preserves the
   * inner provider's checks.
   */
  def guardedWriteObservations: Option[BrowserWriteObservations[F, P]] = None
  def release(view: BrowserView[P]): F[Unit]

  /**
   * Optional authenticated session replacement capability. Every provider and
   * decorator chooses explicitly what to expose: None disables replacement
   * rather than falling back to ordinary preparation, and a decorator must
   * forward or wrap the inner capability rather than inheriting a default.
   */
  def replacement: Option[BrowserReplacementCapability[F, P]]

  /**
   * Ordinary sign-in ceremony. Authenticated session changes use
   * BrowserReplacementCapability.beginReplacement.
   */
  def begin(view: BrowserView[P], purpose: String): F[Either[BrowserFailure, BrowserCeremony]]
  def bindChallenge(ceremony: BrowserCeremony, challenge: BrowserChallenge): F[Either[BrowserFailure, BrowserCeremony]]
  def resume(view: BrowserView[P], id: CeremonyId, purpose: String): F[Either[BrowserFailure, BrowserCeremony]]
  def pending(view: BrowserView[P]): F[Either[BrowserFailure, Option[BrowserContinuation]]]
  def recover(view: BrowserView[P], id: CeremonyId): F[Either[BrowserFailure, BrowserRecovery]]
  def deliver(completionId: UUID, binding: BrowserBindingSecret): F[Option[BrowserSessionToken]]
  def logout(binding: BrowserBindingSecret, token: Option[BrowserSessionToken]): F[Either[BrowserFailure, Unit]]
  def maintenance(): F[Unit]
  def close(): F[Unit]
}

trait TransactionalBrowserPersistence[F[_], G[_], P] extends BrowserPersistence[F, P] {
  type Tx

  /**
   * Ordinary sign-in only. Authenticated session changes must use
   * ReplacementBrowserPersistence.prepareReplacement; this method cannot
   * replace its own predecessor.
   *
   * Consume host proof, create the host session and write its audit on the same
   * transaction as browser preparation. Rejection must fail G/throw, never
   * return an ordinary Left that permits the enclosing transaction to commit.
   * Success is exposed only after acknowledged outermost settlement.
   */
  def prepare(ceremony: BrowserCeremony)(
    host: Tx => G[HostSessionPrepared]
  ): F[Either[TransactionFailure, CommittedAuthentication]]
}

/**
 * Capability issuer for trusted providers. Constructing another issuer cannot
 * forge capabilities accepted by an existing provider. Providers must still
 * check authoritative storage; these checks only establish local provenance.
 */
final class BrowserCapabilityScope[P] {
  private val owner                                 = new Object
  private val stopped                               = new AtomicBoolean()
  def isClosed: Boolean                             = stopped.get()
  def close(): Unit                                 = stopped.set(true)
  def owns(value: BrowserIdentity[?]): Boolean      = !isClosed && (value.issuer eq owner)
  def owns(value: BrowserView[?]): Boolean          = !isClosed && (value.issuer eq owner)
  def owns(value: BrowserCeremony): Boolean         = !isClosed && (value.issuer eq owner)
  def owns(value: CommittedAuthentication): Boolean = !isClosed && (value.issuer eq owner)
  def identity(
    binding: BrowserBindingSecret,
    token: Option[BrowserSessionToken],
    generation: Long,
    host: Option[HostPrincipal[P]],
    sessionId: Option[UUID] = None
  ): BrowserIdentity[P] =
    new BrowserIdentity(owner, binding, token, generation, host, sessionId)

  /**
   * Refresh an owned identity with freshly authorized storage and host state
   * while preserving its transport secrets.
   */
  def reauthorize(
    identity: BrowserIdentity[P],
    generation: Long,
    host: Option[HostPrincipal[P]],
    sessionId: Option[UUID] = None
  ): BrowserIdentity[P] = {
    require(owns(identity), "Foreign browser identity")
    new BrowserIdentity(owner, identity.binding, identity.token, generation, host, sessionId)
  }

  /**
   * Non-bearer SHA-256 digest of an owned identity's captured session token,
   * if one was presented. Returns None for unowned or anonymous identities.
   */
  def tokenDigest(identity: BrowserIdentity[?]): Option[Sha256Digest] =
    if (owns(identity)) identity.token.map(_.digest) else None

  /**
   * Resolve the view bound to an owned ordinary ceremony without exposing
   * ceremony views outside the issuing provider scope.
   */
  def viewOf(ceremony: BrowserCeremony): Option[BrowserView[P]] =
    Option.when(owns(ceremony))(ceremony.view.asInstanceOf[BrowserView[P]])

  /**
   * Resolve the view bound to an owned replacement ceremony without exposing
   * ceremony views outside the issuing provider scope.
   */
  def viewOf(ceremony: BrowserReplacementCeremony): Option[BrowserView[P]] =
    Option.when(owns(ceremony))(ceremony.view.asInstanceOf[BrowserView[P]])

  /**
   * Non-bearer SHA-256 digest of the host's prepared credential, for rejecting
   * reused or previously exposed cookies inside prepare and prepareReplacement
   * without exposing the raw token.
   */
  def preparedCredentialDigest(prepared: HostSessionPrepared): Sha256Digest = {
    require(!isClosed && prepared != null, "Prepared host session unavailable")
    prepared.credential.digest
  }

  /**
   * Derive a domain-separated, attempt-bound browser cookie from the host's
   * prepared credential for an owned, locally admitted ordinary ceremony so
   * reused or previously exposed host material cannot recreate a retired cookie.
   */
  def deriveCredential(
    ceremony: BrowserCeremony,
    issuerKey: Array[Byte],
    prepared: HostSessionPrepared,
    scope: BrowserProviderScope,
    completionId: UUID
  ): BrowserSessionToken = {
    require(
      owns(ceremony) && ceremony.admitted.get() && prepared != null,
      "Ordinary ceremony was not locally admitted for credential derivation"
    )
    BrowserIssuance.credential(issuerKey, prepared.credential, scope, ceremony.browserKey, completionId)
  }

  /**
   * Derive a domain-separated, attempt-bound browser cookie from the host's
   * prepared credential for an owned, locally admitted replacement ceremony
   * and matching invocation.
   */
  def deriveReplacementCredential(
    ceremony: BrowserReplacementCeremony,
    invocation: BrowserReplacementInvocation,
    issuerKey: Array[Byte],
    prepared: HostSessionPrepared,
    scope: BrowserProviderScope,
    completionId: UUID
  ): BrowserSessionToken = {
    require(
      matches(ceremony, invocation) && ceremony.admitted.get().exists(_ eq invocation.invocationKey) && prepared != null,
      "Replacement ceremony was not locally admitted for this invocation"
    )
    BrowserIssuance.credential(issuerKey, prepared.credential, scope, ceremony.browserKey, completionId)
  }
  def view(
    identity: BrowserIdentity[P],
    qsid: Qsid,
    connectionId: ConnectionId,
    ownerId: UUID,
    epoch: Long
  ): BrowserView[P] = {
    require(owns(identity), "Foreign browser identity")
    new BrowserView(owner, identity, qsid, connectionId, ownerId, epoch)
  }
  def ceremony(
    view: BrowserView[P],
    id: CeremonyId,
    purpose: String,
    expiresAt: Instant,
    challenge: Option[BrowserChallenge]
  ): BrowserCeremony = {
    require(owns(view), "Foreign browser view")
    new BrowserCeremony(owner, view, id, purpose, expiresAt, challenge)
  }
  def admit(value: BrowserCeremony): Boolean                 = owns(value) && value.admitted.compareAndSet(false, true)
  def committed(completionId: UUID): CommittedAuthentication = new CommittedAuthentication(owner, completionId)

  /**
   * Trusted provider factory for a guarded write observation; call only after
   * the observing transaction's acknowledged commit. None once this scope no
   * longer owns the identity or the view.
   */
  private[spoonbill] def writeObservation(
    identity: BrowserIdentity[P],
    view: BrowserView[P],
    revision: spoonbill.core.security.Versions.ViewRevision
  ): Option[BrowserWriteObservation[P]] =
    Option.when(owns(identity) && owns(view))(
      new BrowserWriteObservation(
        identity,
        new SnapshotRevisionReceipt(owner, view, view.ownerId, view.epoch, revision)
      )
    )

  def owns(value: BrowserReplacementCeremony): Boolean   = !isClosed && (value.issuer eq owner)
  def owns(value: BrowserReplacementInvocation): Boolean = !isClosed && (value.issuer eq owner)
  def owns(value: CommittedReplacement): Boolean         = !isClosed && (value.issuer eq owner)
  def owns(value: BrowserReplacementDelivery): Boolean   = !isClosed && (value.issuer eq owner)

  def replacementCeremony(
    view: BrowserView[P],
    id: CeremonyId,
    purpose: String,
    expiresAt: Instant,
    challenge: Option[BrowserChallenge]
  ): BrowserReplacementCeremony = {
    require(
      owns(view) && view.identity.host.nonEmpty && view.identity.sessionId.nonEmpty,
      "Replacement requires an owned authenticated view"
    )
    new BrowserReplacementCeremony(owner, view, id, purpose, expiresAt, challenge)
  }

  private[spoonbill] def replacementInvocation(
    view: BrowserView[P],
    binding: spoonbill.action.InvocationBinding
  ): BrowserReplacementInvocation = {
    require(owns(view), "Replacement invocation requires an owned view")
    BrowserReplacementInvocation.capture(view, binding)
  }

  private def matches(ceremony: BrowserReplacementCeremony, invocation: BrowserReplacementInvocation): Boolean =
    owns(ceremony) && owns(invocation) &&
      ceremony.view.identity.authorityStamp == invocation.authority && ceremony.view.fence == invocation.fence &&
      ceremony.view.connectionId == invocation.connectionId

  def admitReplacement(ceremony: BrowserReplacementCeremony, invocation: BrowserReplacementInvocation): Boolean =
    matches(ceremony, invocation) && ceremony.admitted.compareAndSet(None, Some(invocation.invocationKey))

  /**
   * Trusted provider factory; call only after acknowledged outermost commit.
   */
  def committedReplacement(
    ceremony: BrowserReplacementCeremony,
    invocation: BrowserReplacementInvocation,
    completionId: UUID
  ): CommittedReplacement = {
    require(
      matches(ceremony, invocation) && ceremony.admitted.get().exists(_ eq invocation.invocationKey),
      "Replacement was not locally admitted for this invocation"
    )
    new CommittedReplacement(
      owner,
      invocation.invocationKey,
      invocation.authority,
      invocation.fence,
      invocation.connectionId,
      ceremony.id,
      completionId,
      ceremony.expiresAt
    )
  }

  /**
   * Local provenance and one-use check only. The provider must first perform
   * authoritative fixed-frame admission; no callbacks or general output attach.
   */
  def replacementControl(
    handoff: CommittedReplacement,
    invocation: BrowserReplacementInvocation
  ): Option[BrowserReplacementControl] =
    Option.when(
      owns(handoff) && owns(invocation) && (handoff.invocationKey eq invocation.invocationKey) &&
        handoff.authority == invocation.authority && handoff.fence == invocation.fence &&
        handoff.connectionId == invocation.connectionId && handoff.completed.compareAndSet(false, true)
    )(new BrowserReplacementControl(handoff.completionId))

  /**
   * Trusted provider factory following authoritative recovery of this request.
   */
  def replacementDelivery(request: BrowserReplacementRequest, completionId: UUID): BrowserReplacementDelivery = {
    require(!isClosed, "Browser capability scope is closed")
    new BrowserReplacementDelivery(owner, request.requestKey, completionId)
  }

  /**
   * Local request association only; does not replace transactional delivery
   * checks.
   */
  def consumeReplacementDelivery(delivery: BrowserReplacementDelivery, request: BrowserReplacementRequest): Boolean =
    owns(delivery) && (delivery.requestKey eq request.requestKey) && delivery.consumed.compareAndSet(false, true)

  /**
   * Issue metadata only inside the transaction that verified the active
   * successor.
   */
  def successorCompletion(hostCompletionId: UUID, successorSessionId: UUID): VerifiedSuccessorCompletion = {
    require(!isClosed, "Browser capability scope is closed")
    new VerifiedSuccessorCompletion(hostCompletionId, successorSessionId)
  }
}
