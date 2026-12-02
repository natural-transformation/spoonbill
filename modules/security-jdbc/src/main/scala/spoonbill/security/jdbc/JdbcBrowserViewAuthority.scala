package spoonbill.security.jdbc

import java.sql.{Connection, Timestamp}
import java.time.Instant
import java.util.UUID
import scala.util.Using
import scala.util.control.NonFatal
import spoonbill.core.auth.{BrowserOwnership, BrowserSlot}
import spoonbill.Qsid
import spoonbill.auth.*
import spoonbill.effect.Effect
import spoonbill.core.security.Identifiers.{ConnectionId, ViewOwnerId}
import spoonbill.core.security.Versions.{ViewOwnershipEpoch, ViewRevision}
import spoonbill.core.security.{ViewKey, ViewOwnership}
import spoonbill.security.transaction.*
import spoonbill.server.{BrowserBindingSecret, BrowserSessionToken}

/** Browser identity and view ownership, with ordinary and held host observations. */
private[jdbc] final class JdbcBrowserViewAuthority[F[_], P](context: JdbcBrowserContext[F, P], execution: JdbcBrowserExecution[F, P], reconcileOwnedViews: Connection => Unit)(using F: Effect[F]) {
  import context.*
  import JdbcBrowserContext.Lane
  import JdbcBrowserExecution.CheckAttempt
  import execution.*
  private val sessionAuthority = new JdbcBrowserViewAuthority.SessionAuthority(sessions)

  /**
   * Whether a check of this view may take the shared realm lock. An
   * ExclusiveScope provider's checks may, as before. With SharedViews, only an
   * eligible check of an authenticated view may: the one that resolves the
   * host once and decides at one checkpoint. Every other check, and every
   * writer, stays exclusive.
   */
  def sharedCheck(view: BrowserView[P]): Boolean =
    ownership == BrowserOwnership.ExclusiveScope || (heldHost.nonEmpty && heldEligible(view))

  def captureIn(
    connection: Connection,
    binding: BrowserBindingSecret,
    token: Option[BrowserSessionToken],
    activate: Boolean,
    generation: Option[Long] = None,
    fence: Option[JdbcViewFence] = None
  ): BrowserIdentity[P] = captureObservedIn(connection, binding, token, activate, generation, fence)._1

  /** captureIn, also returning the fenced view's snapshot revision, read under its lock. */
  def captureObservedIn(
    connection: Connection,
    binding: BrowserBindingSecret,
    token: Option[BrowserSessionToken],
    activate: Boolean,
    generation: Option[Long],
    fence: Option[JdbcViewFence]
  ): (BrowserIdentity[P], Option[Long]) = {
    val bindingHash = digest(binding)
    if (activate) token.foreach(value => sessionAuthority.activateIn(connection, digest(value), bindingHash))
    val (decided, revision) = sessionAuthority.authorizeObservedIn(
      connection,
      bindingHash,
      token.map(digest),
      authorization,
      generation,
      fence,
      allowPending = !activate
    )
    val identity = decided match {
      case JdbcBrowserAuthorization.Anonymous(current) => issuer.identity(binding, token, current, None)
      case JdbcBrowserAuthorization.Authenticated(session, principal) =>
        issuer.identity(binding, token, session.generation, Some(principal), Some(session.hostSessionId))
    }
    identity -> revision
  }
  /**
   * One fresh observation of the view. held = true marks the operations that
   * may take the held host's path: authorize, output admission, the guarded
   * write observation and the check of transact. Every other operation, such as
   * a ceremony, a pending continuation, a replacement or a successor
   * completion, keeps resolve and the ordinary clock.
   */
  def current(
    connection: Connection,
    view: BrowserView[P],
    held: Boolean = false,
    attempt: Option[CheckAttempt] = None
  ): BrowserIdentity[P] =
    currentObserved(connection, view, held, attempt)._1

  /** One fresh observation of the view, with its snapshot revision read in the same locked view read. */
  def currentObserved(
    connection: Connection,
    view: BrowserView[P],
    held: Boolean,
    attempt: Option[CheckAttempt]
  ): (BrowserIdentity[P], Long) = {
    if (!issuer.owns(view)) reject(OperationError.ForeignPermit)
    heldHost match {
      case Some(host) if held && heldEligible(view) => heldCurrent(connection, view, host, attempt)
      case _ =>
        val captured = view.identity
        val (fresh, revision) = captureObservedIn(
          connection,
          captured.binding,
          captured.token,
          false,
          Some(captured.generation),
          Some(JdbcViewFence(BrowserView.key(view.qsid), view.ownerId, view.epoch))
        )
        if (!captured.sameAuthority(fresh)) reject()
        renewOwnerLease(connection, BrowserView.key(view.qsid), view.ownerId, view.epoch)
        touchBinding(connection, captured.binding)
        fresh -> revision.getOrElse(reject(OperationError.StorageFailure))
    }
  }

  /** Decided from the captured view alone, before any host code runs. */
  def heldEligible(view: BrowserView[P]): Boolean = {
    val captured = view.identity
    captured.host.nonEmpty && captured.token.nonEmpty && captured.sessionId.nonEmpty
  }

  /**
   * One authenticated shared-view observation at one durable instant. The host
   * is resolved once under its locks, one clock checkpoint decides expiry, and
   * both renewals use that instant on the rows already locked. The host's
   * accepted hook runs last, after every authority and owner-lease check. A
   * view whose token, generation or owner changed is rejected; it never falls
   * back to the two-sample path.
   */
  def heldCurrent(
    connection: Connection,
    view: BrowserView[P],
    held: JdbcHeldHostSessions[P],
    attempt: Option[CheckAttempt]
  ): (BrowserIdentity[P], Long) = {
    val captured = view.identity
    val token    = captured.token.getOrElse(reject())
    val viewKey = BrowserView.key(view.qsid)
    val decided = sessionAuthority.authorizeHeldIn(
      connection,
      digest(captured.binding),
      digest(token),
      captured.generation,
      JdbcViewFence(viewKey, view.ownerId, view.epoch),
      sessionId => held.lockResolution(connection, sessionId),
      () => durableClock.checkpoint()
    )
    val fresh = issuer.identity(
      captured.binding,
      captured.token,
      decided.session.generation,
      Some(decided.resolution.principal),
      Some(decided.session.hostSessionId)
    )
    if (!captured.sameAuthority(fresh)) reject()
    renewOwnerLeaseAt(connection, viewKey, view.ownerId, view.epoch, decided.at)
    touchBindingAt(connection, captured.binding, decided.at)
    // The hook may write: from here on, this attempt is never replayed.
    attempt.foreach(_.nonReplayable())
    decided.resolution.onAcceptedAt(decided.at)
    fresh -> decided.snapshotRevision
  }

  def renewOwnerLease(connection: Connection, view: String, owner: UUID, epoch: Long): Unit =
    renewOwnerLeaseAt(connection, view, owner, epoch, now())

  def renewOwnerLeaseAt(connection: Connection, view: String, owner: UUID, epoch: Long, time: Instant): Unit = {
    val renewed = sql(connection,
      """UPDATE spoonbill_browser_view SET last_seen=GREATEST(last_seen,?) WHERE realm=? AND namespace=?
      AND view_id=? AND owner_id=? AND epoch=? AND last_seen>?""") { query =>
      query.setTimestamp(1, Timestamp.from(time)); query.setString(2, realm); query.setString(3, namespace)
      query.setString(4, view); query.setObject(5, owner); query.setLong(6, epoch)
      query.setTimestamp(7, Timestamp.from(time.minusSeconds(limits.retention.idleViewSeconds)))
      query.executeUpdate()
    }
    if (renewed != 1) reject(OperationError.Expired)
  }

  def inspectPrincipal(binding: BrowserBindingSecret, token: Option[BrowserSessionToken])(using
    Effect[F]
  ): F[Either[BrowserFailure, Option[P]]] =
    present(binding, token)(readRun(ownership == BrowserOwnership.ExclusiveScope) { (connection, _) =>
    val exists = sql(
      connection,
      "SELECT 1 FROM spoonbill_browser_slot WHERE realm=? AND namespace=? AND binding_hash=?"
    ) { query =>
      scope(query); query.setBytes(3, digest(binding).bytes); Using.resource(query.executeQuery())(_.next())
    }
    if (token.isEmpty && !exists) None
    else captureIn(connection, binding, token, activate = false).principal.map(_.value)
  })

  def capture(
    binding: BrowserBindingSecret,
    token: Option[BrowserSessionToken],
    activate: Boolean
  ): F[Either[BrowserFailure, BrowserIdentity[P]]] = present(binding, token)(admission { connection =>
    reap(connection)
    if (token.isEmpty) {
      val exists = sql(
        connection,
        "SELECT 1 FROM spoonbill_browser_slot WHERE realm=? AND namespace=? AND binding_hash=?"
      ) { query =>
        scope(query); query.setBytes(3, digest(binding).bytes); Using.resource(query.executeQuery())(_.next())
      }
      if (!exists) {
        if (count(connection, "spoonbill_browser_slot", "namespace") >= limits.retainedBindings)
          reject(OperationError.CapacityExceeded)
        val anonymous = sql(connection,
          "SELECT count(*) FROM spoonbill_browser_slot WHERE realm=? AND namespace=? AND current_session_id IS NULL") { query =>
          scope(query); Using.resource(query.executeQuery()) { rows => rows.next(); rows.getLong(1) }
        }
        if (anonymous >= limits.anonymousBindings) reject(OperationError.CapacityExceeded)
        sql(
          connection,
          "INSERT INTO spoonbill_browser_slot(realm,namespace,binding_hash,generation,last_seen) VALUES (?,?,?,?,?)"
        ) { query =>
          val initial = BrowserSlot.initial(retention.bindingFloor(connection))
          scope(query); query.setBytes(3, digest(binding).bytes); query.setLong(4, initial.generation)
          query.setTimestamp(5, Timestamp.from(now())); query.executeUpdate()
        }
      }
    }
    val captured = captureIn(connection, binding, token, activate)
    touchBinding(connection, binding)
    captured
  })

  case class ClaimAdmission(epoch: ViewOwnershipEpoch, unownedSince: Option[Instant])

  case class ClaimState(
    identity: BrowserIdentity[P],
    key: ViewKey,
    previous: Option[ViewOwnership],
    unownedSince: Option[Instant]
  ) {
    def admission: Option[ClaimAdmission] = previous.map(value => ClaimAdmission(value.epoch, unownedSince))
  }

  def claimState(
    connection: Connection,
    identity: BrowserIdentity[P],
    qsid: Qsid,
    existingOnly: Boolean
  ): ClaimState = {
    if (!issuer.owns(identity)) reject(OperationError.ForeignPermit)
    // Peers cannot reconcile this process's uncertain claim tuples. Recover
    // local capacity independently of their shared sweep reservation, and
    // before reap can stage an expiry that might subsequently roll back.
    if (lifecycle.synchronized(ownedViews.size.toLong >= ownedViewLimit)) reconcileOwnedViews(connection)
    reap(connection)
    val fresh = captureIn(connection, identity.binding, identity.token, false, Some(identity.generation))
    if (!identity.sameAuthority(fresh)) reject()
    val key = qsid.viewKey
    val (previous, unownedSince) = sql[(Option[ViewOwnership], Option[Instant])](
      connection,
      """SELECT binding_hash,epoch,owner_id,last_seen FROM spoonbill_browser_view
      WHERE realm=? AND namespace=? AND view_id=? FOR UPDATE"""
    ) { query =>
      scope(query); query.setString(3, key.value)
      Using.resource(query.executeQuery()) { rows =>
        if (!rows.next()) (None, None)
        else {
          val current = viewOwnership(key, storedBinding(rows.getBytes(1)), rows.getLong(2),
            Option(rows.getObject(3, classOf[UUID])))
          (Some(current), Option.when(current.owner.isEmpty)(rows.getTimestamp(4).toInstant))
        }
      }
    }
    if (existingOnly && previous.isEmpty) reject(OperationError.NotPrepared)
    if (previous.exists(_.binding != digest(identity.binding))) reject()
    ClaimState(fresh, key, previous, unownedSince)
  }

  /**
   * Reserve a server-generated HTTP bootstrap view without taking ownership.
   */
  def registerView(identity: BrowserIdentity[P], qsid: Qsid)(using
    Effect[F]
  ): F[Either[BrowserFailure, Unit]] =
    admission { connection =>
      val state = claimState(connection, identity, qsid, existingOnly = false)
      if (state.previous.isEmpty) {
        if (count(connection, "spoonbill_browser_view", "namespace") >= limits.retainedViews)
          reject(OperationError.CapacityExceeded)
        // A reservation owns no fence: its first acquisition reaches the
        // raised floor, including the final epoch. V4 requires epoch > 0, so
        // the default floor 1 retains the first registered claim at epoch 2.
        val reservedEpoch = ViewOwnershipEpoch.fromLong(math.max(1L, retention.viewFloor(connection) - 1L))
          .fold(_ => reject(OperationError.StorageFailure), value => value)
        val registered = ViewOwnership.create(state.key, digest(identity.binding), reservedEpoch)
        sql(
          connection,
          """INSERT INTO spoonbill_browser_view(realm,namespace,view_id,binding_hash,owner_id,epoch,last_seen)
          VALUES (?,?,?,?,NULL,?,?)"""
        ) { query =>
          scope(query); query.setString(3, registered.view.value); query.setBytes(4, registered.binding.bytes)
          query.setLong(5, registered.epoch.toLong); query.setTimestamp(6, Timestamp.from(now()))
          query.executeUpdate(); ()
        }
      }
    }

  def claim(
    identity: BrowserIdentity[P],
    qsid: Qsid,
    connectionId: ConnectionId,
    existingOnly: Boolean
  ): F[Either[BrowserFailure, BrowserView[P]]] = {
    def acquire(admitted: Option[Option[ClaimAdmission]]): F[Either[BrowserFailure, BrowserView[P]]] =
      admission { connection =>
        val state = claimState(connection, identity, qsid, existingOnly)
        if (admitted.exists(_ != state.admission)) reject()
        claimIn(connection, state, connectionId, qsid)
      }
    if (ownership == BrowserOwnership.ExclusiveScope) acquire(None)
    else
      F.flatMap(run(connection => claimState(connection, identity, qsid, existingOnly).admission)) {
        case Left(error) => F.pure(Left(error))
        // This read is the durable admission boundary. If a takeover or release
        // wins before acquisition, a paused request may not steal ownership back.
        // Recreated reservations can reuse an unowned predecessor epoch, but
        // their last_seen advances across the positive idle retention window.
        // Owned renewals keep the same fence and do not invalidate admission.
        case Right(observed) => acquire(Some(observed))
      }
  }

  def claimIn(
    connection: Connection,
    state: ClaimState,
    connectionId: ConnectionId,
    qsid: Qsid
  ): BrowserView[P] = {
    val ClaimState(identity, key, previous, _) = state
    if (previous.exists(_.epoch.next.isLeft)) reject(OperationError.CapacityExceeded)
    if (previous.isEmpty && count(connection, "spoonbill_browser_view", "namespace") >= limits.retainedViews)
      reject(OperationError.CapacityExceeded)
    if (!previous.exists(_.owner.nonEmpty)) {
      val active = sql(
        connection,
        "SELECT count(*) FROM spoonbill_browser_view WHERE realm=? AND namespace=? AND binding_hash=? AND owner_id IS NOT NULL"
      ) { query =>
        scope(query); query.setBytes(3, digest(identity.binding).bytes)
        Using.resource(query.executeQuery()) { rows =>
          rows.next(); rows.getLong(1)
        }
      }
      if (active >= limits.activeViewsPerBinding) reject(OperationError.CapacityExceeded)
    }
    val owner = newId()
    val acquired = ownershipDecision(previous match {
      case Some(current) => current.acquire(digest(identity.binding), current.epoch, ViewOwnerId.fromUuid(owner))
      case None =>
        val floor = ViewOwnershipEpoch.fromLong(retention.viewFloor(connection))
          .fold(_ => reject(OperationError.StorageFailure), value => value)
        ViewOwnership.firstClaim(key, digest(identity.binding), floor, ViewOwnerId.fromUuid(owner))
    })
    val epoch = acquired.epoch.toLong
    lifecycle.synchronized {
      // Keep the predecessor until settlement is known: a same-view takeover
      // needs one pending tuple without consuming another durable view slot.
      if (ownedViews.size.toLong >= ownedViewLimit)
        reject(OperationError.CapacityExceeded)
      // Register before dispatch so unknown commit can still be conditionally
      // released. Failed claims are harmless candidates for final cleanup.
      ownedViews += (key.value -> owner) -> OwnedView(JdbcBindingDigest.from(acquired), owner, epoch)
    }
    sql(
      connection,
      """INSERT INTO spoonbill_browser_view(realm,namespace,view_id,binding_hash,owner_id,epoch,last_seen)
      VALUES (?,?,?,?,?,?,?) ON CONFLICT(realm,namespace,view_id) DO UPDATE SET owner_id=EXCLUDED.owner_id,epoch=EXCLUDED.epoch,last_seen=EXCLUDED.last_seen"""
    ) { query =>
      scope(query); query.setString(3, acquired.view.value); query.setBytes(4, acquired.binding.bytes);
      query.setObject(5, owner); query.setLong(6, epoch); query.setTimestamp(7, Timestamp.from(now())); query.executeUpdate()
    }
    issuer.view(identity, qsid, connectionId, owner, epoch)
  }

  def authorize(view: BrowserView[P]): F[Either[BrowserFailure, BrowserIdentity[P]]] =
    readRun(sharedCheck(view))((connection, attempt) => current(connection, view, held = true, attempt))

  /**
   * One check of the view, as authorize, that also reads its snapshot revision
   * in the same locked view read. The receipt is issued only after the
   * transaction's acknowledged commit and binds this provider, the view, its
   * owner and its epoch.
   */
  def guardedWriteObservations: Option[BrowserWriteObservations[F, P]] = Some(writeObservations)
  object writeObservations extends BrowserWriteObservations[F, P] {
    def observeWrite(view: BrowserView[P]): F[Either[BrowserFailure, BrowserWriteObservation[P]]] =
      F.map(readRun(sharedCheck(view)) { (connection, attempt) =>
        val (identity, revision) = currentObserved(connection, view, held = true, attempt)
        identity -> ViewRevision.fromLong(revision).fold(_ => reject(OperationError.StorageFailure), value => value)
      })(_.flatMap { case (identity, revision) =>
        issuer.writeObservation(identity, view, revision).toRight(BrowserFailure.Closed)
      })
  }

  /**
   * Admit one already materialized output under the same authoritative lock as
   * takeover, logout and host writes. No frame escapes an unknown settlement. A
   * frame admitted before takeover may still arrive afterward in transport.
   */
  def admitOutput[A](view: BrowserView[P], output: A)(using Effect[F]): F[Either[BrowserFailure, A]] =
    readRun(sharedCheck(view)) { (connection, attempt) =>
      current(connection, view, held = true, attempt); output
    }

  def admitOutputIf[A](view: BrowserView[P], output: A)(allowed: BrowserIdentity[P] => Boolean)(using
    Effect[F]
  ): F[Either[BrowserFailure, A]] = readRun(sharedCheck(view)) { (connection, attempt) =>
    if (!allowed(current(connection, view, held = true, attempt))) reject()
    output
  }

  def release(view: BrowserView[P]): F[Unit] = F.map(owned(Lane.Cleanup) {
    transaction { connection =>
      if (issuer.owns(view)) {
        val key = view.qsid.viewKey
        val binding = digest(view.identity.binding)
        val nextEpoch = releasedEpoch(key, binding, view.ownerId, view.epoch)
        sql(
          connection,
          """UPDATE spoonbill_browser_view SET owner_id=NULL,epoch=?,last_seen=?
        WHERE realm=? AND namespace=? AND view_id=? AND binding_hash=? AND owner_id=? AND epoch=?"""
        ) { query =>
          query.setLong(1, nextEpoch); query.setTimestamp(2, Timestamp.from(now()))
          query.setString(3, realm); query.setString(4, namespace)
          query.setString(5, key.value); query.setBytes(6, binding.bytes)
          query.setObject(7, view.ownerId); query.setLong(8, view.epoch); query.executeUpdate()
        }
      }
      ()
    }
  }) {
    case Right(_) =>
      lifecycle.synchronized {
        val id = BrowserView.key(view.qsid) -> view.ownerId
        if (ownedViews.get(id).exists(_.epoch == view.epoch)) ownedViews -= id
      }
    case Left(TransactionFailure.Rejected(OperationError.ScopeClosed)) => ()
    case Left(_)                                                       => reject(OperationError.StorageFailure)
  }

  def logout(
    binding: BrowserBindingSecret,
    token: Option[BrowserSessionToken]
  ): F[Either[BrowserFailure, Unit]] = present(binding, token)(run { connection =>
    sessionAuthority.logoutIn(connection, digest(binding))
    sql(
      connection,
      """DELETE FROM spoonbill_auth_material m USING spoonbill_auth_ceremony c
      WHERE m.realm=? AND m.namespace=? AND c.realm=m.realm AND c.namespace=m.namespace AND c.completion_id=m.completion_id AND c.binding_hash=?"""
    ) { query =>
      scope(query); query.setBytes(3, digest(binding).bytes); query.executeUpdate(); ()
    }
  })

}

