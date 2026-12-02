package spoonbill.auth

import java.time.Instant
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import scala.util.control.{NoStackTrace, NonFatal}
import spoonbill.core.auth.{
  BrowserCeremonyError,
  BrowserCeremonyPhase,
  BrowserCeremonyRecord,
  BrowserChallenge,
  BrowserContinuation,
  BrowserOwnership,
  BrowserPersistenceLimits,
  BrowserPersistenceUsage,
  BrowserProviderCapabilities,
  BrowserProviderScope,
  BrowserReplacementAttempt,
  BrowserReplacementAvailability,
  BrowserReplacementPredecessor,
  BrowserReplacementReservation,
  BrowserReplacementSuccessor,
  BrowserSlotError,
  CeremonyId,
  HostPrincipal
}
import spoonbill.Qsid
import spoonbill.effect.{DrainGateMachine, Effect}
import spoonbill.core.security.Identifiers.{ConnectionId, ViewOwnerId}
import spoonbill.core.security.Versions.ViewOwnershipEpoch
import spoonbill.core.security.ViewOwnership
import spoonbill.security.transaction.{Direct, OperationError, OperationProtocolException, TransactionFailure}
import spoonbill.server.{BrowserBindingSecret, BrowserSecrets, BrowserSessionToken}

object InMemoryBrowserPersistence {

  /**
   * Pure host decisions over immutable state. No I/O, detached work or mutable
   * references: returned state joins the browser mutation's atomic publication.
   */
  trait Host[H, P] {
    def resolve(state: H, sessionId: UUID, now: Instant): Option[HostPrincipal[P]]
    def acknowledge(state: H, completionId: UUID, sessionId: UUID, now: Instant): H = state
    def maintenance(state: H, now: Instant): H                                      = state
  }

  /**
   * A synchronous transaction-local view of immutable application state. Proof
   * consumption, session creation and audit/outbox changes compose through
   * modify. Throw to abort; returning an ordinary Left is a successful value.
   */
  class Transaction[H] private[auth] (initial: H, time: () => Instant) {
    private val thread = Thread.currentThread()
    private var active = true
    private var staged = initial
    private def check(): Unit =
      if (Thread.currentThread() != thread || !active)
        throw new OperationProtocolException(OperationError.ScopeClosed)
    final def hostState: H                 = { check(); staged }
    final def now: Instant                 = { check(); time() }
    final def modify(change: H => H): Unit = { check(); staged = change(staged) }
    private[auth] final def close(): Unit  = { check(); active = false }
  }
  final case class Resources(
    bindings: Int,
    views: Int,
    ownedViews: Int,
    ceremonies: Int,
    sessions: Int,
    deliveryMaterials: Int
  )
}

/**
 * A non-durable provider for one process. It stages immutable host H together
 * with browser records under one local transaction owner. Callbacks execute
 * once in Direct, must be short, and must not perform external side effects.
 * Password hashing and browser interaction belong outside the transaction.
 *
 * There is no persistence or clock recovery across restart: a fresh instance
 * has no browser records, rejects old cookies/capabilities, and requires login.
 * Expired browser history is reclaimed behind instance-lifetime issuance/fence
 * floors. Renewable owner leases and a finite browser-session lifetime bound
 * inactive retention; live authority is never evicted merely for admission.
 * Host state is application-owned immutable data; its size and durable proof
 * replay policy remain the host's responsibility. No account model or
 * password/factor policy is supplied here.
 */
