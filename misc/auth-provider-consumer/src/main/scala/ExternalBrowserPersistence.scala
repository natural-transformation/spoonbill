package authconsumer

import java.nio.charset.StandardCharsets.UTF_8
import java.security.SecureRandom
import java.time.Instant
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import scala.concurrent.Future
import scala.util.control.{NoStackTrace, NonFatal}
import spoonbill.Qsid
import spoonbill.auth.*
import spoonbill.core.auth.*
import spoonbill.core.security.Identifiers.{ConnectionId, ViewOwnerId}
import spoonbill.core.security.Versions.ViewOwnershipEpoch
import spoonbill.core.security.{OwnershipError, Sha256Digest, ViewFence, ViewOwnership}
import spoonbill.effect.Effect
import spoonbill.security.CredentialVault
import spoonbill.security.transaction.{Direct, OperationError, OperationProtocolException, TransactionFailure}
import spoonbill.server.{BrowserBindingSecret, BrowserSessionToken}

object ExternalBrowserPersistence {
  trait Host[H, P] {
    def resolve(state: H, sessionId: UUID, now: Instant): Option[HostPrincipal[P]]
    def acknowledge(state: H, completionId: UUID, sessionId: UUID, now: Instant): H = state
  }

  final class Transaction[H] private[ExternalBrowserPersistence] (initial: H, clock: () => Instant) {
    private val thread = Thread.currentThread()
    private var active = true
    private var staged = initial
    private def ensureOpen(): Unit =
      if (!active || Thread.currentThread() != thread) throw new OperationProtocolException(OperationError.ScopeClosed)
    def hostState: H = { ensureOpen(); staged }
    def now: Instant = { ensureOpen(); clock() }
    def modify(change: H => H): Unit = { ensureOpen(); staged = change(staged) }
    private[ExternalBrowserPersistence] def close(): Unit = { ensureOpen(); active = false }
  }

  private final class Refused(val failure: BrowserFailure) extends RuntimeException("Refused") with NoStackTrace
}

/**
 * Independent provider outside `spoonbill.*` built purely on Spoonbill's public
 * core models, `BrowserCapabilityScope` helpers and `CredentialVault`.
 */
