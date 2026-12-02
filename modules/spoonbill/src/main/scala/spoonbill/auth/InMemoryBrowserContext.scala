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

/** One instance owns all mutable memory-provider state, monitors and authority checkpoints.
  * Operations share this context; extracting it adds no clock observations or transaction boundaries.
  */
private[auth] final class InMemoryBrowserContext[F[_], H, P](
  initialHost: H,
  val host: InMemoryBrowserPersistence.Host[H, P],
  clock: () => Instant,
  val limits: BrowserPersistenceLimits,
  val scope: BrowserProviderScope
)(using F: Effect[F]) {
  import MemoryBrowserRecordMachine.{Key, ReplacementView, Replacement, Session, Delivery, Completion, View}
  type State = MemoryBrowserRecordMachine.Records[H, BrowserSessionToken]
  // Retained attempts contain ownership metadata, never a BrowserView whose
  // identity would keep the revoked predecessor's raw transport cookie alive.
  def replacementView(view: BrowserView[P]): ReplacementView =
    ReplacementView(view.qsid, view.fence, view.connectionId)
  final class Refused(val failure: BrowserFailure)
      extends RuntimeException("Browser operation refused") with NoStackTrace
  val monitor           = new Object
  val admission         = new Object
  var operationGate = DrainGateMachine.initial
  val operationBudget = Some(limits.pendingJobs)
  val issuer            = new BrowserCapabilityScope[P]
  val issuancePrefix = BrowserIssuance.newPrefix()
  val issuanceKey = BrowserIssuance.newKey()
  val inTransaction = new ThreadLocal[Boolean] {
    override def initialValue(): Boolean = false
  }
  var store = MemoryBrowserStoreMachine.initial(MemoryBrowserRecordMachine.Records[H, BrowserSessionToken](initialHost))
  // Capabilities that publish under this provider's fences learn of reclaimed
  // views inside the sweep that removes them, under the same monitor.
  var reclaimListeners = List.empty[(Set[Qsid], Instant) => Unit]
  def state: State                                                 = store.records.getOrElse(deny(BrowserFailure.Closed))
  def save(value: State): Unit                                     = store = MemoryBrowserStoreMachine.publish(store, value)
  def deny(error: BrowserFailure = BrowserFailure.Denied): Nothing = throw new Refused(error)
  def now(): Instant = {
    val time = clock()
    store = MemoryBrowserStoreMachine.observe(store, time)
    store.observed
  }
  def digest(value: BrowserBindingSecret): Key = value.digest
  def digest(value: BrowserSessionToken): Key  = value.digest
  def nextIdentifier(): UUID = {
    store = MemoryBrowserStoreMachine.issue(store, BrowserIssuance.MaxSequence).getOrElse(deny(BrowserFailure.Capacity))
    BrowserIssuance.identifier(issuancePrefix, store.issuanceSequence)
  }

  def elapsed(since: Instant, seconds: Long, time: Instant): Boolean =
    !time.isBefore(since.plusSeconds(seconds))

  /** Called only while owning monitor, excluding all host transactions. */
  def reap(): Unit = {
    val time = now()
    val before = state
    val reclaimed = MemoryBrowserRecordMachine.reap(before, time, limits, store.bindingGenerationFloor, store.viewEpochFloor)
      .fold(deny, identity)
    store = MemoryBrowserStoreMachine.reclaim(store, reclaimed.bindingFloor, reclaimed.viewFloor)
    save(reclaimed.records)
    if (reclaimed.removedViews.nonEmpty) reclaimListeners.foreach(_(reclaimed.removedViews, time))
  }

  def entry(): Unit = {
    if (inTransaction.get()) throw new OperationProtocolException(OperationError.TransactionRequired)
    if (issuer.isClosed) deny(BrowserFailure.Closed)
  }
  def owned[A](refuse: BrowserFailure => A)(body: => A): A = {
    if (inTransaction.get()) throw new OperationProtocolException(OperationError.TransactionRequired)
    val admitted = admission.synchronized {
      DrainGateMachine.admission(operationGate, operationBudget) match {
        case DrainGateMachine.Admission.Closed => Left(BrowserFailure.Closed)
        case DrainGateMachine.Admission.AtCapacity => Left(BrowserFailure.Capacity)
        case DrainGateMachine.Admission.Accepted =>
          operationGate = DrainGateMachine.entered(operationGate)
          Right(())
      }
    }
    admitted.fold(
      refuse,
      _ =>
        try body
        finally {
          admission.synchronized {
            operationGate = DrainGateMachine.finished(operationGate)
            if (DrainGateMachine.count(operationGate) == 0) admission.notifyAll()
          }
        }
    )
  }
  def result[A](body: => A): F[Either[BrowserFailure, A]] =
    F.delay(owned[Either[BrowserFailure, A]](error => Left(error)) {
      monitor.synchronized {
        try { entry(); Right(body) }
        catch {
          case error: Refused                    => Left(error.failure)
          case error: OperationProtocolException => throw error
          case NonFatal(_)                       => Left(BrowserFailure.StorageFailure)
        }
      }
    })
  def decision[A](value: Either[BrowserCeremonyError, A]): A = value.fold(
    {
      case BrowserCeremonyError.Denied  => deny()
      case BrowserCeremonyError.Expired => deny(BrowserFailure.Expired)
      case BrowserCeremonyError.Used    => deny(BrowserFailure.Used)
    },
    identity
  )
  def slotDecision[A](value: Either[BrowserSlotError, A]): A =
    value.fold(error => deny(MemoryBrowserRecordMachine.failure(error)), identity)
  def principal(s: State, session: Session): HostPrincipal[P] = {
    val found = host.resolve(s.host, session.id, now()).getOrElse(deny())
    val time  = now()
    if (!time.isBefore(session.expires) || !time.isBefore(found.expiresAt)) deny(BrowserFailure.Expired)
    found
  }
  def identityFor(
    s: State,
    binding: BrowserBindingSecret,
    token: Option[BrowserSessionToken],
    pending: Boolean = false
  ): BrowserIdentity[P] = {
    val key  = digest(binding)
    val slot = s.slots.getOrElse(key, deny(BrowserFailure.Missing))
    token match {
      case None =>
        if (slot.current.nonEmpty || slot.replacement.nonEmpty) deny()
        issuer.identity(binding, None, slot.generation, None)
      case Some(raw) =>
        val session = s.credentials.get(digest(raw)).flatMap(s.sessions.get).getOrElse(deny())
        if (session.binding != key) deny()
        val current = principal(s, session)
        if (slot.current.contains(session.id) && session.activeGeneration.contains(slot.generation))
          issuer.identity(binding, token, slot.generation, Some(current), Some(session.id))
        else if (
          pending && slot.replacement.isEmpty && session.activeGeneration.isEmpty && session.generation == slot.generation &&
          s.completions.get(session.completion).exists(MemoryBrowserRecordMachine.pendingActivation(_, now()))
        )
          issuer.identity(binding, token, slot.generation, None)
        else deny()
    }
  }
  def authorizeIdentity(s: State, value: BrowserIdentity[P]): BrowserIdentity[P] = {
    if (!issuer.owns(value)) deny()
    val fresh = identityFor(s, value.binding, value.token)
    if (!fresh.sameAuthority(value)) deny()
    fresh
  }
  def structuralView(s: State, view: BrowserView[P]): Unit = {
    if (!issuer.owns(view)) deny()
    val found = s.views.getOrElse(view.qsid, deny(BrowserFailure.Missing))
    if (
      found.ownership.validate(view.fence).isLeft ||
      found.connectionId != view.connectionId || found.binding != digest(view.identity.binding) ||
      elapsed(found.touchedAt, limits.retention.idleViewSeconds, now())
    ) deny()
    val slot = s.slots.getOrElse(found.binding, deny())
    if (!slot.holds(view.identity.generation, view.identity.sessionId)) deny()
  }
  def authorizeView(s: State, view: BrowserView[P]): BrowserIdentity[P] = {
    structuralView(s, view)
    if (s.slots(digest(view.identity.binding)).replacement.nonEmpty) deny()
    val authorized = authorizeIdentity(s, view.identity)
    structuralView(s, view)
    if (s eq state) {
      val time = now()
      save(state.copy(
        views = state.views.updated(view.qsid, state.views(view.qsid).copy(touchedAt = time)),
        bindingActivity = state.bindingActivity.updated(digest(authorized.binding), time)
      ))
    }
    authorized
  }
  def structuralReplacementView(s: State, replacement: Replacement): Unit = {
    val expected  = replacement.view
    val authority = replacement.predecessor.authority
    val found     = s.views.getOrElse(expected.qsid, deny(BrowserFailure.Missing))
    if (
      found.ownership.validate(expected.fence).isLeft ||
      found.connectionId != expected.connectionId || found.binding != authority.bindingKey ||
      elapsed(found.touchedAt, limits.retention.idleViewSeconds, now())
    ) deny()
    val slot = s.slots.getOrElse(found.binding, deny())
    if (!slot.holds(authority.generation, authority.sessionId)) deny()
  }
  def ceremonyView(value: BrowserCeremony): BrowserView[P] = {
    if (!issuer.owns(value)) deny()
    value.view.asInstanceOf[BrowserView[P]]
  }
  def ceremony(s: State, value: BrowserCeremony): BrowserCeremonyRecord = {
    if (s.replacements.contains(value.id)) deny()
    val view       = ceremonyView(value)
    val authorized = authorizeView(s, view)
    val record     = s.ceremonies.getOrElse(value.id, deny(BrowserFailure.Missing))
    decision(record.validate(digest(authorized.binding), authorized.generation, value.purpose, now()))
    if (record.expiresAt != value.expiresAt || record.challenge != value.challenge) deny()
    record
  }
  /** Register a listener run inside the sweep that removes views, under the monitor. */
  def onViewsReclaimed(listener: (Set[Qsid], Instant) => Unit): Unit =
    monitor.synchronized(reclaimListeners ::= listener)
  def requireNewSession(sessionId: UUID, credential: Key, completionId: UUID): Unit =
    if (state.sessions.contains(sessionId) || state.sessions.valuesIterator.exists(_.credential == credential) ||
        state.completions.contains(completionId))
      throw new OperationProtocolException(OperationError.CapacityOrConflict)

  def refusedTransaction(failure: BrowserFailure): TransactionFailure = failure match {
    case BrowserFailure.Denied            => TransactionFailure.Rejected(OperationError.HostDenied)
    case BrowserFailure.Missing           => TransactionFailure.Rejected(OperationError.NotPrepared)
    case BrowserFailure.Expired           => TransactionFailure.Rejected(OperationError.Expired)
    case BrowserFailure.Used              => TransactionFailure.Rejected(OperationError.PermitUsed)
    case BrowserFailure.Capacity          => TransactionFailure.Rejected(OperationError.CapacityExceeded)
    case BrowserFailure.Closed            => TransactionFailure.Rejected(OperationError.ScopeClosed)
    case BrowserFailure.StorageFailure    => TransactionFailure.StorageFailure
    case BrowserFailure.Settlement(value) => value
  }
  def transactionFailure(error: Throwable): TransactionFailure = error match {
    case protocol: OperationProtocolException => TransactionFailure.Rejected(protocol.error)
    case refusal: Refused                     => refusedTransaction(refusal.failure)
    case _                                    => TransactionFailure.RolledBack
  }
  def replacementRecovery(
    s: State,
    reservation: BrowserReplacementReservation,
    binding: Key,
    credential: Option[Key]
  ): BrowserReplacementAvailability = {
    val slot       = s.slots.getOrElse(binding, deny())
    val completion = s.completions.get(reservation.attempt.ceremony.completionId)
    val observed   = now()
    val successor = s.sessions.get(reservation.successor.sessionId).filter { session =>
      session.binding == binding && session.credential == reservation.successor.credentialHash &&
      s.credentials.get(session.credential).contains(session.id) && observed.isBefore(session.expires) &&
      (if (session.activeGeneration.nonEmpty)
         slot.current.contains(session.id) && session.activeGeneration.contains(slot.generation)
       else session.generation == slot.generation && slot.replacement.contains(reservation.attempt.ceremony.id))
    }.flatMap(session => host.resolve(s.host, session.id, observed)).filter(p => observed.isBefore(p.expiresAt))
    decision(
      reservation.recover(
        scope,
        binding,
        slot.generation,
        slot.current,
        slot.replacement,
        successor.map(_.stamp),
        credential,
        completion.exists(_.hasMaterial),
        completion.map(MemoryBrowserRecordMachine.remainingDeliveries(_, limits.maxDeliveries)).getOrElse(0),
        now()
      )
    )
  }

}