final class InMemoryBrowserPersistence[F[_], H, P](
  initialHost: H,
  host: InMemoryBrowserPersistence.Host[H, P],
  clock: () => Instant,
  newId: () => UUID,
  limits: BrowserPersistenceLimits = BrowserPersistenceLimits(),
  val scope: BrowserProviderScope = BrowserProviderScope("spoonbill", "session")
)(using F: Effect[F])
    extends ReplacementBrowserPersistence[F, Direct, P]
    with FencedViewHost[F, P] {
  import InMemoryBrowserPersistence.*
  private val context = new InMemoryBrowserContext[F, H, P](initialHost, host, clock, limits, scope)
  import context.*
  import MemoryBrowserRecordMachine.{Key, ReplacementView, Replacement, Session, Delivery, Completion, View}
  private val replacements = new InMemoryReplacementOperations[F, H, P, LiveTransaction](context, initial => new LiveTransaction(initial))
  final class LiveTransaction private[InMemoryBrowserPersistence] (initial: H)
      extends InMemoryBrowserPersistence.Transaction[H](initial, () => context.now())
  type Tx = LiveTransaction
  val replacement: Option[BrowserReplacementCapability[F, P]] = Some(this)
  def capabilities: BrowserProviderCapabilities =
    BrowserProviderCapabilities(
      atomicHostPreparation = true,
      durable = false,
      ownership = BrowserOwnership.ExclusiveScope
    )
  /**
   * The atomic domain of an optional capability such as
   * InMemorySnapshotReferences: body runs under the monitor after this
   * provider authorized the view's current ownership and authority, so a
   * capability's records change in the same step as its ownership decisions.
   */
  private[spoonbill] def fenced[A](view: BrowserView[P])(body: Instant => A): F[Either[BrowserFailure, A]] = result {
    authorizeView(state, view)
    body(now())
  }

  /** Restricted bookkeeping under the monitor, without a view authority check. */
  private[spoonbill] def bookkeeping[A](body: Instant => A): F[Either[BrowserFailure, A]] = result(body(now()))

  private[spoonbill] def onViewsReclaimed(listener: (Set[Qsid], Instant) => Unit): Unit =
    context.onViewsReclaimed(listener)
  def accepts(receipt: CommittedAuthentication): Boolean = issuer.owns(receipt)

  override def inspectPrincipal(binding: BrowserBindingSecret, token: Option[BrowserSessionToken])(using
    Effect[F]
  ): F[Either[BrowserFailure, Option[P]]] = result {
    if (!BrowserSecrets.present(binding, token)) deny()
    if (token.isEmpty && !state.slots.contains(digest(binding))) None
    else identityFor(state, binding, token, pending = true).principal.map(_.value)
  }

  def capture(
    binding: BrowserBindingSecret,
    token: Option[BrowserSessionToken],
    activate: Boolean
  ): F[Either[BrowserFailure, BrowserIdentity[P]]] = result {
    // A missing (null) secret is a caller's error, refused before any change.
    if (!BrowserSecrets.present(binding, token)) deny()
    reap()
    val key    = digest(binding)
    var staged = MemoryBrowserRecordMachine.captureBinding(state, key, token.nonEmpty, limits, store.bindingGenerationFloor)
      .fold(deny, identity)
    if (activate) token.foreach { raw =>
      val session = staged.credentials.get(digest(raw)).flatMap(staged.sessions.get).getOrElse(deny())
      val slot    = staged.slots(key)
      if (session.binding != key) deny()
      principal(staged, session)
      if (session.activeGeneration.isEmpty) {
        val completion = staged.completions.getOrElse(session.completion, deny())
        if (slot.generation != session.generation || !now().isBefore(completion.expires)) deny()
        val activatedSlot = slot.replacement.map { id =>
          val reservation = staged.replacements(id).reservation.getOrElse(deny())
          if (
            reservation.successor.sessionId != session.id ||
            replacementRecovery(
              staged,
              reservation,
              digest(binding),
              Some(digest(raw))
            ) != BrowserReplacementAvailability.ActivationAvailable
          )
            deny()
          slotDecision(slot.activateReplacement(reservation, now()))
        }.getOrElse(slotDecision(slot.activate(session.id, session.generation)))
        val generation  = activatedSlot.generation
        val updatedHost = host.acknowledge(staged.host, completion.hostCompletionId, session.id, now())
        staged = staged.copy(
          host = updatedHost,
          slots = staged.slots.updated(key, activatedSlot),
          sessions = staged.sessions.updated(session.id, session.copy(activeGeneration = Some(generation))),
          completions =
            staged.completions.updated(session.completion, MemoryBrowserRecordMachine.acknowledge(completion)),
          // Replacement activation fences every old owner at the same atomic
          // generation boundary. Advance ownership so delayed releases
          // cannot release a subsequently claimed successor view.
          views =
            if (slot.replacement.isEmpty) staged.views
            else
              staged.views.map { case (id, view) =>
                id -> (if (view.binding == key) view.released else view)
              }
        )
      }
    }
    val captured = identityFor(staged, binding, token, pending = !activate)
    save(staged.copy(bindingActivity = staged.bindingActivity.updated(key, now())))
    captured
  }

  def claim(
    value: BrowserIdentity[P],
    qsid: Qsid,
    connectionId: ConnectionId,
    existingOnly: Boolean
  ): F[Either[BrowserFailure, BrowserView[P]]] = result {
    reap()
    val authorized = authorizeIdentity(state, value)
    val binding = digest(authorized.binding)
    val previous = MemoryBrowserRecordMachine.admitClaim(state, qsid, binding, connectionId, existingOnly, limits)
      .fold(deny, identity)
    val owner = ViewOwnerId.fromUuid(newId())
    val ownership = (previous match {
      case Some(current) => current.acquire(binding, current.epoch, owner)
      case None =>
        val floor = ViewOwnershipEpoch.fromLong(store.viewEpochFloor).toOption.get
        ViewOwnership.firstClaim(qsid.viewKey, binding, floor, owner)
    }).fold(error => deny(MemoryBrowserRecordMachine.failure(error)), identity)
    save(state.copy(views = state.views.updated(qsid, View(ownership, connectionId, now())),
      bindingActivity = state.bindingActivity.updated(binding, now())))
    issuer.view(authorized, qsid, connectionId, owner.toUuid, ownership.epoch.toLong)
  }
  def authorize(view: BrowserView[P]): F[Either[BrowserFailure, BrowserIdentity[P]]] = result {
    authorizeView(state, view)
  }
  def release(view: BrowserView[P]): F[Unit] = F.delay {
    monitor.synchronized {
      if (inTransaction.get()) throw new OperationProtocolException(OperationError.TransactionRequired)
      if (issuer.owns(view)) state.views.get(view.qsid).foreach { row =>
        row.ownership.release(view.fence).foreach { released =>
          save(state.copy(views = state.views.updated(view.qsid, row.copy(ownership = released, touchedAt = now()))))
        }
      }
    }
  }
  def begin(view: BrowserView[P], purpose: String): F[Either[BrowserFailure, BrowserCeremony]] = result {
    reap()
    val authorized = authorizeView(state, view)
    if (purpose.isEmpty || purpose.length > 96) deny()
    val binding = digest(authorized.binding)
    if (
      state.ceremonies.size >= limits.retainedCeremonies ||
      state.ceremonies.valuesIterator.count(_.bindingKey == binding) >= limits.ceremoniesPerBinding
    )
      deny(BrowserFailure.Capacity)
    val id         = CeremonyId(nextIdentifier())
    val completion = nextIdentifier()
    if (state.ceremonies.contains(id) || state.ceremonies.valuesIterator.exists(_.completionId == completion)) deny()
    val record = BrowserCeremonyRecord.begin(
      id,
      completion,
      binding,
      authorized.generation,
      purpose,
      now().plusSeconds(limits.ceremonySeconds)
    )
    save(state.copy(ceremonies = state.ceremonies.updated(id, record)))
    issuer.ceremony(view, id, purpose, record.expiresAt, None)
  }
  def bindChallenge(value: BrowserCeremony, challenge: BrowserChallenge): F[Either[BrowserFailure, BrowserCeremony]] =
    result {
      val bound = decision(ceremony(state, value).bind(challenge))
      save(state.copy(ceremonies = state.ceremonies.updated(value.id, bound)))
      issuer.ceremony(ceremonyView(value), value.id, value.purpose, value.expiresAt, Some(challenge))
    }
  def resume(view: BrowserView[P], id: CeremonyId, purpose: String): F[Either[BrowserFailure, BrowserCeremony]] =
    result {
      val authorized = authorizeView(state, view)
      val record     = state.ceremonies.getOrElse(id, deny(BrowserFailure.Missing))
      if (state.replacements.contains(id)) deny()
      decision(record.validate(digest(authorized.binding), authorized.generation, purpose, now()))
      if (record.phase != BrowserCeremonyPhase.Begun && record.phase != BrowserCeremonyPhase.Challenged)
        deny(BrowserFailure.Used)
      issuer.ceremony(view, id, purpose, record.expiresAt, record.challenge)
    }
  def prepare(
    value: BrowserCeremony
  )(prepareHost: Tx => HostSessionPrepared): F[Either[TransactionFailure, CommittedAuthentication]] = F.delay(
    owned[Either[TransactionFailure, CommittedAuthentication]](error => Left(refusedTransaction(error))) {
      monitor.synchronized {
        try {
          entry()
          if (!issuer.admit(value)) deny(BrowserFailure.Used)
          val admitted = decision(ceremony(state, value).admit)
          // Admission survives failure of the later atomic mutation. A new alias
          // cannot replay this attempt; reconciliation may only fence it negative.
          save(state.copy(ceremonies = state.ceremonies.updated(value.id, admitted)))
          val tx = new LiveTransaction(state.host)
          inTransaction.set(true)
          try {
            val prepared = prepareHost(tx)
            ceremony(state, value)
            if (prepared.expiresAt.isAfter(now().plusSeconds(limits.retention.maxSessionSeconds))) deny(BrowserFailure.Expired)
            val suppliedCredential = digest(prepared.credential)
            if (state.sessions.valuesIterator.exists(_.credential == suppliedCredential)) deny()
            val browserCredential = BrowserIssuance.credential(issuanceKey, prepared.credential, scope, admitted.bindingKey, admitted.completionId)
            val credential = digest(browserCredential)
            requireNewSession(prepared.sessionId, credential, admitted.completionId)
            if (state.completions.valuesIterator.count(_.hasMaterial) >= limits.deliveryMaterials)
              deny(BrowserFailure.Capacity)
            val deadline = now().plusSeconds(limits.deliverySeconds)
            val expires  = if (deadline.isBefore(admitted.expiresAt)) deadline else admitted.expiresAt
            val session = Session(
              prepared.sessionId,
              admitted.bindingKey,
              credential,
              admitted.generation,
              prepared.expiresAt,
              admitted.completionId
            )
            val staged = state.copy(host = tx.hostState)
            // Ordinary preparation must not acquire replacement authority by
            // revoking the authenticated predecessor in its host callback.
            authorizeView(staged, ceremonyView(value))
            val resolved = principal(staged, session)
            if (prepared.expiresAt.isAfter(resolved.expiresAt)) deny(BrowserFailure.Expired)
            admitted.challenge.foreach { expected =>
              if (resolved.subject != expected.subject || resolved.policyVersion != expected.policyVersion) deny()
            }
            val committed = decision(admitted.committed)
            // Host hooks may have observed a later instant; recheck the original
            // ceremony before publishing all participant state at once.
            ceremony(state, value)
            save(
              staged.copy(
                sessions = staged.sessions.updated(session.id, session),
                credentials = staged.credentials.updated(credential, session.id),
                completions = staged.completions.updated(
                  admitted.completionId,
                  Completion(
                    session.id,
                    prepared.completionId,
                    if (prepared.expiresAt.isBefore(expires)) prepared.expiresAt else expires,
                    Delivery.Available(browserCredential)
                  )
                ),
                ceremonies = staged.ceremonies.updated(value.id, committed)
              )
            )
            Right(issuer.committed(admitted.completionId))
          } finally { tx.close(); inTransaction.set(false) }
        } catch { case NonFatal(error) => Left(transactionFailure(error)) }
      }
    }
  )

  def beginReplacement(view: BrowserView[P], purpose: String): F[Either[BrowserFailure, BrowserReplacementCeremony]] =
    replacements.beginReplacement(view, purpose)
  def bindReplacementChallenge(value: BrowserReplacementCeremony, challenge: BrowserChallenge): F[Either[BrowserFailure, BrowserReplacementCeremony]] =
    replacements.bindReplacementChallenge(value, challenge)
  def resumeReplacement(view: BrowserView[P], id: CeremonyId, purpose: String): F[Either[BrowserFailure, BrowserReplacementCeremony]] =
    replacements.resumeReplacement(view, id, purpose)
  def prepareReplacement(value: BrowserReplacementCeremony, invocation: BrowserReplacementInvocation)(
    prepareHost: Tx => HostSessionPrepared
  ): F[Either[TransactionFailure, CommittedReplacement]] = replacements.prepareReplacement(value, invocation)(prepareHost)
  def admitReplacementCompletion(handoff: CommittedReplacement, invocation: BrowserReplacementInvocation): F[Either[BrowserFailure, BrowserReplacementControl]] =
    replacements.admitReplacementCompletion(handoff, invocation)
  def recoverReplacement(request: BrowserReplacementRequest): F[Either[BrowserFailure, BrowserReplacementRecovery]] =
    replacements.recoverReplacement(request)
  def replacementPending(request: BrowserReplacementRequest): F[Either[BrowserFailure, Boolean]] =
    replacements.replacementPending(request)
  def deliverReplacement(request: BrowserReplacementRequest, delivery: BrowserReplacementDelivery): F[Either[BrowserFailure, BrowserSessionToken]] =
    replacements.deliverReplacement(request, delivery)
  def withSuccessorCompletion[A](view: BrowserView[P])(body: (Tx, VerifiedSuccessorCompletion) => A): F[Either[TransactionFailure, A]] =
    replacements.withSuccessorCompletion(view)(body)

  /**
   * Authorize a domain mutation and publish its immutable host state in one
   * atomic operation. This does not grant one-use proof authority: applications
   * must consume their operation evidence inside this same callback.
   */
  def transact[A](view: BrowserView[P])(body: Tx => A): F[Either[TransactionFailure, A]] =
    F.delay(owned[Either[TransactionFailure, A]](error => Left(refusedTransaction(error))) {
      monitor.synchronized {
        try {
          entry()
          authorizeView(state, view)
          val tx = new LiveTransaction(state.host)
          inTransaction.set(true)
          try {
            val value = body(tx)
            authorizeView(state, view)
            save(state.copy(host = tx.hostState))
            Right(value)
          } finally { tx.close(); inTransaction.set(false) }
        } catch { case NonFatal(error) => Left(transactionFailure(error)) }
      }
    })
  def recover(view: BrowserView[P], id: CeremonyId): F[Either[BrowserFailure, BrowserRecovery]] = result {
    val authorized = authorizeView(state, view)
    if (state.replacements.contains(id)) deny()
    val record = state.ceremonies.getOrElse(id, deny(BrowserFailure.Missing))
    decision(record.validate(digest(authorized.binding), authorized.generation, record.purpose, now()))
    if (record.phase == BrowserCeremonyPhase.Committed) {
      val completion = state.completions.getOrElse(record.completionId, deny())
      MemoryBrowserRecordMachine.recoverCompletion(completion, limits.maxDeliveries, now()).fold(deny, identity)
      principal(state, state.sessions(completion.sessionId))
      BrowserRecovery.Committed(issuer.committed(record.completionId))
    } else {
      save(state.copy(ceremonies = state.ceremonies.updated(id, record.reconciled)))
      BrowserRecovery.NotCommitted
    }
  }
  def pending(view: BrowserView[P]): F[Either[BrowserFailure, Option[BrowserContinuation]]] = result {
    val authorized = authorizeView(state, view)
    val binding    = digest(authorized.binding)
    val time       = now()
    val matching = state.ceremonies.valuesIterator.filter { record =>
      !state.replacements.contains(
        record.id
      ) && record.bindingKey == binding && record.generation == authorized.generation && time.isBefore(
        record.expiresAt
      ) &&
      (record.phase == BrowserCeremonyPhase.Challenged || record.phase == BrowserCeremonyPhase.Admitted ||
        (record.phase == BrowserCeremonyPhase.Committed && state.completions.get(record.completionId).exists {
          completion =>
            val session = state.sessions(completion.sessionId)
            MemoryBrowserRecordMachine.remainingDeliveries(completion, limits.maxDeliveries) > 0 &&
            time.isBefore(completion.expires) && time.isBefore(session.expires) &&
            host.resolve(state.host, session.id, time).exists(p => time.isBefore(p.expiresAt))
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
          if (record.phase == BrowserCeremonyPhase.Committed) state.completions(record.completionId).expires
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
  def deliver(completionId: UUID, binding: BrowserBindingSecret): F[Option[BrowserSessionToken]] = F.map(result {
    if (!BrowserSecrets.present(binding, None)) deny()
    val completion = state.completions.getOrElse(completionId, deny(BrowserFailure.Missing))
    val session    = state.sessions(completion.sessionId)
    val slot       = state.slots.getOrElse(session.binding, deny())
    if (slot.replacement.exists(id => state.ceremonies(id).completionId != completionId)) deny()
    state.replacements.valuesIterator
      .find(_.reservation.exists(_.attempt.ceremony.completionId == completionId))
      .foreach { row =>
        if (
          replacementRecovery(
            state,
            row.reservation.get,
            digest(binding),
            None
          ) != BrowserReplacementAvailability.DeliveryAvailable
        ) deny()
      }
    if (
      session.binding != digest(binding) || session.activeGeneration.nonEmpty ||
      slot.generation != session.generation || !now().isBefore(completion.expires)
    ) deny()
    principal(state, session)
    val (updated, material) =
      MemoryBrowserRecordMachine.deliver(completion, limits.maxDeliveries).fold(deny, identity)
    save(state.copy(completions = state.completions.updated(completionId, updated)))
    material
  })(_.toOption)
  def logout(
    binding: BrowserBindingSecret,
    token: Option[BrowserSessionToken]
  ): F[Either[BrowserFailure, Unit]] = result {
    if (!BrowserSecrets.present(binding, token)) deny()
    val key = digest(binding)
    // A fresh non-durable instance has no old authority to revoke. A confirmed
    // absence is a successful no-op, allowing transport to clear a stale cookie.
    // Never allocate a slot or reset retained generation/replay history here.
    MemoryBrowserRecordMachine.logout(state, key).fold(deny, _.foreach(save))
  }
  def maintenance(): F[Unit] = F.delay {
    monitor.synchronized {
      if (inTransaction.get()) throw new OperationProtocolException(OperationError.TransactionRequired)
      if (!issuer.isClosed) {
        reap()
        val time = now()
        save(
          state.copy(
            host = host.maintenance(state.host, time),
            completions = MemoryBrowserRecordMachine.expireMaterial(state.completions, time)
          )
        )
      }
    }
  }
  def inspectHost: F[Either[BrowserFailure, H]] = result(state.host)
  override def capacity(using Effect[F]): F[Either[BrowserFailure, Option[BrowserPersistenceUsage]]] =
    F.map(usage())(_.map(Some(_)))

  /**
   * Aggregate observation under the same owner as admission; never grants
   * authority.
   */
  def usage(): F[Either[BrowserFailure, BrowserPersistenceUsage]] = result {
    val active = state.views.valuesIterator.filter(_.owner.nonEmpty).toVector
    BrowserPersistenceUsage(
      state.slots.size.toLong,
      state.views.size.toLong,
      active.size.toLong,
      state.ceremonies.size.toLong,
      state.completions.valuesIterator.count(_.hasMaterial).toLong,
      active.groupMapReduce(_.binding)(_ => 1L)(_ + _).valuesIterator.maxOption.getOrElse(0L),
      state.ceremonies.valuesIterator.toVector
        .groupMapReduce(_.bindingKey)(_ => 1L)(_ + _)
        .valuesIterator
        .maxOption
        .getOrElse(0L),
      limits,
      state.slots.valuesIterator.count(_.current.isEmpty).toLong
    )
  }
  def resources: F[Resources] = F.delay {
    monitor.synchronized {
      store.records.fold(Resources(0, 0, 0, 0, 0, 0)) { s =>
        Resources(
          s.slots.size,
          s.views.size,
          s.views.valuesIterator.count(_.owner.nonEmpty),
          s.ceremonies.size,
          s.sessions.size,
          s.completions.valuesIterator.count(_.hasMaterial)
        )
      }
    }
  }
  def close(): F[Unit] = F.delay {
    if (inTransaction.get()) throw new OperationProtocolException(OperationError.TransactionRequired)
    admission.synchronized {
      operationGate = DrainGateMachine.close(operationGate)
      while (!DrainGateMachine.drained(operationGate)) admission.wait()
    }
    monitor.synchronized {
      issuer.close()
      java.util.Arrays.fill(issuanceKey, 0.toByte)
      store = MemoryBrowserStoreMachine.close(store)
    }
  }
}
