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

/** Replacement mutations share the provider context and its existing transaction constructor. */
private[auth] final class InMemoryReplacementOperations[F[_], H, P, Tx <: InMemoryBrowserPersistence.Transaction[H]](
  context: InMemoryBrowserContext[F, H, P],
  newTransaction: H => Tx
)(using F: Effect[F]) {
  import context.*
  import MemoryBrowserRecordMachine.{Key, ReplacementView, Replacement, Session, Delivery, Completion, View}
  private def replacementCeremony(s: State, value: BrowserReplacementCeremony): (Replacement, BrowserCeremonyRecord) = {
    if (!issuer.owns(value)) deny()
    val row        = s.replacements.getOrElse(value.id, deny())
    val view       = value.view.asInstanceOf[BrowserView[P]]
    val authorized = authorizeView(s, view)
    val record     = s.ceremonies.getOrElse(value.id, deny())
    decision(record.validate(digest(authorized.binding), authorized.generation, value.purpose, now()))
    if (
      view.fence != row.view.fence || view.connectionId != row.view.connectionId ||
      authorized.authorityStamp != row.predecessor.authority ||
      record.expiresAt != value.expiresAt || record.challenge != value.challenge
    ) deny()
    (row, record)
  }

  def beginReplacement(view: BrowserView[P], purpose: String): F[Either[BrowserFailure, BrowserReplacementCeremony]] =
    result {
      reap()
      val authorized = authorizeView(state, view)
      if (authorized.host.isEmpty || authorized.sessionId.isEmpty || purpose.isEmpty || purpose.length > 96) deny()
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
      val predecessor = BrowserReplacementPredecessor(
        scope,
        authorized.authorityStamp,
        digest(authorized.token.getOrElse(deny())),
        view.fence
      )
      save(
        state.copy(
          ceremonies = state.ceremonies.updated(id, record),
          replacements = state.replacements.updated(id, Replacement(predecessor, replacementView(view)))
        )
      )
      issuer.replacementCeremony(view, id, purpose, record.expiresAt, None)
    }

  def bindReplacementChallenge(
    value: BrowserReplacementCeremony,
    challenge: BrowserChallenge
  ): F[Either[BrowserFailure, BrowserReplacementCeremony]] = result {
    val (row, record) = replacementCeremony(state, value)
    val original      = row.predecessor.authority.host.getOrElse(deny())
    if (challenge.subject != original.subject || challenge.policyVersion != original.policyVersion) deny()
    val bound = decision(record.bind(challenge))
    save(state.copy(ceremonies = state.ceremonies.updated(value.id, bound)))
    issuer.replacementCeremony(
      value.view.asInstanceOf[BrowserView[P]],
      value.id,
      value.purpose,
      value.expiresAt,
      Some(challenge)
    )
  }

  def resumeReplacement(
    view: BrowserView[P],
    id: CeremonyId,
    purpose: String
  ): F[Either[BrowserFailure, BrowserReplacementCeremony]] = result {
    val authorized = authorizeView(state, view)
    val row        = state.replacements.getOrElse(id, deny())
    val record     = state.ceremonies(id)
    decision(record.validate(digest(authorized.binding), authorized.generation, purpose, now()))
    if (
      authorized.authorityStamp != row.predecessor.authority || view.qsid != row.view.qsid ||
      (record.phase != BrowserCeremonyPhase.Begun && record.phase != BrowserCeremonyPhase.Challenged)
    ) deny()
    // Explicit ownership resume replaces only the current physical owner. The
    // original predecessor (including its captured fence), proof metadata and
    // deadline remain immutable; the resumed view is independently authorized.
    val resumed = row.copy(view = replacementView(view))
    save(state.copy(replacements = state.replacements.updated(id, resumed)))
    issuer.replacementCeremony(view, id, purpose, record.expiresAt, record.challenge)
  }

  def prepareReplacement(value: BrowserReplacementCeremony, invocation: BrowserReplacementInvocation)(
    prepareHost: Tx => HostSessionPrepared
  ): F[Either[TransactionFailure, CommittedReplacement]] = F.delay(
    owned[Either[TransactionFailure, CommittedReplacement]](error => Left(refusedTransaction(error))) {
      monitor.synchronized {
        try {
          entry()
          if (!issuer.admitReplacement(value, invocation)) deny(BrowserFailure.Used)
          val (row, original) = replacementCeremony(state, value)
          val admitted        = decision(original.admit)
          save(state.copy(ceremonies = state.ceremonies.updated(value.id, admitted)))
          if (
            admitted.generation == Long.MaxValue ||
            state.completions.valuesIterator.count(_.hasMaterial) >= limits.deliveryMaterials
          )
            deny(BrowserFailure.Capacity)
          val tx = newTransaction(state.host)
          inTransaction.set(true)
          try {
            val prepared   = prepareHost(tx)
            if (prepared.expiresAt.isAfter(now().plusSeconds(limits.retention.maxSessionSeconds))) deny(BrowserFailure.Expired)
            val suppliedCredential = digest(prepared.credential)
            if (state.sessions.valuesIterator.exists(_.credential == suppliedCredential)) deny()
            val browserCredential = BrowserIssuance.credential(issuanceKey, prepared.credential, scope, admitted.bindingKey, admitted.completionId)
            val credential = digest(browserCredential)
            requireNewSession(prepared.sessionId, credential, admitted.completionId)
            val staged = state.copy(host = tx.hostState)
            val session = Session(
              prepared.sessionId,
              admitted.bindingKey,
              credential,
              admitted.generation,
              prepared.expiresAt,
              admitted.completionId,
              replacement = Some(value.id)
            )
            val successor = principal(staged, session)
            val deadline  = List(now().plusSeconds(limits.deliverySeconds), admitted.expiresAt, prepared.expiresAt).min
            val reservation = decision(
              BrowserReplacementAttempt(admitted, row.predecessor).prepare(
                BrowserReplacementSuccessor(session.id, credential, successor.stamp, prepared.expiresAt),
                host
                  .resolve(staged.host, row.predecessor.authority.sessionId.get, now())
                  .exists(p => now().isBefore(p.expiresAt)),
                deadline,
                now()
              )
            )
            structuralReplacementView(staged, row)
            val slot = staged.slots(admitted.bindingKey)
            if (slot.replacement.nonEmpty || !now().isBefore(deadline)) deny()
            save(
              staged.copy(
                slots = staged.slots.updated(admitted.bindingKey, slotDecision(slot.reserve(reservation))),
                sessions = staged.sessions.updated(session.id, session),
                credentials = (staged.credentials - row.predecessor.credentialHash).updated(credential, session.id),
                completions = staged.completions.updated(
                  admitted.completionId,
                  Completion(session.id, prepared.completionId, deadline, Delivery.Available(browserCredential))
                ),
                ceremonies = staged.ceremonies.updated(value.id, reservation.attempt.ceremony),
                replacements = staged.replacements.updated(value.id, row.copy(reservation = Some(reservation)))
              )
            )
            Right(issuer.committedReplacement(value, invocation, admitted.completionId))
          } finally { tx.close(); inTransaction.set(false) }
        } catch { case NonFatal(error) => Left(transactionFailure(error)) }
      }
    }
  )

  def admitReplacementCompletion(
    handoff: CommittedReplacement,
    invocation: BrowserReplacementInvocation
  ): F[Either[BrowserFailure, BrowserReplacementControl]] = result {
    if (!issuer.owns(handoff) || !issuer.owns(invocation)) deny()
    val row         = state.replacements.getOrElse(handoff.ceremonyId, deny())
    val reservation = row.reservation.getOrElse(deny())
    structuralReplacementView(state, row)
    if (
      row.view.fence != handoff.fence || row.view.connectionId != handoff.connectionId ||
      row.predecessor.authority != handoff.authority || reservation.attempt.ceremony.completionId != handoff.completionId ||
      replacementRecovery(
        state,
        reservation,
        row.predecessor.authority.bindingKey,
        None
      ) != BrowserReplacementAvailability.DeliveryAvailable
    ) deny()
    issuer.replacementControl(handoff, invocation).getOrElse(deny())
  }

  private def requestReplacement(request: BrowserReplacementRequest): Option[(Replacement, BrowserCeremonyRecord)] = {
    val key    = digest(request.binding)
    val slot   = state.slots.get(key)
    // A pending successor takes precedence over the retained linkage that
    // activated its predecessor during an earlier replacement.
    val selected = request.ceremonyId.orElse(slot.flatMap(_.replacement)) match {
      case Some(id) => state.replacements.get(id).map(id -> _)
      case None =>
        for {
          currentSlot <- slot
          current <- currentSlot.current
          hash <- request.token.map(digest)
          session <- state.sessions.get(current)
          if session.binding == key && session.credential == hash &&
            state.credentials.get(hash).contains(current) && session.activeGeneration.contains(currentSlot.generation)
          id <- session.replacement
          row <- state.replacements.get(id)
          if row.predecessor.authority.bindingKey == key && row.reservation.exists { reservation =>
            currentSlot.generation > 0 && row.predecessor.authority.generation == currentSlot.generation - 1L &&
            reservation.successor.credentialHash == hash && reservation.successor.sessionId == current
          }
        } yield id -> row
    }
    selected.flatMap { case (id, row) =>
      if (
        row.predecessor.authority.bindingKey != key || request.token.exists { t =>
          val hash = digest(t)
          hash != row.predecessor.credentialHash && !row.reservation.exists(_.successor.credentialHash == hash)
        }
      ) deny()
      state.ceremonies.get(id).map(row -> _)
    }
  }

  private def replacementRecoveryIn(
    request: BrowserReplacementRequest,
    reconcile: Boolean
  ): Option[(BrowserReplacementRecovery, Boolean)] =
    requestReplacement(request).map { case (row, record) =>
      row.reservation match {
        case Some(reservation) =>
          val available = replacementRecovery(state, reservation, digest(request.binding), request.token.map(digest))
          BrowserReplacementRecovery.fromAvailability(
            available,
            issuer.replacementDelivery(request, record.completionId)
          )
        case None =>
          val captured = row.predecessor.authority
          val slot     = state.slots.getOrElse(captured.bindingKey, deny())
          if (!slot.holds(captured.generation, captured.sessionId)) deny()
          if (reconcile) save(state.copy(ceremonies = state.ceremonies.updated(record.id, record.reconciled)))
          (BrowserReplacementRecovery.NotCommitted, false)
      }
    }

  def recoverReplacement(request: BrowserReplacementRequest): F[Either[BrowserFailure, BrowserReplacementRecovery]] =
    result(replacementRecoveryIn(request, reconcile = true).map(_._1).getOrElse(deny(BrowserFailure.Missing)))

  def replacementPending(request: BrowserReplacementRequest): F[Either[BrowserFailure, Boolean]] = result {
    val pending = state.slots.get(digest(request.binding)).exists(_.replacement.nonEmpty)
    (request.ceremonyId.nonEmpty || pending) && replacementRecoveryIn(request, reconcile = false).exists(_._2)
  }

  def deliverReplacement(
    request: BrowserReplacementRequest,
    delivery: BrowserReplacementDelivery
  ): F[Either[BrowserFailure, BrowserSessionToken]] = result {
    if (!issuer.consumeReplacementDelivery(delivery, request)) deny()
    val (row, record) = requestReplacement(request).getOrElse(deny(BrowserFailure.Missing))
    val reservation   = row.reservation.getOrElse(deny())
    if (
      record.completionId != delivery.completionId ||
      replacementRecovery(
        state,
        reservation,
        digest(request.binding),
        request.token.map(digest)
      ) != BrowserReplacementAvailability.DeliveryAvailable
    ) deny()
    val completion = state.completions(record.completionId)
    val (updated, material) =
      MemoryBrowserRecordMachine.deliver(completion, limits.maxDeliveries).fold(deny, identity)
    save(state.copy(completions = state.completions.updated(record.completionId, updated)))
    material
  }

  def withSuccessorCompletion[A](view: BrowserView[P])(
    body: (Tx, VerifiedSuccessorCompletion) => A
  ): F[Either[TransactionFailure, A]] = {
    val entered = new AtomicBoolean()
    F.delay(owned[Either[TransactionFailure, A]](error => Left(refusedTransaction(error))) {
      monitor.synchronized {
        try {
          entry()
          if (!entered.compareAndSet(false, true)) deny(BrowserFailure.Used)
          val authorized = authorizeView(state, view)
          val id         = authorized.sessionId.getOrElse(deny())
          val reservation =
            state.replacements.valuesIterator.flatMap(_.reservation).find(_.successor.sessionId == id).getOrElse(deny())
          if (!authorized.host.exists(_.stamp == reservation.successor.principal)) deny()
          val completion = state.completions(reservation.attempt.ceremony.completionId)
          val tx         = newTransaction(state.host)
          inTransaction.set(true)
          try {
            val value = body(tx, issuer.successorCompletion(completion.hostCompletionId, id))
            authorizeView(state.copy(host = tx.hostState), view)
            save(state.copy(host = tx.hostState))
            Right(value)
          } finally { tx.close(); inTransaction.set(false) }
        } catch { case NonFatal(error) => Left(transactionFailure(error)) }
      }
    })
  }

}
