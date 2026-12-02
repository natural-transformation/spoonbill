package spoonbill.security.jdbc

import java.sql.{Connection, PreparedStatement, SQLException, Timestamp}
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import scala.util.Using
import scala.util.control.NonFatal
import spoonbill.core.auth.{BrowserSlot, BrowserSlotError, CeremonyId, HostPrincipalStamp}
import spoonbill.core.security.Sha256Digest
import spoonbill.security.transaction.OperationError

/** Session SQL for transactions admitted by JdbcBrowserPersistence under its realm lock. */
private[jdbc] final class JdbcBrowserSessions(
  realm: String,
  cookieNamespace: String,
  clock: () => Instant,
  host: HostSessionHooks
) {
  // Read-only position for checks which do not inspect a pending replacement.
  // A transition always reconstructs the complete BrowserSlot instead.
  private case class SlotPosition(generation: Long, current: Option[UUID])
  private case class PendingReplacement(id: CeremonyId, predecessor: UUID, successor: UUID)
  private case class ReplacementActivation(
    id: CeremonyId,
    predecessor: UUID,
    principal: HostPrincipalStamp,
    expiresAt: Instant
  )
  private case class Row(
    prepared: PreparedBrowserSession,
    activeGeneration: Option[Long],
    revoked: Boolean,
    acknowledged: Boolean,
    replacement: Option[ReplacementActivation]
  )
  private case class View(binding: Sha256Digest, owner: Option[UUID], epoch: Long, snapshotRevision: Long)

  /** Explicit migration/bootstrap step. Never called implicitly by requests. */
  def initialize(connection: Connection): Unit = {
    schema.foreach(sql => Using.resource(connection.createStatement())(_.executeUpdate(sql)))
    JdbcBrowserRetention.initialize(connection)
    // The inline snapshot writer clears the reference pointer column.
    JdbcSnapshotReferences.initialize(connection)
  }

  /**
   * Join the caller's host transaction and create new browser records.
   * An exact duplicate fails.
   * Slot ownership and expiry are checked under the slot lock, and database
   * uniqueness rejects conflicting identities. No freshness assertion from the
   * caller is trusted. A refusal MUST roll back the whole host transaction;
   * this method never commits, rolls back, closes or retries that transaction.
   */
  def prepareNew(connection: Connection, prepared: PreparedBrowserSession): PreparedReceipt =
    try {
      if (connection.getAutoCommit) throw new JdbcAuthException(OperationError.TransactionRequired)
      val normalized = prepared.copy(
        sessionExpiresAt = micros(prepared.sessionExpiresAt),
        completionExpiresAt = micros(prepared.completionExpiresAt)
      )
      val current =
        slotPosition(connection, normalized.bindingHash).getOrElse(throw new JdbcAuthException(OperationError.NotPrepared))
      insertNewPreparation(connection, normalized, current)
    } catch {
      case error: JdbcAuthException => throw error
      case error: SQLException =>
        throw new JdbcAuthException(
          if (error.getSQLState == "23505") OperationError.CapacityOrConflict else OperationError.StorageFailure
        )
    }

  private def checkPreparationExpiry(prepared: PreparedBrowserSession): Unit = {
    val now = clock()
    if (
      !now.isBefore(prepared.sessionExpiresAt) || !now.isBefore(prepared.completionExpiresAt) ||
      prepared.completionExpiresAt.isAfter(prepared.sessionExpiresAt)
    )
      throw new JdbcAuthException(OperationError.Expired)
  }

  private def insertNewPreparation(
    connection: Connection,
    prepared: PreparedBrowserSession,
    current: SlotPosition
  ): PreparedReceipt = {
    if (prepared.expectedSlotGeneration < 0 || current.generation != prepared.expectedSlotGeneration)
      throw new JdbcAuthException(OperationError.HostDenied)
    checkPreparationExpiry(prepared)
    statement(
      connection,
      """WITH inserted_session AS (
      INSERT INTO spoonbill_browser_session
        (realm, namespace, token_hash, host_session_id, binding_hash, origin_generation, expires_at, revoked)
        SELECT ?, ?, ?, ?, ?, ?, ?, FALSE
        WHERE NOT EXISTS (SELECT 1 FROM spoonbill_browser_replacement r
          WHERE r.realm=? AND r.namespace=? AND r.binding_hash=? AND r.generation=? AND r.successor_session_id IS NOT NULL)
        RETURNING realm, namespace, token_hash)
      INSERT INTO spoonbill_browser_completion
        (realm, namespace, completion_id, host_completion_id, token_hash, expires_at)
        SELECT realm, namespace, ?, ?, token_hash, ? FROM inserted_session"""
    ) { query =>
      scope(query); query.setBytes(3, prepared.tokenHash.bytes); query.setObject(4, prepared.hostSessionId)
      query.setBytes(5, prepared.bindingHash.bytes); query.setLong(6, prepared.expectedSlotGeneration)
      query.setTimestamp(7, Timestamp.from(prepared.sessionExpiresAt))
      query.setString(8, realm); query.setString(9, cookieNamespace); query.setBytes(10, prepared.bindingHash.bytes)
      query.setLong(11, prepared.expectedSlotGeneration)
      query.setObject(12, prepared.completionId); query.setObject(13, prepared.hostCompletionId)
      query.setTimestamp(14, Timestamp.from(prepared.completionExpiresAt))
      if (query.executeUpdate() != 1) throw new JdbcAuthException(OperationError.CapacityOrConflict)
    }
    // A conflicting unique-key insert on another slot can wait and then roll
    // back. Its wait must not let newly inserted preparation outlive admission.
    checkPreparationExpiry(prepared)
    receipt(prepared)
  }

  /** Activate within a supplied outer transaction. Refusal must abort it. */
  def activateIn(connection: Connection, tokenHash: Sha256Digest, bindingHash: Sha256Digest): ActiveBrowserSession = {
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
  private[jdbc] def authorizeObservedIn[P](
    connection: Connection,
    bindingHash: Sha256Digest,
    tokenHash: Option[Sha256Digest],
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
  private[jdbc] def authorizeHeldIn[P](
    connection: Connection,
    bindingHash: Sha256Digest,
    tokenHash: Sha256Digest,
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
  def logoutIn(connection: Connection, bindingHash: Sha256Digest): Long = {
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

  private def validViewId(value: String): Boolean =
    value.nonEmpty && value.length <= 192 && value.forall(character => character >= ' ' && character <= '~')

  private def checkView(value: View, binding: Sha256Digest, owner: UUID, epoch: Long): Either[OperationError, Unit] =
    if (value.binding != binding || value.epoch != epoch || !value.owner.contains(owner)) Left(OperationError.HostDenied)
    else Right(())

  private def view(connection: Connection, id: String): Option[View] =
    statement(
      connection,
      """SELECT binding_hash, owner_id, epoch, snapshot_revision FROM spoonbill_browser_view
      WHERE realm = ? AND namespace = ? AND view_id = ? FOR UPDATE"""
    ) { query =>
      scope(query); query.setString(3, id)
      Using.resource(query.executeQuery()) { result =>
        if (!result.next()) None
        else {
          val binding = Sha256Digest
            .fromBytes(result.getBytes(1))
            .fold(_ => throw new JdbcAuthException(OperationError.StorageFailure), identity)
          Some(View(binding, Option(result.getObject(2, classOf[UUID])), result.getLong(3), result.getLong(4)))
        }
      }
    }

  private def checkHost(
    connection: Connection,
    row: Row,
    binding: Sha256Digest,
    now: Instant
  ): Either[OperationError, Unit] =
    if (row.prepared.bindingHash != binding) Left(OperationError.HostDenied)
    else
      checkSession(row, now).flatMap { _ =>
        val current = row.replacement match {
          case Some(expected) if row.activeGeneration.isEmpty =>
            host.isReplacementCurrent(connection, row.prepared.hostSessionId, expected.principal, now)
          case _ => host.isCurrent(connection, row.prepared.hostSessionId, now)
        }
        if (current) Right(()) else Left(OperationError.HostDenied)
      }

  private def checkSession(row: Row, now: Instant): Either[OperationError, Unit] =
    if (row.revoked) Left(OperationError.HostDenied)
    else if (!now.isBefore(row.prepared.sessionExpiresAt)) Left(OperationError.Expired)
    else Right(())

  private def pending(
    connection: Connection,
    current: SlotPosition,
    row: Row,
    now: Instant
  ): Either[OperationError, BrowserSlot] =
    checkSession(row, now).flatMap { _ =>
      if (current.generation != row.prepared.expectedSlotGeneration) Left(OperationError.HostDenied)
      else {
        val replacement = pendingLinkage(connection, row.prepared.bindingHash, current.generation)
        if (replacement.exists(_.successor != row.prepared.hostSessionId)) Left(OperationError.CapacityOrConflict)
        else if (row.acknowledged || row.activeGeneration.isDefined) Left(OperationError.PermitUsed)
        else if (!now.isBefore(row.prepared.completionExpiresAt)) Left(OperationError.Expired)
        else Right(completeSlot(current, replacement))
      }
    }

  /** Expired reservations remain fences until the slot generation advances. */
  private def pendingLinkage(
    connection: Connection,
    binding: Sha256Digest,
    generation: Long
  ): Option[PendingReplacement] =
    statement(
      connection,
      """SELECT ceremony_id, predecessor_session_id, successor_session_id FROM spoonbill_browser_replacement
      WHERE realm=? AND namespace=? AND binding_hash=? AND generation=? AND successor_session_id IS NOT NULL"""
    ) { query =>
      scope(query); query.setBytes(3, binding.bytes); query.setLong(4, generation)
      Using.resource(query.executeQuery()) { rows =>
        if (rows.next())
          Some(PendingReplacement(CeremonyId(rows.getObject(1, classOf[UUID])),
            rows.getObject(2, classOf[UUID]), rows.getObject(3, classOf[UUID])))
        else None
      }
    }

  private def active(current: SlotPosition, row: Row): Either[OperationError, ActiveBrowserSession] =
    if (
      row.activeGeneration
        .contains(current.generation) && current.current.contains(row.prepared.hostSessionId) && row.acknowledged
    )
      Right(ActiveBrowserSession(row.prepared.hostSessionId, current.generation, row.prepared.sessionExpiresAt))
    else Left(OperationError.HostDenied)

  private def slotError(error: BrowserSlotError): OperationError = error match {
    case BrowserSlotError.Denied    => OperationError.HostDenied
    case BrowserSlotError.Expired   => OperationError.Expired
    case BrowserSlotError.Exhausted => OperationError.CapacityExceeded
  }

  private def receipt(value: PreparedBrowserSession): PreparedReceipt =
    PreparedReceipt(value.completionId, value.hostSessionId, value.expectedSlotGeneration)

  private def scope(query: PreparedStatement): Unit = { query.setString(1, realm); query.setString(2, cookieNamespace) }
  private def micros(value: Instant): Instant       = value.truncatedTo(ChronoUnit.MICROS)

  private def slotPosition(connection: Connection, binding: Sha256Digest): Option[SlotPosition] =
    statement(
      connection,
      """SELECT generation, current_session_id FROM spoonbill_browser_slot
      WHERE realm = ? AND namespace = ? AND binding_hash = ? FOR UPDATE"""
    ) { query =>
      scope(query); query.setBytes(3, binding.bytes)
      Using.resource(query.executeQuery()) { result =>
        if (result.next()) Some(SlotPosition(result.getLong(1), Option(result.getObject(2, classOf[UUID])))) else None
      }
    }

  private[jdbc] def slot(connection: Connection, binding: Sha256Digest): Option[BrowserSlot] =
    slotPosition(connection, binding).map { current =>
      // Read linkage after acquiring the slot lock: a reservation may have
      // committed while this transaction waited on the preceding statement.
      completeSlot(current, pendingLinkage(connection, binding, current.generation))
    }

  private def completeSlot(current: SlotPosition, replacement: Option[PendingReplacement]): BrowserSlot = {
    if (replacement.exists(row => !current.current.contains(row.predecessor)))
      throw new JdbcAuthException(OperationError.StorageFailure)
    BrowserSlot.reconstitute(current.generation, current.current, replacement.map(_.id))
      .getOrElse(throw new JdbcAuthException(OperationError.StorageFailure))
  }

  private def rowByToken(connection: Connection, hash: Sha256Digest): Option[Row] =
    statement(
      connection,
      """SELECT c.completion_id, c.host_completion_id, s.host_session_id,
      s.binding_hash, s.token_hash, s.origin_generation, s.expires_at AS session_expiry,
      c.expires_at AS completion_expiry, s.active_generation, s.revoked, c.acknowledged_at,
      r.subject_key AS replacement_subject,r.successor_security_version,r.successor_policy_version,
      r.successor_expires_at,
      r.ceremony_id AS replacement_id,r.predecessor_session_id,r.completion_expires_at AS replacement_expiry
      FROM spoonbill_browser_completion c JOIN spoonbill_browser_session s
      ON s.realm = c.realm AND s.namespace = c.namespace AND s.token_hash = c.token_hash
      LEFT JOIN spoonbill_browser_replacement r ON r.realm=s.realm AND r.namespace=s.namespace
        AND r.binding_hash=s.binding_hash AND r.generation=s.origin_generation AND r.successor_session_id=s.host_session_id
      WHERE c.realm = ? AND c.namespace = ? AND s.token_hash = ?"""
    ) { query =>
      scope(query); query.setBytes(3, hash.bytes)
      Using.resource(query.executeQuery()) { result =>
        if (!result.next()) None
        else {
          def digest(column: String): Sha256Digest = Sha256Digest
            .fromBytes(result.getBytes(column))
            .fold(_ => throw new JdbcAuthException(OperationError.StorageFailure), identity)
          val prepared = PreparedBrowserSession(
            result.getObject("completion_id", classOf[UUID]),
            result.getObject("host_completion_id", classOf[UUID]),
            result.getObject("host_session_id", classOf[UUID]),
            digest("binding_hash"),
            digest("token_hash"),
            result.getLong("origin_generation"),
            result.getTimestamp("session_expiry").toInstant,
            result.getTimestamp("completion_expiry").toInstant
          )
          Some(
            Row(
              prepared,
              Option(result.getObject("active_generation", classOf[java.lang.Long])).map(_.longValue),
              result.getBoolean("revoked"),
              Option(result.getTimestamp("acknowledged_at")).isDefined,
              Option(result.getObject("replacement_id", classOf[UUID])).map(id =>
                ReplacementActivation(
                  CeremonyId(id),
                  result.getObject("predecessor_session_id", classOf[UUID]),
                  HostPrincipalStamp(
                    result.getString("replacement_subject"),
                    result.getLong("successor_security_version"),
                    result.getLong("successor_policy_version"),
                    Instant.parse(result.getString("successor_expires_at"))
                  ),
                  result.getTimestamp("replacement_expiry").toInstant
                )
              )
            )
          )
        }
      }
    }

  private def statement[A](connection: Connection, sql: String)(run: PreparedStatement => A): A =
    Using.resource(connection.prepareStatement(sql))(run)

  private val schema = Vector(
    """CREATE TABLE IF NOT EXISTS spoonbill_browser_slot (
      realm VARCHAR(96) NOT NULL, namespace VARCHAR(96) NOT NULL,
      binding_hash BYTEA NOT NULL CHECK (octet_length(binding_hash) = 32),
      generation BIGINT NOT NULL CHECK (generation >= 0), current_session_id UUID,
      PRIMARY KEY (realm, namespace, binding_hash))""",
    """CREATE TABLE IF NOT EXISTS spoonbill_browser_session (
      realm VARCHAR(96) NOT NULL, namespace VARCHAR(96) NOT NULL,
      token_hash BYTEA NOT NULL CHECK (octet_length(token_hash) = 32), host_session_id UUID NOT NULL,
      binding_hash BYTEA NOT NULL, origin_generation BIGINT NOT NULL CHECK (origin_generation >= 0),
      active_generation BIGINT CHECK (active_generation > origin_generation),
      expires_at TIMESTAMP WITH TIME ZONE NOT NULL, revoked BOOLEAN NOT NULL DEFAULT FALSE,
      PRIMARY KEY (realm, namespace, token_hash), CONSTRAINT spoonbill_browser_session_realm_namespace_host_session_id_key UNIQUE (realm, namespace, host_session_id),
      CONSTRAINT spoonbill_browser_session_realm_namespace_binding_hash_fkey FOREIGN KEY (realm, namespace, binding_hash) REFERENCES spoonbill_browser_slot (realm, namespace, binding_hash))""",
    """CREATE TABLE IF NOT EXISTS spoonbill_browser_completion (
      realm VARCHAR(96) NOT NULL, namespace VARCHAR(96) NOT NULL,
      completion_id UUID NOT NULL, host_completion_id UUID NOT NULL, token_hash BYTEA NOT NULL,
      expires_at TIMESTAMP WITH TIME ZONE NOT NULL, acknowledged_at TIMESTAMP WITH TIME ZONE,
      PRIMARY KEY (realm, namespace, completion_id), CONSTRAINT spoonbill_browser_completion_realm_namespace_token_hash_key UNIQUE (realm, namespace, token_hash),
      CONSTRAINT spoonbill_browser_completion_realm_namespace_token_hash_fkey FOREIGN KEY (realm, namespace, token_hash) REFERENCES spoonbill_browser_session (realm, namespace, token_hash))""",
    """CREATE TABLE IF NOT EXISTS spoonbill_browser_view (
      realm VARCHAR(96) NOT NULL, namespace VARCHAR(96) NOT NULL, view_id VARCHAR(192) NOT NULL,
      binding_hash BYTEA NOT NULL, owner_id UUID, epoch BIGINT NOT NULL CHECK (epoch > 0),
      PRIMARY KEY (realm, namespace, view_id),
      CONSTRAINT spoonbill_browser_view_realm_namespace_binding_hash_fkey FOREIGN KEY (realm, namespace, binding_hash) REFERENCES spoonbill_browser_slot (realm, namespace, binding_hash))""",
    """CREATE INDEX IF NOT EXISTS spoonbill_browser_view_active_binding
      ON spoonbill_browser_view (realm, namespace, binding_hash) WHERE owner_id IS NOT NULL""",
    """ALTER TABLE spoonbill_browser_view ADD COLUMN IF NOT EXISTS snapshot_revision
      BIGINT NOT NULL DEFAULT 0 CHECK (snapshot_revision >= 0)""",
    """CREATE TABLE IF NOT EXISTS spoonbill_view_snapshot (
      realm VARCHAR(96) NOT NULL, namespace VARCHAR(96) NOT NULL, view_id VARCHAR(192) NOT NULL,
      revision BIGINT NOT NULL CHECK (revision > 0), subject_key VARCHAR(256) NOT NULL, scope_key VARCHAR(256) NOT NULL,
      session_id UUID NOT NULL, security_generation BIGINT NOT NULL CHECK (security_generation >= 0),
      slot_generation BIGINT NOT NULL CHECK (slot_generation >= 0), schema_id VARCHAR(96) NOT NULL,
      schema_version INTEGER NOT NULL CHECK (schema_version > 0), payload BYTEA NOT NULL,
      CONSTRAINT spoonbill_view_snapshot_realm_namespace_view_id_fkey FOREIGN KEY (realm, namespace, view_id) REFERENCES spoonbill_browser_view (realm, namespace, view_id),
      PRIMARY KEY (realm, namespace, view_id))""",
    """CREATE TABLE IF NOT EXISTS spoonbill_browser_replacement (
      realm VARCHAR(96) NOT NULL, namespace VARCHAR(96) NOT NULL, ceremony_id UUID NOT NULL,
      binding_hash BYTEA NOT NULL CHECK(octet_length(binding_hash)=32), generation BIGINT NOT NULL CHECK(generation>=0),
      predecessor_session_id UUID NOT NULL, predecessor_token_hash BYTEA NOT NULL CHECK(octet_length(predecessor_token_hash)=32),
      subject_key VARCHAR(256) NOT NULL, security_version BIGINT NOT NULL, policy_version BIGINT NOT NULL,
      predecessor_expires_at VARCHAR(64) NOT NULL,
      view_id VARCHAR(192) NOT NULL, owner_id UUID NOT NULL, owner_epoch BIGINT NOT NULL, connection_id UUID NOT NULL,
      successor_session_id UUID, successor_security_version BIGINT, successor_policy_version BIGINT,
      successor_expires_at VARCHAR(64), completion_expires_at TIMESTAMP WITH TIME ZONE,
      PRIMARY KEY(realm,namespace,ceremony_id))""",
    """CREATE UNIQUE INDEX IF NOT EXISTS spoonbill_browser_replacement_reservation
      ON spoonbill_browser_replacement(realm,namespace,binding_hash,generation) WHERE successor_session_id IS NOT NULL""",
    """CREATE INDEX IF NOT EXISTS spoonbill_browser_replacement_successor
      ON spoonbill_browser_replacement(realm,namespace,successor_session_id) WHERE successor_session_id IS NOT NULL"""
  )
}