final class ExternalBrowserPersistence[H, P](
  initialHost: H,
  host: ExternalBrowserPersistence.Host[H, P],
  clock: () => Instant,
  newId: () => UUID,
  vault: CredentialVault,
  limits: BrowserPersistenceLimits = BrowserPersistenceLimits(),
  val scope: BrowserProviderScope = BrowserProviderScope("spoonbill", "session")
) extends ReplacementBrowserPersistence[Future, Direct, P] {
  import ExternalBrowserPersistence.{Refused, Transaction}

  type Tx = Transaction[H]

  // Store only public metadata and encrypted delivery envelopes; never raw tokens outside sealed envelopes.
  private final case class SessionRow(
    id: UUID,
    bindingKey: Sha256Digest,
    credentialHash: Sha256Digest,
    generation: Long,
    expiresAt: Instant,
    completionId: UUID,
    activeGeneration: Option[Long] = None,
    replacement: Option[CeremonyId] = None
  )
  private final case class CompletionRow(
    sessionId: UUID,
    hostCompletionId: UUID,
    expiresAt: Instant,
    sealedMaterial: Option[Vector[Byte]],
    deliveries: Int = 0,
    acknowledged: Boolean = false
  )
  private final case class ViewRow(ownership: ViewOwnership, connectionId: ConnectionId, touchedAt: Instant) {
    def released: ViewRow =
      copy(ownership = ownership.fence.flatMap(ownership.release).getOrElse(ownership))
  }
  private final case class ReplacementView(qsid: Qsid, fence: ViewFence, connectionId: ConnectionId)
  private final case class ReplacementRow(
    predecessor: BrowserReplacementPredecessor,
    view: ReplacementView,
    reservation: Option[BrowserReplacementReservation] = None
  )
  private final case class Store(
    host: H,
    slots: Map[Sha256Digest, BrowserSlot] = Map.empty,
    bindingActivity: Map[Sha256Digest, Instant] = Map.empty,
    views: Map[Qsid, ViewRow] = Map.empty,
    ceremonies: Map[CeremonyId, BrowserCeremonyRecord] = Map.empty,
    replacements: Map[CeremonyId, ReplacementRow] = Map.empty,
    sessions: Map[UUID, SessionRow] = Map.empty,
    credentials: Map[Sha256Digest, UUID] = Map.empty,
    completions: Map[UUID, CompletionRow] = Map.empty,
    bindingFloor: Long = 0L,
    viewFloor: Long = 1L
  )

  private val monitor   = new Object
  private val admission = new Object
  private var activeJobs = 0
  private var closing    = false
  private val issuer     = new BrowserCapabilityScope[P]
  private val issuerKey = {
    val bytes = new Array[Byte](32)
    new SecureRandom().nextBytes(bytes)
    bytes
  }
  private val inTransaction = new ThreadLocal[Boolean] {
    override def initialValue(): Boolean = false
  }
  // Tracks admitted provider operations on the current thread so close() never
  // deadlocks waiting for its own active job to drain.
  private val inOperation = new ThreadLocal[Int] {
    override def initialValue(): Int = 0
  }
  // Kept separate from `store` so clock reads never change store reference identity.
  private var observed: Instant = Instant.MIN
  private var store             = Store(initialHost)

  val capabilities: BrowserProviderCapabilities =
    BrowserProviderCapabilities(atomicHostPreparation = true, durable = false, ownership = BrowserOwnership.ExclusiveScope)

  val replacement: Option[BrowserReplacementCapability[Future, P]] = Some(this)

  def accepts(receipt: CommittedAuthentication): Boolean = issuer.owns(receipt)

  private def deny(failure: BrowserFailure = BrowserFailure.Denied): Nothing = throw new Refused(failure)

  private def entry(): Unit = {
    if (inTransaction.get()) throw new OperationProtocolException(OperationError.TransactionRequired)
    if (issuer.isClosed) deny(BrowserFailure.Closed)
  }

  private def admitted[A](refuse: BrowserFailure => A)(body: => A): A = {
    if (inTransaction.get()) throw new OperationProtocolException(OperationError.TransactionRequired)
    val entered = admission.synchronized {
      if (closing || issuer.isClosed) Left(BrowserFailure.Closed)
      else if (activeJobs >= limits.pendingJobs) Left(BrowserFailure.Capacity)
      else {
        activeJobs += 1
        Right(())
      }
    }
    entered.fold(
      refuse,
      _ => {
        inOperation.set(inOperation.get() + 1)
        try body
        finally {
          inOperation.set(inOperation.get() - 1)
          admission.synchronized {
            activeJobs -= 1
            if (activeJobs == 0) admission.notifyAll()
          }
        }
      }
    )
  }

  private def secretsPresent(binding: BrowserBindingSecret, token: Option[BrowserSessionToken]): Boolean =
    binding != null && token != null && !token.contains(null)

  private def now(): Instant = {
    val sampled = clock()
    if (sampled.isAfter(observed)) observed = sampled
    observed
  }

  private def aad(bindingKey: Sha256Digest, completionId: UUID): Array[Byte] =
    s"authconsumer:${scope.realm}:${scope.cookieNamespace}:$completionId:".getBytes(UTF_8) ++ bindingKey.bytes

  private def sealToken(token: BrowserSessionToken, bindingKey: Sha256Digest, completionId: UUID): Vector[Byte] =
    vault.seal(BrowserSecretAccess.reveal(token).getBytes(UTF_8), aad(bindingKey, completionId)).toVector

  private def openToken(
    envelope: Vector[Byte],
    bindingKey: Sha256Digest,
    completionId: UUID,
    expectedDigest: Sha256Digest
  ): BrowserSessionToken = {
    val plain = vault.open(envelope.toArray, aad(bindingKey, completionId))
    val token =
      try BrowserSessionToken.fromString(new String(plain, UTF_8)).getOrElse(deny(BrowserFailure.StorageFailure))
      finally java.util.Arrays.fill(plain, 0.toByte)
    if (token.digest != expectedDigest) deny(BrowserFailure.StorageFailure)
    token
  }

  private def ceremonyDecision[A](value: Either[BrowserCeremonyError, A]): A = value.fold(
    {
      case BrowserCeremonyError.Denied  => deny()
      case BrowserCeremonyError.Expired => deny(BrowserFailure.Expired)
      case BrowserCeremonyError.Used    => deny(BrowserFailure.Used)
    },
    identity
  )

  private def slotDecision[A](value: Either[BrowserSlotError, A]): A = value.fold(
    {
      case BrowserSlotError.Denied    => deny()
      case BrowserSlotError.Expired   => deny(BrowserFailure.Expired)
      case BrowserSlotError.Exhausted => deny(BrowserFailure.Capacity)
    },
    identity
  )

  private def ownershipDecision[A](value: Either[OwnershipError, A]): A = value.fold(
    {
      case OwnershipError.EpochExhausted => deny(BrowserFailure.Capacity)
      case _                             => deny()
    },
    identity
  )

  private def requireNewSession(sessionId: UUID, credentialHash: Sha256Digest, completionId: UUID): Unit =
    if (
      store.sessions.contains(sessionId) ||
      store.sessions.valuesIterator.exists(_.credentialHash == credentialHash) ||
      store.completions.contains(completionId)
    ) throw new OperationProtocolException(OperationError.CapacityOrConflict)

  private def toTransactionFailure(error: Throwable): TransactionFailure = error match {
    case protocol: OperationProtocolException => TransactionFailure.Rejected(protocol.error)
    case refused: Refused =>
      refused.failure match {
        case BrowserFailure.Denied            => TransactionFailure.Rejected(OperationError.HostDenied)
        case BrowserFailure.Missing           => TransactionFailure.Rejected(OperationError.NotPrepared)
        case BrowserFailure.Expired           => TransactionFailure.Rejected(OperationError.Expired)
        case BrowserFailure.Used              => TransactionFailure.Rejected(OperationError.PermitUsed)
        case BrowserFailure.Capacity          => TransactionFailure.Rejected(OperationError.CapacityExceeded)
        case BrowserFailure.Closed            => TransactionFailure.Rejected(OperationError.ScopeClosed)
        case BrowserFailure.StorageFailure    => TransactionFailure.StorageFailure
        case BrowserFailure.Settlement(value) => value
      }
    case _ => TransactionFailure.RolledBack
  }

  private def run[A](body: => A): Future[Either[BrowserFailure, A]] =
    Future.successful(
      admitted[Either[BrowserFailure, A]](error => Left(error)) {
        monitor.synchronized {
          try {
            entry()
            Right(body)
          } catch {
            case refused: Refused                    => Left(refused.failure)
            case protocol: OperationProtocolException => throw protocol
            case NonFatal(_)                         => Left(BrowserFailure.StorageFailure)
          }
        }
      }
    )

  private def resolvePrincipal(s: Store, session: SessionRow): HostPrincipal[P] = {
    val current = host.resolve(s.host, session.id, now()).getOrElse(deny())
    val time    = now()
    if (!time.isBefore(session.expiresAt) || !time.isBefore(current.expiresAt)) deny(BrowserFailure.Expired)
    current
  }

  private def pendingActivation(completion: CompletionRow, time: Instant): Boolean =
    !completion.acknowledged && time.isBefore(completion.expiresAt)

  private def lookupSession(s: Store, bindingKey: Sha256Digest, tokenHash: Sha256Digest): SessionRow = {
    val session = s.credentials.get(tokenHash).flatMap(s.sessions.get).getOrElse(deny())
    if (session.bindingKey != bindingKey || session.credentialHash != tokenHash) deny()
    session
  }

  private def identityFor(
    s: Store,
    binding: BrowserBindingSecret,
    token: Option[BrowserSessionToken],
    pending: Boolean = false
  ): BrowserIdentity[P] = {
    val key  = binding.digest
    val slot = s.slots.getOrElse(key, deny(BrowserFailure.Missing))
    token match {
      case None =>
        if (slot.current.nonEmpty || slot.replacement.nonEmpty) deny()
        issuer.identity(binding, None, slot.generation, None)
      case Some(raw) =>
        val session   = lookupSession(s, key, raw.digest)
        val principal = resolvePrincipal(s, session)
        if (slot.current.contains(session.id) && session.activeGeneration.contains(slot.generation))
          issuer.identity(binding, token, slot.generation, Some(principal), Some(session.id))
        else if (
          pending && slot.replacement.isEmpty && session.activeGeneration.isEmpty &&
          session.generation == slot.generation && s.completions.get(session.completionId).exists(pendingActivation(_, now()))
        )
          issuer.identity(binding, token, slot.generation, None)
        else deny()
    }
  }

  private def authorizeIdentity(s: Store, value: BrowserIdentity[P]): BrowserIdentity[P] = {
    if (!issuer.owns(value)) deny()
    val key  = value.authorityStamp.bindingKey
    val slot = s.slots.getOrElse(key, deny(BrowserFailure.Missing))
    val fresh = issuer.tokenDigest(value) match {
      case None =>
        if (slot.current.nonEmpty || slot.replacement.nonEmpty) deny()
        issuer.reauthorize(value, slot.generation, None, None)
      case Some(tokenHash) =>
        val session = lookupSession(s, key, tokenHash)
        if (!slot.current.contains(session.id) || !session.activeGeneration.contains(slot.generation)) deny()
        val principal = resolvePrincipal(s, session)
        issuer.reauthorize(value, slot.generation, Some(principal), Some(session.id))
    }
    if (!fresh.sameAuthority(value)) deny()
    fresh
  }

  private def elapsed(since: Instant, seconds: Long, time: Instant): Boolean =
    !time.isBefore(since.plusSeconds(seconds))

  private def checkViewStructure(s: Store, view: BrowserView[P]): Unit = {
    if (!issuer.owns(view)) deny()
    val found = s.views.getOrElse(view.qsid, deny(BrowserFailure.Missing))
    val key   = view.identity.authorityStamp.bindingKey
    if (
      found.ownership.validate(view.fence).isLeft ||
      found.connectionId != view.connectionId || found.ownership.binding != key ||
      elapsed(found.touchedAt, limits.retention.idleViewSeconds, now())
    ) deny()
    val slot = s.slots.getOrElse(key, deny())
    if (!slot.holds(view.identity.generation, view.identity.sessionId)) deny()
  }

  private def authorizeView(s: Store, view: BrowserView[P], touch: Boolean = true): BrowserIdentity[P] = {
    checkViewStructure(s, view)
    val key = view.identity.authorityStamp.bindingKey
    if (s.slots(key).replacement.nonEmpty) deny()
    val authorized = authorizeIdentity(s, view.identity)
    checkViewStructure(s, view)
    if (touch) {
      val time = now()
      store = store.copy(
        views = store.views.updated(view.qsid, store.views(view.qsid).copy(touchedAt = time)),
        bindingActivity = store.bindingActivity.updated(key, time)
      )
    }
    authorized
  }

  private def checkReplacementView(s: Store, row: ReplacementRow): Unit = {
    val found = s.views.getOrElse(row.view.qsid, deny(BrowserFailure.Missing))
    val auth  = row.predecessor.authority
    if (
      found.ownership.validate(row.view.fence).isLeft ||
      found.connectionId != row.view.connectionId || found.ownership.binding != auth.bindingKey ||
      elapsed(found.touchedAt, limits.retention.idleViewSeconds, now())
    ) deny()
    val slot = s.slots.getOrElse(auth.bindingKey, deny())
    if (!slot.holds(auth.generation, auth.sessionId)) deny()
  }

  private def reap(): Unit = {
    val time    = now()
    val history = limits.retention.historySeconds
    // Expire current sessions and pending replacements whose successor session itself has expired.
    val expiredCurrent = store.slots.collect {
      case (key, slot)
          if (slot.replacement.isEmpty && slot.current.exists(id =>
            store.sessions.get(id).exists(s => !time.isBefore(s.expiresAt))
          )) || slot.replacement.exists(id =>
            store.replacements.get(id).flatMap(_.reservation).exists(r => !time.isBefore(r.successor.expiresAt))
          ) =>
        key
    }.toSet
    val retiredSlots = expiredCurrent.iterator.collect {
      case key if store.slots(key).generation < Long.MaxValue => key -> slotDecision(store.slots(key).retire)
    }.toMap
    val slots = store.slots ++ retiredSlots
    val sessions = store.sessions.filterNot { case (_, session) =>
      elapsed(session.expiresAt, history, time)
    }
    val completions = store.completions.collect {
      case (id, c) if sessions.contains(c.sessionId) =>
        id -> (if (c.sealedMaterial.nonEmpty && !time.isBefore(c.expiresAt)) c.copy(sealedMaterial = None) else c)
    }
    val ceremonies = store.ceremonies.filter { case (_, record) =>
      !elapsed(record.expiresAt, history, time) || completions.contains(record.completionId)
    }
    val replacements = store.replacements.filter { case (id, _) => ceremonies.contains(id) }
    val retiredViews = store.views.map { case (qsid, row) =>
      val expired = expiredCurrent(row.ownership.binding) || elapsed(row.touchedAt, limits.retention.idleViewSeconds, time)
      qsid -> (if (row.ownership.owner.nonEmpty && expired) row.released else row)
    }
    val removedViews = retiredViews.filter { case (_, row) =>
      row.ownership.owner.isEmpty && row.ownership.epoch.toLong < Long.MaxValue &&
      elapsed(row.touchedAt, limits.retention.idleViewSeconds, time)
    }
    val views    = retiredViews -- removedViews.keySet
    val activity = store.bindingActivity ++ retiredSlots.keysIterator.map(_ -> time)
    val referencedBindings = sessions.valuesIterator.map(_.bindingKey).toSet ++
      ceremonies.valuesIterator.map(_.bindingKey) ++ views.valuesIterator.map(_.ownership.binding)
    val removedBindings = slots.filter { case (key, slot) =>
      slot.generation < Long.MaxValue && slot.current.isEmpty && slot.replacement.isEmpty &&
      !referencedBindings(key) &&
      activity.get(key).exists(elapsed(_, limits.retention.idleBindingSeconds, time))
    }
    val nextBindingFloor = removedBindings.valuesIterator.map(_.generation + 1L).foldLeft(store.bindingFloor)(math.max)
    val nextViewFloor    = removedViews.valuesIterator.map(_.ownership.epoch.toLong + 1L).foldLeft(store.viewFloor)(math.max)
    store = store.copy(
      slots = slots -- removedBindings.keySet,
      sessions = sessions,
      credentials = store.credentials.filter { case (_, id) => sessions.contains(id) },
      completions = completions,
      ceremonies = ceremonies,
      replacements = replacements,
      views = views,
      bindingActivity = activity -- removedBindings.keySet,
      bindingFloor = nextBindingFloor,
      viewFloor = nextViewFloor
    )
  }

  override def inspectPrincipal(binding: BrowserBindingSecret, token: Option[BrowserSessionToken])(using
    Effect[Future]
  ): Future[Either[BrowserFailure, Option[P]]] = run {
    if (!secretsPresent(binding, token)) deny()
    if (token.isEmpty && !store.slots.contains(binding.digest)) None
    else identityFor(store, binding, token, pending = true).principal.map(_.value)
  }

  def capture(
    binding: BrowserBindingSecret,
    token: Option[BrowserSessionToken],
    activate: Boolean
  ): Future[Either[BrowserFailure, BrowserIdentity[P]]] = run {
    if (!secretsPresent(binding, token)) deny()
    reap()
    val key    = binding.digest
    var staged = store
    if (!staged.slots.contains(key)) {
      if (token.nonEmpty) deny()
      val anonymousCount = staged.slots.valuesIterator.count(s => s.current.isEmpty && s.replacement.isEmpty)
      if (staged.slots.size >= limits.retainedBindings || anonymousCount >= limits.anonymousBindings)
        deny(BrowserFailure.Capacity)
      staged = staged.copy(slots = staged.slots.updated(key, BrowserSlot.initial(staged.bindingFloor)))
    }
    if (activate) token.foreach { raw =>
      val session = lookupSession(staged, key, raw.digest)
      val slot    = staged.slots(key)
      resolvePrincipal(staged, session)
      if (session.activeGeneration.isEmpty) {
        val completion = staged.completions.getOrElse(session.completionId, deny())
        if (slot.generation != session.generation || !now().isBefore(completion.expiresAt)) deny()
        val activatedSlot = slot.replacement match {
          case Some(ceremonyId) =>
            val reservation = staged.replacements(ceremonyId).reservation.getOrElse(deny())
            if (
              reservation.successor.sessionId != session.id ||
              replacementRecovery(staged, reservation, key, Some(raw.digest)) != BrowserReplacementAvailability.ActivationAvailable
            ) deny()
            slotDecision(slot.activateReplacement(reservation, now()))
          case None =>
            slotDecision(slot.activate(session.id, session.generation))
        }
        val nextHost = host.acknowledge(staged.host, completion.hostCompletionId, session.id, now())
        val updatedViews =
          if (slot.replacement.isEmpty) staged.views
          else staged.views.map { case (qsid, row) =>
            qsid -> (if (row.ownership.binding == key) row.released else row)
          }
        staged = staged.copy(
          host = nextHost,
          slots = staged.slots.updated(key, activatedSlot),
          sessions = staged.sessions.updated(session.id, session.copy(activeGeneration = Some(activatedSlot.generation))),
          completions = staged.completions.updated(
            session.completionId,
            completion.copy(sealedMaterial = None, acknowledged = true)
          ),
          views = updatedViews
        )
      }
    }
    val captured = identityFor(staged, binding, token, pending = !activate)
    store = staged.copy(bindingActivity = staged.bindingActivity.updated(key, now()))
    captured
  }

  def claim(
    identity: BrowserIdentity[P],
    qsid: Qsid,
    connectionId: ConnectionId,
    existingOnly: Boolean
  ): Future[Either[BrowserFailure, BrowserView[P]]] = run {
    reap()
    val authorized = authorizeIdentity(store, identity)
    val key        = authorized.authorityStamp.bindingKey
    val existing   = store.views.get(qsid)
    if (existingOnly && existing.isEmpty) deny(BrowserFailure.Missing)
    val activeForBinding = store.views.count { case (id, row) =>
      id != qsid && row.ownership.binding == key && row.ownership.owner.nonEmpty
    }
    if (activeForBinding >= limits.activeViewsPerBinding) deny(BrowserFailure.Capacity)
    if (existing.isEmpty && store.views.size >= limits.retainedViews) deny(BrowserFailure.Capacity)
    val owner = ViewOwnerId.fromUuid(newId())
    val ownership = existing match {
      case Some(current) =>
        ownershipDecision(current.ownership.acquire(key, current.ownership.epoch, owner))
      case None =>
        val floor = ViewOwnershipEpoch.fromLong(store.viewFloor).toOption.get
        ownershipDecision(ViewOwnership.firstClaim(qsid.viewKey, key, floor, owner))
    }
    val time = now()
    store = store.copy(
      views = store.views.updated(qsid, ViewRow(ownership, connectionId, time)),
      bindingActivity = store.bindingActivity.updated(key, time)
    )
    issuer.view(authorized, qsid, connectionId, owner.toUuid, ownership.epoch.toLong)
  }

  def authorize(view: BrowserView[P]): Future[Either[BrowserFailure, BrowserIdentity[P]]] = run(authorizeView(store, view))

  def release(view: BrowserView[P]): Future[Unit] = {
    monitor.synchronized {
      if (inTransaction.get()) throw new OperationProtocolException(OperationError.TransactionRequired)
      if (issuer.owns(view)) store.views.get(view.qsid).foreach { row =>
        row.ownership.release(view.fence).foreach { released =>
          store = store.copy(views = store.views.updated(view.qsid, row.copy(ownership = released, touchedAt = now())))
        }
      }
    }
    Future.unit
  }

  private def ordinaryCeremony(
    s: Store,
    value: BrowserCeremony,
    touch: Boolean = true
  ): (BrowserView[P], BrowserCeremonyRecord) = {
    if (s.replacements.contains(value.id)) deny()
    val view       = issuer.viewOf(value).getOrElse(deny())
    val authorized = authorizeView(s, view, touch = touch)
    val record     = s.ceremonies.getOrElse(value.id, deny(BrowserFailure.Missing))
    ceremonyDecision(record.validate(authorized.authorityStamp.bindingKey, authorized.generation, value.purpose, now()))
    if (record.expiresAt != value.expiresAt || record.challenge != value.challenge) deny()
    (view, record)
  }

  private def enforceCeremonyQuota(bindingKey: Sha256Digest): Unit =
    if (
      store.ceremonies.size >= limits.retainedCeremonies ||
      store.ceremonies.valuesIterator.count(_.bindingKey == bindingKey) >= limits.ceremoniesPerBinding
    ) deny(BrowserFailure.Capacity)

  def begin(view: BrowserView[P], purpose: String): Future[Either[BrowserFailure, BrowserCeremony]] = run {
    reap()
    val authorized = authorizeView(store, view)
    if (purpose.isEmpty || purpose.length > 96) deny()
    val key = authorized.authorityStamp.bindingKey
    enforceCeremonyQuota(key)
    val id         = CeremonyId(newId())
    val completion = newId()
    val record     = BrowserCeremonyRecord.begin(id, completion, key, authorized.generation, purpose, now().plusSeconds(limits.ceremonySeconds))
    store = store.copy(ceremonies = store.ceremonies.updated(id, record))
    issuer.ceremony(view, id, purpose, record.expiresAt, None)
  }

  def bindChallenge(ceremony: BrowserCeremony, challenge: BrowserChallenge): Future[Either[BrowserFailure, BrowserCeremony]] =
    run {
      val (view, record) = ordinaryCeremony(store, ceremony)
      val bound          = ceremonyDecision(record.bind(challenge))
      store = store.copy(ceremonies = store.ceremonies.updated(ceremony.id, bound))
      issuer.ceremony(view, ceremony.id, ceremony.purpose, ceremony.expiresAt, Some(challenge))
    }

  def resume(view: BrowserView[P], id: CeremonyId, purpose: String): Future[Either[BrowserFailure, BrowserCeremony]] =
    run {
      val authorized = authorizeView(store, view)
      if (store.replacements.contains(id)) deny()
      val record = store.ceremonies.getOrElse(id, deny(BrowserFailure.Missing))
      ceremonyDecision(record.validate(authorized.authorityStamp.bindingKey, authorized.generation, purpose, now()))
      if (record.phase != BrowserCeremonyPhase.Begun && record.phase != BrowserCeremonyPhase.Challenged)
        deny(BrowserFailure.Used)
      issuer.ceremony(view, id, purpose, record.expiresAt, record.challenge)
    }

  def pending(view: BrowserView[P]): Future[Either[BrowserFailure, Option[BrowserContinuation]]] = run {
    val authorized = authorizeView(store, view)
    val key        = authorized.authorityStamp.bindingKey
    val time       = now()
    val matching = store.ceremonies.valuesIterator.filter { record =>
      !store.replacements.contains(record.id) &&
      record.bindingKey == key &&
      record.generation == authorized.generation &&
      time.isBefore(record.expiresAt) &&
      (record.phase == BrowserCeremonyPhase.Challenged ||
        record.phase == BrowserCeremonyPhase.Admitted ||
        (record.phase == BrowserCeremonyPhase.Committed && store.completions.get(record.completionId).exists { c =>
          store.sessions.get(c.sessionId).exists { session =>
            !c.acknowledged && c.sealedMaterial.nonEmpty && c.deliveries < limits.maxDeliveries &&
            time.isBefore(c.expiresAt) && time.isBefore(session.expiresAt) &&
            host.resolve(store.host, session.id, time).exists(p => time.isBefore(p.expiresAt))
          }
        }))
    }
    matching
      .foldLeft(Option.empty[BrowserCeremonyRecord]) { (selected, record) =>
        selected match {
          case Some(previous)
              if previous.expiresAt.isAfter(record.expiresAt) ||
                (previous.expiresAt == record.expiresAt && previous.id.value.toString > record.id.value.toString) =>
            selected
          case _ => Some(record)
        }
      }
      .map { record =>
        val expires =
          if (record.phase == BrowserCeremonyPhase.Committed) store.completions(record.completionId).expiresAt
          else record.expiresAt
        BrowserContinuation(
          record.id,
          record.purpose,
          record.challenge,
          record.phase != BrowserCeremonyPhase.Challenged,
          expires
        )
      }
  }

  def recover(view: BrowserView[P], id: CeremonyId): Future[Either[BrowserFailure, BrowserRecovery]] = run {
    val authorized = authorizeView(store, view)
    if (store.replacements.contains(id)) deny()
    val record = store.ceremonies.getOrElse(id, deny(BrowserFailure.Missing))
    ceremonyDecision(record.validate(authorized.authorityStamp.bindingKey, authorized.generation, record.purpose, now()))
    record.phase match {
      case BrowserCeremonyPhase.Committed =>
        val completion = store.completions.getOrElse(record.completionId, deny(BrowserFailure.Missing))
        if (completion.acknowledged || completion.sealedMaterial.isEmpty || completion.deliveries >= limits.maxDeliveries)
          deny(BrowserFailure.Used)
        if (!now().isBefore(completion.expiresAt)) deny(BrowserFailure.Expired)
        val session = store.sessions.getOrElse(completion.sessionId, deny(BrowserFailure.Missing))
        val slot    = store.slots.getOrElse(session.bindingKey, deny())
        if (session.activeGeneration.nonEmpty || session.generation != slot.generation) deny()
        resolvePrincipal(store, session)
        BrowserRecovery.Committed(issuer.committed(record.completionId))
      case _ =>
        store = store.copy(ceremonies = store.ceremonies.updated(id, record.reconciled))
        BrowserRecovery.NotCommitted
    }
  }

  def deliver(completionId: UUID, binding: BrowserBindingSecret): Future[Option[BrowserSessionToken]] =
    Future.successful(
      admitted[Option[BrowserSessionToken]](_ => None) {
        monitor.synchronized {
          try {
            entry()
            if (binding == null) deny()
            val key        = binding.digest
            val completion = store.completions.getOrElse(completionId, deny(BrowserFailure.Missing))
            val session    = store.sessions.getOrElse(completion.sessionId, deny(BrowserFailure.Missing))
            val slot       = store.slots.getOrElse(session.bindingKey, deny())
            if (slot.replacement.exists(id => store.ceremonies.get(id).forall(_.completionId != completionId))) deny()
            store.replacements.valuesIterator
              .find(_.reservation.exists(_.attempt.ceremony.completionId == completionId))
              .foreach { row =>
                if (
                  replacementRecovery(store, row.reservation.get, key, None) !=
                    BrowserReplacementAvailability.DeliveryAvailable
                ) deny()
              }
            if (
              session.bindingKey != key || session.activeGeneration.nonEmpty ||
              slot.generation != session.generation || completion.acknowledged ||
              !now().isBefore(completion.expiresAt) || completion.deliveries >= limits.maxDeliveries
            ) deny()
            resolvePrincipal(store, session)
            val envelope  = completion.sealedMaterial.getOrElse(deny(BrowserFailure.Used))
            val token     = openToken(envelope, key, completionId, session.credentialHash)
            val nextCount = completion.deliveries + 1
            val nextMat   = if (nextCount >= limits.maxDeliveries) None else Some(envelope)
            store = store.copy(
              completions = store.completions.updated(
                completionId,
                completion.copy(deliveries = nextCount, sealedMaterial = nextMat)
              )
            )
            Some(token)
          } catch {
            case protocol: OperationProtocolException => throw protocol
            case _: Refused                           => None
            case NonFatal(_)                          => None
          }
        }
      }
    )

  def logout(binding: BrowserBindingSecret, token: Option[BrowserSessionToken]): Future[Either[BrowserFailure, Unit]] =
    run {
      if (!secretsPresent(binding, token)) deny()
      val key = binding.digest
      store.slots.get(key).foreach { slot =>
        val replacementOwners = slot.replacement.nonEmpty || store.replacements.valuesIterator
          .exists(_.reservation.exists(res => slot.current.contains(res.successor.sessionId)))
        val retired      = slotDecision(slot.retire)
        val removedCreds = store.sessions.valuesIterator.filter(_.bindingKey == key).map(_.credentialHash).toSet
        val updatedCompletions = store.completions.map { case (cid, c) =>
          if (store.sessions.get(c.sessionId).exists(_.bindingKey == key)) cid -> c.copy(sealedMaterial = None)
          else cid -> c
        }
        val updatedViews =
          if (!replacementOwners) store.views
          else store.views.map { case (qsid, row) =>
            qsid -> (if (row.ownership.binding == key) row.released else row)
          }
        store = store.copy(
          slots = store.slots.updated(key, retired),
          credentials = store.credentials -- removedCreds,
          completions = updatedCompletions,
          views = updatedViews
        )
      }
    }

  def prepare(ceremony: BrowserCeremony)(
    hostFn: Tx => HostSessionPrepared
  ): Future[Either[TransactionFailure, CommittedAuthentication]] = Future.successful(
    admitted[Either[TransactionFailure, CommittedAuthentication]](failure => Left(toTransactionFailure(new Refused(failure)))) {
      monitor.synchronized {
        try {
          entry()
          if (!issuer.admit(ceremony)) deny(BrowserFailure.Used)
          val (view, record) = ordinaryCeremony(store, ceremony)
          val admittedCer    = ceremonyDecision(record.admit)
          store = store.copy(ceremonies = store.ceremonies.updated(ceremony.id, admittedCer))
          val tx = new Transaction(store.host, () => now())
          inTransaction.set(true)
          try {
            val prepared = hostFn(tx)
            ordinaryCeremony(store, ceremony, touch = false)
            if (prepared.expiresAt.isAfter(now().plusSeconds(limits.retention.maxSessionSeconds)))
              deny(BrowserFailure.Expired)
            val suppliedDigest = issuer.preparedCredentialDigest(prepared)
            if (store.sessions.valuesIterator.exists(_.credentialHash == suppliedDigest)) deny()
            val derived  = issuer.deriveCredential(ceremony, issuerKey, prepared, scope, admittedCer.completionId)
            val credHash = derived.digest
            requireNewSession(prepared.sessionId, credHash, admittedCer.completionId)
            if (store.completions.valuesIterator.count(_.sealedMaterial.nonEmpty) >= limits.deliveryMaterials)
              deny(BrowserFailure.Capacity)
            val staged = store.copy(host = tx.hostState)
            authorizeView(staged, view, touch = false)
            val session = SessionRow(
              prepared.sessionId,
              admittedCer.bindingKey,
              credHash,
              admittedCer.generation,
              prepared.expiresAt,
              admittedCer.completionId
            )
            val resolved = resolvePrincipal(staged, session)
            if (prepared.expiresAt.isAfter(resolved.expiresAt)) deny(BrowserFailure.Expired)
            admittedCer.challenge.foreach { expected =>
              if (resolved.subject != expected.subject || resolved.policyVersion != expected.policyVersion) deny()
            }
            val deliveryDeadline = List(now().plusSeconds(limits.deliverySeconds), admittedCer.expiresAt, prepared.expiresAt).min
            if (!now().isBefore(deliveryDeadline)) deny(BrowserFailure.Expired)
            val committed = ceremonyDecision(admittedCer.committed)
            val envelope  = sealToken(derived, admittedCer.bindingKey, admittedCer.completionId)
            // Recheck ceremony and effective deadline after vault sealing and immediately before publish.
            ordinaryCeremony(store, ceremony, touch = false)
            val publishTime = now()
            if (
              !publishTime.isBefore(deliveryDeadline) || !publishTime.isBefore(prepared.expiresAt) ||
              !publishTime.isBefore(resolved.expiresAt)
            ) deny(BrowserFailure.Expired)
            store = staged.copy(
              sessions = staged.sessions.updated(session.id, session),
              credentials = staged.credentials.updated(credHash, session.id),
              completions = staged.completions.updated(
                admittedCer.completionId,
                CompletionRow(session.id, prepared.completionId, deliveryDeadline, Some(envelope))
              ),
              ceremonies = staged.ceremonies.updated(ceremony.id, committed)
            )
            Right(issuer.committed(admittedCer.completionId))
          } finally { tx.close(); inTransaction.set(false) }
        } catch {
          case NonFatal(error) => Left(toTransactionFailure(error))
        }
      }
    }
  )

  private def replacementCeremony(
    s: Store,
    value: BrowserReplacementCeremony,
    touch: Boolean = true
  ): (BrowserView[P], ReplacementRow, BrowserCeremonyRecord) = {
    val view       = issuer.viewOf(value).getOrElse(deny())
    val row        = s.replacements.getOrElse(value.id, deny())
    val authorized = authorizeView(s, view, touch = touch)
    val record     = s.ceremonies.getOrElse(value.id, deny())
    ceremonyDecision(record.validate(authorized.authorityStamp.bindingKey, authorized.generation, value.purpose, now()))
    if (
      view.fence != row.view.fence || view.connectionId != row.view.connectionId ||
      authorized.authorityStamp != row.predecessor.authority ||
      record.expiresAt != value.expiresAt || record.challenge != value.challenge
    ) deny()
    (view, row, record)
  }

  def beginReplacement(view: BrowserView[P], purpose: String): Future[Either[BrowserFailure, BrowserReplacementCeremony]] =
    run {
      reap()
      val authorized = authorizeView(store, view)
      val sessionId  = authorized.sessionId.getOrElse(deny())
      if (authorized.host.isEmpty || purpose.isEmpty || purpose.length > 96) deny()
      val key = authorized.authorityStamp.bindingKey
      enforceCeremonyQuota(key)
      val credHash   = issuer.tokenDigest(authorized).getOrElse(store.sessions(sessionId).credentialHash)
      val id         = CeremonyId(newId())
      val completion = newId()
      val record     = BrowserCeremonyRecord.begin(id, completion, key, authorized.generation, purpose, now().plusSeconds(limits.ceremonySeconds))
      val pred       = BrowserReplacementPredecessor(scope, authorized.authorityStamp, credHash, view.fence)
      store = store.copy(
        ceremonies = store.ceremonies.updated(id, record),
        replacements = store.replacements.updated(id, ReplacementRow(pred, ReplacementView(view.qsid, view.fence, view.connectionId)))
      )
      issuer.replacementCeremony(view, id, purpose, record.expiresAt, None)
    }

  def bindReplacementChallenge(
    ceremony: BrowserReplacementCeremony,
    challenge: BrowserChallenge
  ): Future[Either[BrowserFailure, BrowserReplacementCeremony]] = run {
    val (view, row, record) = replacementCeremony(store, ceremony)
    val original            = row.predecessor.authority.host.getOrElse(deny())
    if (challenge.subject != original.subject || challenge.policyVersion != original.policyVersion) deny()
    val bound = ceremonyDecision(record.bind(challenge))
    store = store.copy(ceremonies = store.ceremonies.updated(ceremony.id, bound))
    issuer.replacementCeremony(view, ceremony.id, ceremony.purpose, ceremony.expiresAt, Some(challenge))
  }

  def resumeReplacement(
    view: BrowserView[P],
    id: CeremonyId,
    purpose: String
  ): Future[Either[BrowserFailure, BrowserReplacementCeremony]] = run {
    val authorized = authorizeView(store, view)
    val row        = store.replacements.getOrElse(id, deny())
    val record     = store.ceremonies.getOrElse(id, deny(BrowserFailure.Missing))
    ceremonyDecision(record.validate(authorized.authorityStamp.bindingKey, authorized.generation, purpose, now()))
    if (
      authorized.authorityStamp != row.predecessor.authority || view.qsid != row.view.qsid ||
      (record.phase != BrowserCeremonyPhase.Begun && record.phase != BrowserCeremonyPhase.Challenged)
    ) deny()
    store = store.copy(
      replacements = store.replacements.updated(id, row.copy(view = ReplacementView(view.qsid, view.fence, view.connectionId)))
    )
    issuer.replacementCeremony(view, id, purpose, record.expiresAt, record.challenge)
  }

  def prepareReplacement(ceremony: BrowserReplacementCeremony, invocation: BrowserReplacementInvocation)(
    hostFn: Tx => HostSessionPrepared
  ): Future[Either[TransactionFailure, CommittedReplacement]] = Future.successful(
    admitted[Either[TransactionFailure, CommittedReplacement]](failure => Left(toTransactionFailure(new Refused(failure)))) {
      monitor.synchronized {
        try {
          entry()
          if (!issuer.admitReplacement(ceremony, invocation)) deny(BrowserFailure.Used)
          val (_, row, original) = replacementCeremony(store, ceremony)
          val admittedCer        = ceremonyDecision(original.admit)
          store = store.copy(ceremonies = store.ceremonies.updated(ceremony.id, admittedCer))
          if (
            admittedCer.generation == Long.MaxValue ||
            store.completions.valuesIterator.count(_.sealedMaterial.nonEmpty) >= limits.deliveryMaterials
          ) deny(BrowserFailure.Capacity)
          val tx = new Transaction(store.host, () => now())
          inTransaction.set(true)
          try {
            val prepared = hostFn(tx)
            if (prepared.expiresAt.isAfter(now().plusSeconds(limits.retention.maxSessionSeconds)))
              deny(BrowserFailure.Expired)
            val suppliedDigest = issuer.preparedCredentialDigest(prepared)
            if (store.sessions.valuesIterator.exists(_.credentialHash == suppliedDigest)) deny()
            val derived  = issuer.deriveReplacementCredential(ceremony, invocation, issuerKey, prepared, scope, admittedCer.completionId)
            val credHash = derived.digest
            requireNewSession(prepared.sessionId, credHash, admittedCer.completionId)
            val staged = store.copy(host = tx.hostState)
            val session = SessionRow(
              prepared.sessionId,
              admittedCer.bindingKey,
              credHash,
              admittedCer.generation,
              prepared.expiresAt,
              admittedCer.completionId,
              replacement = Some(ceremony.id)
            )
            val successor = resolvePrincipal(staged, session)
            val deadline  = List(now().plusSeconds(limits.deliverySeconds), admittedCer.expiresAt, prepared.expiresAt).min
            val predecessorLive = host
              .resolve(staged.host, row.predecessor.authority.sessionId.get, now())
              .exists(p => now().isBefore(p.expiresAt))
            val reservation = ceremonyDecision(
              BrowserReplacementAttempt(admittedCer, row.predecessor).prepare(
                BrowserReplacementSuccessor(session.id, credHash, successor.stamp, prepared.expiresAt),
                predecessorLive,
                deadline,
                now()
              )
            )
            checkReplacementView(staged, row)
            val slot = staged.slots(admittedCer.bindingKey)
            if (slot.replacement.nonEmpty || !now().isBefore(deadline)) deny()
            val reserved = slotDecision(slot.reserve(reservation))
            val envelope = sealToken(derived, admittedCer.bindingKey, admittedCer.completionId)
            // Recheck view, captured predecessor expiry, and effective deadlines after vault sealing.
            checkReplacementView(staged, row)
            val publishTime        = now()
            val predecessorExpires = row.predecessor.authority.host.map(_.expiresAt).getOrElse(deny())
            val predecessorSessionExpires = row.predecessor.authority.sessionId
              .flatMap(store.sessions.get)
              .map(_.expiresAt)
              .getOrElse(deny())
            if (
              !publishTime.isBefore(predecessorExpires) || !publishTime.isBefore(predecessorSessionExpires) ||
              !publishTime.isBefore(admittedCer.expiresAt) || !publishTime.isBefore(deadline) ||
              !publishTime.isBefore(prepared.expiresAt) || !publishTime.isBefore(successor.expiresAt)
            ) deny(BrowserFailure.Expired)
            store = staged.copy(
              slots = staged.slots.updated(admittedCer.bindingKey, reserved),
              sessions = staged.sessions.updated(session.id, session),
              credentials = (staged.credentials - row.predecessor.credentialHash).updated(credHash, session.id),
              completions = staged.completions.updated(
                admittedCer.completionId,
                CompletionRow(session.id, prepared.completionId, deadline, Some(envelope))
              ),
              ceremonies = staged.ceremonies.updated(ceremony.id, reservation.attempt.ceremony),
              replacements = staged.replacements.updated(ceremony.id, row.copy(reservation = Some(reservation)))
            )
            Right(issuer.committedReplacement(ceremony, invocation, admittedCer.completionId))
          } finally { tx.close(); inTransaction.set(false) }
        } catch {
          case NonFatal(error) => Left(toTransactionFailure(error))
        }
      }
    }
  )

  private def replacementRecovery(
    s: Store,
    reservation: BrowserReplacementReservation,
    bindingKey: Sha256Digest,
    credentialHash: Option[Sha256Digest]
  ): BrowserReplacementAvailability = {
    val slot       = s.slots.getOrElse(bindingKey, deny())
    val completion = s.completions.get(reservation.attempt.ceremony.completionId)
    val time       = now()
    val successor = s.sessions
      .get(reservation.successor.sessionId)
      .filter { session =>
        session.bindingKey == bindingKey && session.credentialHash == reservation.successor.credentialHash &&
        s.credentials.get(session.credentialHash).contains(session.id) && time.isBefore(session.expiresAt) &&
        (if (session.activeGeneration.nonEmpty)
           slot.current.contains(session.id) && session.activeGeneration.contains(slot.generation)
         else session.generation == slot.generation && slot.replacement.contains(reservation.attempt.ceremony.id))
      }
      .flatMap(session => host.resolve(s.host, session.id, time))
      .filter(p => time.isBefore(p.expiresAt))
    ceremonyDecision(
      reservation.recover(
        scope,
        bindingKey,
        slot.generation,
        slot.current,
        slot.replacement,
        successor.map(_.stamp),
        credentialHash,
        completion.exists(_.sealedMaterial.nonEmpty),
        completion.map(c => math.max(0, limits.maxDeliveries - c.deliveries)).getOrElse(0),
        time
      )
    )
  }

  def admitReplacementCompletion(
    handoff: CommittedReplacement,
    invocation: BrowserReplacementInvocation
  ): Future[Either[BrowserFailure, BrowserReplacementControl]] = run {
    if (!issuer.owns(handoff) || !issuer.owns(invocation)) deny()
    val row         = store.replacements.getOrElse(handoff.ceremonyId, deny())
    val reservation = row.reservation.getOrElse(deny())
    checkReplacementView(store, row)
    if (
      row.view.fence != handoff.fence || row.view.connectionId != handoff.connectionId ||
      row.predecessor.authority != handoff.authority || reservation.attempt.ceremony.completionId != handoff.completionId ||
      replacementRecovery(store, reservation, row.predecessor.authority.bindingKey, None) !=
        BrowserReplacementAvailability.DeliveryAvailable
    ) deny()
    issuer.replacementControl(handoff, invocation).getOrElse(deny())
  }

  private def requestReplacement(request: BrowserReplacementRequest): Option[(ReplacementRow, BrowserCeremonyRecord)] = {
    val key  = request.binding.digest
    val slot = store.slots.get(key)
    val selected = request.ceremonyId.orElse(slot.flatMap(_.replacement)) match {
      case Some(id) => store.replacements.get(id).map(id -> _)
      case None =>
        for {
          currentSlot <- slot
          current     <- currentSlot.current
          hash        <- request.token.map(_.digest)
          session     <- store.sessions.get(current)
          if session.bindingKey == key && session.credentialHash == hash &&
            store.credentials.get(hash).contains(current) && session.activeGeneration.contains(currentSlot.generation)
          id  <- session.replacement
          row <- store.replacements.get(id)
          if row.predecessor.authority.bindingKey == key && row.reservation.exists { res =>
            currentSlot.generation > 0 && row.predecessor.authority.generation == currentSlot.generation - 1L &&
            res.successor.credentialHash == hash && res.successor.sessionId == current
          }
        } yield id -> row
    }
    selected.flatMap { case (id, row) =>
      if (
        row.predecessor.authority.bindingKey != key || request.token.exists { t =>
          val hash = t.digest
          hash != row.predecessor.credentialHash && !row.reservation.exists(_.successor.credentialHash == hash)
        }
      ) deny()
      store.ceremonies.get(id).map(row -> _)
    }
  }

  private def recoverIn(request: BrowserReplacementRequest, reconcile: Boolean): Option[(BrowserReplacementRecovery, Boolean)] =
    requestReplacement(request).map { case (row, record) =>
      row.reservation match {
        case Some(reservation) =>
          val available = replacementRecovery(store, reservation, request.binding.digest, request.token.map(_.digest))
          BrowserReplacementRecovery.fromAvailability(available, issuer.replacementDelivery(request, record.completionId))
        case None =>
          val captured = row.predecessor.authority
          val slot     = store.slots.getOrElse(captured.bindingKey, deny())
          if (!slot.holds(captured.generation, captured.sessionId)) deny()
          if (reconcile) store = store.copy(ceremonies = store.ceremonies.updated(record.id, record.reconciled))
          (BrowserReplacementRecovery.NotCommitted, false)
      }
    }

  def recoverReplacement(request: BrowserReplacementRequest): Future[Either[BrowserFailure, BrowserReplacementRecovery]] =
    run(recoverIn(request, reconcile = true).map(_._1).getOrElse(deny(BrowserFailure.Missing)))

  def replacementPending(request: BrowserReplacementRequest): Future[Either[BrowserFailure, Boolean]] = run {
    val pending = store.slots.get(request.binding.digest).exists(_.replacement.nonEmpty)
    (request.ceremonyId.nonEmpty || pending) && recoverIn(request, reconcile = false).exists(_._2)
  }

  def deliverReplacement(
    request: BrowserReplacementRequest,
    delivery: BrowserReplacementDelivery
  ): Future[Either[BrowserFailure, BrowserSessionToken]] = run {
    if (!issuer.consumeReplacementDelivery(delivery, request)) deny()
    val (row, record) = requestReplacement(request).getOrElse(deny(BrowserFailure.Missing))
    val reservation   = row.reservation.getOrElse(deny())
    if (
      record.completionId != delivery.completionId ||
      replacementRecovery(store, reservation, request.binding.digest, request.token.map(_.digest)) !=
        BrowserReplacementAvailability.DeliveryAvailable
    ) deny()
    val completion = store.completions(record.completionId)
    val session    = store.sessions(completion.sessionId)
    val envelope   = completion.sealedMaterial.getOrElse(deny())
    val token      = openToken(envelope, request.binding.digest, record.completionId, session.credentialHash)
    val nextCount  = completion.deliveries + 1
    val nextMat    = if (nextCount >= limits.maxDeliveries) None else Some(envelope)
    store = store.copy(
      completions = store.completions.updated(record.completionId, completion.copy(deliveries = nextCount, sealedMaterial = nextMat))
    )
    token
  }

  def withSuccessorCompletion[A](view: BrowserView[P])(
    hostFn: (Tx, VerifiedSuccessorCompletion) => A
  ): Future[Either[TransactionFailure, A]] = {
    val entered = new AtomicBoolean()
    Future.successful(
      admitted[Either[TransactionFailure, A]](failure => Left(toTransactionFailure(new Refused(failure)))) {
        monitor.synchronized {
          try {
            entry()
            if (!entered.compareAndSet(false, true)) deny(BrowserFailure.Used)
            val authorized  = authorizeView(store, view)
            val id          = authorized.sessionId.getOrElse(deny())
            val reservation = store.replacements.valuesIterator.flatMap(_.reservation).find(_.successor.sessionId == id).getOrElse(deny())
            if (!authorized.host.exists(_.stamp == reservation.successor.principal)) deny()
            val completion = store.completions(reservation.attempt.ceremony.completionId)
            val tx         = new Transaction(store.host, () => now())
            inTransaction.set(true)
            try {
              val value = hostFn(tx, issuer.successorCompletion(completion.hostCompletionId, id))
              authorizeView(store.copy(host = tx.hostState), view, touch = false)
              store = store.copy(host = tx.hostState)
              Right(value)
            } finally { tx.close(); inTransaction.set(false) }
          } catch {
            case NonFatal(error) => Left(toTransactionFailure(error))
          }
        }
      }
    )
  }

  def maintenance(): Future[Unit] = {
    monitor.synchronized {
      if (inTransaction.get()) throw new OperationProtocolException(OperationError.TransactionRequired)
      if (!issuer.isClosed) reap()
    }
    Future.unit
  }

  def close(): Future[Unit] = {
    if (inTransaction.get() || inOperation.get() > 0)
      throw new OperationProtocolException(OperationError.TransactionRequired)
    admission.synchronized {
      closing = true
      while (activeJobs > 0) admission.wait()
    }
    monitor.synchronized {
      issuer.close()
      java.util.Arrays.fill(issuerKey, 0.toByte)
    }
    Future.unit
  }

  // Test inspection hooks for conformance fixtures.
  def hostSnapshot: H = monitor.synchronized(store.host)
  def mutateHost(change: H => H): Unit = monitor.synchronized {
    store = store.copy(host = change(store.host))
  }
  def deliveryMaterialCount: Long = monitor.synchronized(store.completions.valuesIterator.count(_.sealedMaterial.nonEmpty).toLong)
  def seedViewEpoch(qsid: Qsid, epoch: Long): Unit = monitor.synchronized {
    store.views.get(qsid).foreach { row =>
      val seeded = ViewOwnership.reconstitute(
        row.ownership.view,
        row.ownership.binding,
        ViewOwnershipEpoch.fromLong(epoch).toOption.get,
        row.ownership.owner
      ).get
      store = store.copy(views = store.views.updated(qsid, row.copy(ownership = seeded)))
    }
  }
  def storedViewOwnership(qsid: Qsid): Option[(Long, Boolean)] = monitor.synchronized {
    store.views.get(qsid).map(row => (row.ownership.epoch.toLong, row.ownership.owner.nonEmpty))
  }
}