private[jdbc] object JdbcBrowserViewAuthority {
  final class SessionAuthority(val rows: JdbcBrowserContext.SessionRows) {
    import rows.*

    /** Activate within a supplied outer transaction. Refusal must abort it. */
    def activateIn(connection: Connection, tokenHash: JdbcTokenDigest, bindingHash: JdbcBindingDigest): ActiveBrowserSession = {
      if (connection.getAutoCommit) throw new JdbcAuthException(OperationError.TransactionRequired)
      val now = clock()
      val result = rowByToken(connection, tokenHash).toRight(OperationError.NotPrepared).flatMap { row =>
        checkHost(connection, row, bindingHash, now).flatMap { _ =>
          slotPosition(connection, bindingHash).toRight(OperationError.NotPrepared).flatMap { current =>
            val latest       = rowByToken(connection, tokenHash).getOrElse(throw new JdbcAuthException(OperationError.NotPrepared))
            val decisionTime = clock()
            checkHost(connection, latest, bindingHash, decisionTime).flatMap { _ =>
              latest.activeGeneration match {
                case Some(_) => active(current, latest)
                case None =>
                  pending(connection, current, latest, decisionTime).flatMap { slot =>
                    val activated = latest.replacement match {
                      case Some(replacement) => slot.activateReplacement(
                        replacement.id,
                        latest.prepared.expectedSlotGeneration,
                        replacement.predecessor,
                        latest.prepared.hostSessionId,
                        replacement.expiresAt,
                        decisionTime
                      )
                      case None => slot.activate(latest.prepared.hostSessionId, latest.prepared.expectedSlotGeneration)
                    }
                    activated.left.map(slotError).map { nextSlot =>
                      val next = nextSlot.generation
                      if (latest.replacement.nonEmpty) {
                        // The slot lock excludes every successor claim. All owners
                        // still attached to this binding belong to the predecessor
                        // generation, including owners whose process has crashed.
                        // Retain rows and release ownership at the next epoch,
                        // or clear the owner at the final epoch without wrapping.
                        // Already-active retries never retire successor owners.
                        statement(
                          connection,
                          """UPDATE spoonbill_browser_view SET owner_id=NULL,
                      epoch=CASE WHEN epoch<9223372036854775807 THEN epoch+1 ELSE epoch END
                      WHERE realm=? AND namespace=? AND binding_hash=? AND owner_id IS NOT NULL"""
                        ) { query =>
                          scope(query); query.setBytes(3, bindingHash.bytes); query.executeUpdate()
                        }
                      }
                      statement(
                        connection,
                        """UPDATE spoonbill_browser_slot SET generation = ?, current_session_id = ?
                    WHERE realm = ? AND namespace = ? AND binding_hash = ? AND generation = ?"""
                      ) { query =>
                        query.setLong(1, next); query.setObject(2, nextSlot.current.orNull)
                        query.setString(3, realm); query.setString(4, cookieNamespace);
                        query.setBytes(5, bindingHash.bytes)
                        query.setLong(6, current.generation)
                        if (query.executeUpdate() != 1) throw new JdbcAuthException(OperationError.HostDenied)
                      }
                      statement(
                        connection,
                        """UPDATE spoonbill_browser_session SET active_generation = ?
                    WHERE realm = ? AND namespace = ? AND token_hash = ?"""
                      ) { query =>
                        query.setLong(1, next); query.setString(2, realm); query.setString(3, cookieNamespace)
                        query.setBytes(4, tokenHash.bytes)
                        if (query.executeUpdate() != 1) throw new JdbcAuthException(OperationError.NotPrepared)
                      }
                      statement(
                        connection,
                        """UPDATE spoonbill_browser_completion SET acknowledged_at = ?
                    WHERE realm = ? AND namespace = ? AND completion_id = ?"""
                      ) { query =>
                        query.setTimestamp(1, Timestamp.from(decisionTime)); query.setString(2, realm);
                        query.setString(3, cookieNamespace)
                        query.setObject(4, latest.prepared.completionId)
                        if (query.executeUpdate() != 1) throw new JdbcAuthException(OperationError.NotPrepared)
                      }
                      host.acknowledge(
                        connection,
                        latest.prepared.hostCompletionId,
                        latest.prepared.hostSessionId,
                        decisionTime
                      )
                      ActiveBrowserSession(latest.prepared.hostSessionId, next, latest.prepared.sessionExpiresAt)
                    }
                  }
              }
            }
          }
        }
      }
      result.fold(error => throw new JdbcAuthException(error), identity)
    }

    /**
     * Authorize the session and return the snapshot revision from the same locked
     * view read when a fence was supplied.
     */
    def authorizeObservedIn[P](
      connection: Connection,
      bindingHash: JdbcBindingDigest,
      tokenHash: Option[JdbcTokenDigest],
      authorization: HostSessionAuthorization[P],
      expectedGeneration: Option[Long],
      viewFence: Option[JdbcViewFence],
      allowPending: Boolean
    ): (JdbcBrowserAuthorization[P], Option[Long]) = {
      def reject(error: OperationError): Nothing            = throw new JdbcAuthException(error)
      def required[A](result: Either[OperationError, A]): A = result.fold(reject, identity)
      def principal(row: Row): P = {
        if (row.prepared.bindingHash != bindingHash) reject(OperationError.HostDenied)
        val time = clock()
        required(checkSession(row, time))
        authorization.authorize(connection, row.prepared.hostSessionId, time).getOrElse(reject(OperationError.HostDenied))
      }
      try {
        if (connection.getAutoCommit) reject(OperationError.TransactionRequired)
        if (expectedGeneration.exists(_ < 0)) reject(OperationError.HostDenied)
        viewFence.foreach { fence =>
          if (!validViewId(fence.viewId)) reject(OperationError.InvalidDefinition)
          if (fence.epoch <= 0) reject(OperationError.HostDenied)
        }
        val initial = tokenHash.map { token =>
          val row = rowByToken(connection, token).getOrElse(reject(OperationError.NotPrepared))
          row -> principal(row)
        }
        val current = slotPosition(connection, bindingHash).getOrElse(reject(OperationError.NotPrepared))
        if (expectedGeneration.exists(_ != current.generation)) reject(OperationError.HostDenied)
        val revision = viewFence.map { fence =>
          val owned = view(connection, fence.viewId).getOrElse(reject(OperationError.NotPrepared))
          required(checkView(owned, bindingHash, fence.ownerId, fence.epoch))
          owned.snapshotRevision
        }
        val decided = initial match {
          case None =>
            if (current.current.nonEmpty) reject(OperationError.HostDenied)
            JdbcBrowserAuthorization.Anonymous(current.generation)
          case Some((before, captured)) =>
            val latest = rowByToken(connection, before.prepared.tokenHash).getOrElse(reject(OperationError.NotPrepared))
            if (latest.prepared != before.prepared) reject(OperationError.CapacityOrConflict)
            val fresh = principal(latest)
            if (fresh != captured) reject(OperationError.HostDenied)
            // Host hooks may wait on row locks. Expiry must be sampled after the
            // final hook as well, not only before it acquires those locks.
            required(checkSession(latest, clock()))
            if (allowPending && latest.activeGeneration.isEmpty) {
              if (pendingLinkage(connection, bindingHash, current.generation).nonEmpty)
                reject(OperationError.HostDenied)
              required(pending(connection, current, latest, clock()))
              JdbcBrowserAuthorization.Anonymous(current.generation)
            } else JdbcBrowserAuthorization.Authenticated(required(active(current, latest)), fresh)
        }
        decided -> revision
      } catch {
        case error: JdbcAuthException => throw error
        // Keep the cause: a deadlock abort is recognized by its SQLSTATE and retried.
        case NonFatal(cause) => throw new JdbcAuthException(OperationError.StorageFailure, cause)
      }
    }

    /**
     * The managed provider's check of an active view captured as authenticated,
     * with a host that holds its resolution. It takes the locks of authorizeObservedIn in
     * the same order, host -> slot -> view, but resolves the host once: lockHost
     * runs after the token row and before the slot lock, and its resolution stays
     * valid until settlement. Every time rule is decided at one instant from
     * checkpoint, sampled after the last lock and returned for the caller's
     * renewals. The first structural failure found under the locks is kept until
     * that instant, so expiry and host denial keep the priority that authorizeObservedIn
     * gives them when its time samples are equal. A stable host denial, which only
     * expiry outranks, takes the instant without the slot and view locks. A
     * rejection that authorizeObservedIn makes before it samples any time takes no
     * checkpoint here either.
     */
    def authorizeHeldIn[P](
      connection: Connection,
      bindingHash: JdbcBindingDigest,
      tokenHash: JdbcTokenDigest,
      expectedGeneration: Long,
      fence: JdbcViewFence,
      lockHost: UUID => Option[JdbcHeldResolution[P]],
      checkpoint: () => Instant
    ): JdbcHeldAuthorization[P] = {
      def reject(error: OperationError): Nothing = throw new JdbcAuthException(error)
      try {
        if (connection.getAutoCommit) reject(OperationError.TransactionRequired)
        if (expectedGeneration < 0) reject(OperationError.HostDenied)
        if (!validViewId(fence.viewId)) reject(OperationError.InvalidDefinition)
        if (fence.epoch <= 0) reject(OperationError.HostDenied)
        val before = rowByToken(connection, tokenHash).getOrElse(reject(OperationError.NotPrepared))
        JdbcHeldAuthority.untimed(before.prepared.bindingHash == bindingHash, before.revoked).foreach(reject)
        // Host locks come before the framework's slot and view locks.
        lockHost(before.prepared.hostSessionId) match {
          case None =>
            // A stable host denial: only session expiry outranks it, so it takes
            // the instant without waiting for the slot and view locks.
            reject(JdbcHeldAuthority.denied(before.prepared.sessionExpiresAt, checkpoint()))
          case Some(held) =>
            val structural = for {
              current <- slotPosition(connection, bindingHash).toRight(OperationError.NotPrepared)
              _       <- Either.cond(current.generation == expectedGeneration, (), OperationError.HostDenied)
              owned   <- view(connection, fence.viewId).toRight(OperationError.NotPrepared)
              _       <- checkView(owned, bindingHash, fence.ownerId, fence.epoch)
              latest  <- rowByToken(connection, tokenHash).toRight(OperationError.NotPrepared)
              _       <- Either.cond(latest.prepared == before.prepared, (), OperationError.CapacityOrConflict)
              _       <- Either.cond(!latest.revoked, (), OperationError.HostDenied)
              session <- active(current, latest)
            } yield session -> owned.snapshotRevision
            // The one durable instant, after every lock this check waits for.
            val at        = checkpoint()
            val deadlines = JdbcHeldAuthority.HostDeadlines(held.principal.expiresAt, held.validUntilExclusive)
            JdbcHeldAuthority
              .decide(before.prepared.sessionExpiresAt, deadlines, structural, at)
              .map { case (session, revision) => JdbcHeldAuthorization(session, held, at, revision) }
              .fold(reject, identity)
        }
      } catch {
        case error: JdbcAuthException => throw error
        // Keep the cause: a deadlock abort is recognized by its SQLSTATE.
        case NonFatal(cause) => throw new JdbcAuthException(OperationError.StorageFailure, cause)
      }
    }

    /**
     * Caller has validated the binding cookie and same-origin/CSRF contract.
     * Logout targets the slot, including all pending outcomes at its generation.
     */
    def logoutIn(connection: Connection, bindingHash: JdbcBindingDigest): Long = {
      if (connection.getAutoCommit) throw new JdbcAuthException(OperationError.TransactionRequired)
      val result = slot(connection, bindingHash).toRight(OperationError.NotPrepared).flatMap { current =>
        current.retire.left.map(slotError).map { retired =>
          val next = retired.generation
          statement(
            connection,
            """UPDATE spoonbill_browser_slot SET generation = ?, current_session_id = NULL
          WHERE realm = ? AND namespace = ? AND binding_hash = ? AND generation = ?"""
          ) { query =>
            query.setLong(1, next); query.setString(2, realm); query.setString(3, cookieNamespace)
            query.setBytes(4, bindingHash.bytes); query.setLong(5, current.generation)
            if (query.executeUpdate() != 1) throw new JdbcAuthException(OperationError.HostDenied)
          }
          // A pending replacement may be terminally undeliverable while its
          // predecessor process is gone. Reset must free those obsolete owners
          // for a fresh login. The post-lock EXISTS observes the captured old
          // generation or already-active successor without changing ordinary
          // non-replacement logout ownership semantics.
          statement(
            connection,
            """UPDATE spoonbill_browser_view v SET owner_id=NULL,
          epoch=CASE WHEN epoch<9223372036854775807 THEN epoch+1 ELSE epoch END
          WHERE v.realm=? AND v.namespace=? AND v.binding_hash=? AND v.owner_id IS NOT NULL
          AND EXISTS (SELECT 1 FROM spoonbill_browser_replacement r
            WHERE r.realm=v.realm AND r.namespace=v.namespace AND r.binding_hash=v.binding_hash
            AND (r.generation=? OR r.successor_session_id=?) AND r.successor_session_id IS NOT NULL)"""
          ) { query =>
            scope(query); query.setBytes(3, bindingHash.bytes); query.setLong(4, current.generation)
            query.setObject(5, current.current.orNull); query.executeUpdate()
          }
          next
        }
      }
      result.fold(error => throw new JdbcAuthException(error), identity)
    }
  }
}
