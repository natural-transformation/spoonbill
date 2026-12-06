package spoonbill.security.jdbc

import java.sql.{Connection, PreparedStatement, ResultSet, SQLException, Timestamp}
import java.time.Instant
import java.util.UUID
import scala.util.Using
import spoonbill.core.auth.{BrowserAuthorityStamp, BrowserCeremonyPhase, BrowserCeremonyRecord, BrowserChallenge, BrowserReplacementAttempt, BrowserReplacementPredecessor, BrowserReplacementReservation, BrowserReplacementSuccessor, BrowserSlot, CeremonyId, HostPrincipalStamp}
import spoonbill.auth.*
import spoonbill.effect.Effect
import spoonbill.core.security.Identifiers.ViewOwnerId
import spoonbill.core.security.Versions.ViewOwnershipEpoch
import spoonbill.core.security.{ViewFence, ViewKey}
import spoonbill.security.transaction.*
import spoonbill.server.BrowserSessionToken

/** Ceremony and replacement row access below delivery and both operation coordinators. */
private[jdbc] final class JdbcCeremonyStore[F[_], P](context: JdbcBrowserContext[F, P], authority: JdbcBrowserViewAuthority[F, P])(using F: Effect[F]) {
  import context.*
  import authority.*
  val sessionPreparation = new JdbcCeremonyStore.SessionPreparation(sessions)

  def issueCredential(connection: Connection, prepared: HostSessionPrepared, record: BrowserCeremonyRecord): BrowserSessionToken = {
    // Never accept an already exposed browser cookie as a new host secret.
    val exposed = sql(connection,
      "SELECT 1 FROM spoonbill_browser_session WHERE realm=? AND namespace=? AND token_hash=?") { query =>
      scope(query); query.setBytes(3, digest(prepared.credential).bytes)
      Using.resource(query.executeQuery())(_.next())
    }
    if (exposed) reject()
    val key = retention.credentialKey(connection)
    try BrowserIssuance.credential(key, prepared.credential, scope, record.bindingKey, record.completionId)
    finally java.util.Arrays.fill(key, 0.toByte)
  }

  def readCeremony(connection: Connection, id: CeremonyId): BrowserCeremonyRecord =
    sql(
      connection,
      """SELECT completion_id,binding_hash,generation,purpose,expires_at,phase,subject_key,credential_version,policy_version,challenge_reference
      FROM spoonbill_auth_ceremony WHERE realm=? AND namespace=? AND id=? FOR UPDATE"""
    ) { query =>
      scope(query); query.setObject(3, id.value)
      Using.resource(query.executeQuery()) { rows =>
        if (!rows.next()) reject(OperationError.NotPrepared)
        val challenge = storedChallenge(rows)
        BrowserCeremonyRecord
          .reconstitute(
            id,
            rows.getObject(1, classOf[UUID]),
            storedBinding(rows.getBytes(2)),
            rows.getLong(3),
            rows.getString(4),
            rows.getTimestamp(5).toInstant,
            challenge,
            BrowserCeremonyPhase.valueOf(rows.getString(6))
          )
          .getOrElse(reject(OperationError.StorageFailure))
      }
    }
  /**
   * The four challenge columns of a ceremony row, read together. The provider
   * writes no challenge in two forms: the insert leaves every column NULL, and
   * a save writes NULL subject and reference with zero versions. A challenge
   * has all four columns, and a NULL version is not version zero. Any other
   * row, or a challenge that the model refuses, is a storage failure.
   */
  def storedChallenge(rows: ResultSet): Option[BrowserChallenge] = {
    val subject    = Option(rows.getString(7))
    val credential = Option(rows.getLong(8)).filterNot(_ => rows.wasNull())
    val policy     = Option(rows.getLong(9)).filterNot(_ => rows.wasNull())
    val reference  = Option(rows.getString(10))
    (subject, credential, policy, reference) match {
      case (None, None, None, None) | (None, Some(0L), Some(0L), None) => None
      case (Some(name), Some(credentialVersion), Some(policyVersion), Some(proof)) =>
        Some(
          BrowserChallenge
            .reconstitute(name, credentialVersion, policyVersion, proof)
            .getOrElse(reject(OperationError.StorageFailure))
        )
      case _ => reject(OperationError.StorageFailure)
    }
  }
  def save(connection: Connection, value: BrowserCeremonyRecord): Unit =
    sql(
      connection,
      """UPDATE spoonbill_auth_ceremony SET phase=?,subject_key=?,credential_version=?,policy_version=?,challenge_reference=?
      WHERE realm=? AND namespace=? AND id=?"""
    ) { query =>
      query.setString(1, value.phase.toString)
      query.setString(2, value.challenge.map(_.subject).orNull)
      query.setLong(3, value.challenge.fold(0L)(_.credentialVersion));
      query.setLong(4, value.challenge.fold(0L)(_.policyVersion))
      query.setString(5, value.challenge.map(_.reference).orNull)
      query.setString(6, realm); query.setString(7, namespace); query.setObject(8, value.id.value)
      if (query.executeUpdate() != 1) reject(OperationError.NotPrepared)
    }
  def validate(record: BrowserCeremonyRecord, view: BrowserView[P], purpose: String): Unit =
    pureRequired(record.validate(digest(view.identity.binding), view.identity.generation, purpose, now()))
  def capability(view: BrowserView[P], record: BrowserCeremonyRecord): BrowserCeremony =
    issuer.ceremony(view, record.id, record.purpose, record.expiresAt, record.challenge)
  def ceremonyView(value: BrowserCeremony): BrowserView[P] = {
    if (!issuer.owns(value)) reject(OperationError.ForeignPermit)
    value.view.asInstanceOf[BrowserView[P]]
  }

  // Captured host-stamp expiries are lossless ISO Instant text in the linkage
  // table. PostgreSQL timestamp rounding must not change identity equality;
  // operational session/completion deadlines retain their timestamp columns.
  case class Replacement(
    id: CeremonyId,
    binding: JdbcBindingDigest,
    generation: Long,
    predecessor: UUID,
    credential: JdbcTokenDigest,
    principal: HostPrincipalStamp,
    view: ViewKey,
    owner: UUID,
    epoch: Long,
    connection: UUID,
    successor: Option[UUID],
    successorPrincipal: Option[HostPrincipalStamp],
    deadline: Option[Instant]
  ) {
    // The reader checked the epoch, so it is a fence's.
    def fence: ViewFence = ViewFence(view, ViewOwnerId.fromUuid(owner), ViewOwnershipEpoch.fromLong(epoch).toOption.get)
    def authority: BrowserAuthorityStamp =
      BrowserAuthorityStamp(binding, generation, Some(predecessor), Some(principal))
    def captured: BrowserReplacementPredecessor = BrowserReplacementPredecessor(scope, authority, credential, fence)
  }

  val replacementColumns =
    """binding_hash,generation,predecessor_session_id,predecessor_token_hash,subject_key,security_version,
      policy_version,predecessor_expires_at,view_id,owner_id,owner_epoch,connection_id,successor_session_id,
      successor_security_version,successor_policy_version,successor_expires_at,completion_expires_at"""

  def replacementRow(rows: ResultSet, id: CeremonyId): Replacement = {
    val successor = Option(rows.getObject(13, classOf[UUID]))
    Replacement(
      id,
      storedBinding(rows.getBytes(1)),
      rows.getLong(2),
      rows.getObject(3, classOf[UUID]),
      storedToken(rows.getBytes(4)),
      JdbcBrowserContext.storedStamp(
        rows.getString(5),
        rows.getObject(6, classOf[java.lang.Long]),
        rows.getObject(7, classOf[java.lang.Long]),
        rows.getString(8)
      ).getOrElse(reject(OperationError.StorageFailure)),
      // Every path reads the row here, so a view id that is no key, or an
      // owner epoch below 1, which no fence has, fails the same on all.
      ViewKey.parse(rows.getString(9)).getOrElse(reject(OperationError.StorageFailure)),
      rows.getObject(10, classOf[UUID]),
      Some(rows.getLong(11)).filter(_ >= 1).getOrElse(reject(OperationError.StorageFailure)),
      rows.getObject(12, classOf[UUID]),
      successor,
      successor.map(_ =>
        JdbcBrowserContext.storedStamp(
          rows.getString(5),
          rows.getObject(14, classOf[java.lang.Long]),
          rows.getObject(15, classOf[java.lang.Long]),
          rows.getString(16)
        ).getOrElse(reject(OperationError.StorageFailure))
      ),
      Option(rows.getTimestamp(17)).map(_.toInstant)
    )
  }

  def replacement(connection: Connection, id: CeremonyId): Option[Replacement] = sql(
    connection,
    s"""SELECT $replacementColumns
      FROM spoonbill_browser_replacement WHERE realm=? AND namespace=? AND ceremony_id=?"""
  ) { query =>
    scope(query); query.setObject(3, id.value)
    Using.resource(query.executeQuery()) { rows =>
      Option.when(rows.next())(replacementRow(rows, id))
    }
  }
  def requireOrdinary(connection: Connection, id: CeremonyId): Unit =
    if (replacement(connection, id).nonEmpty) reject()
  def requiredReplacement(connection: Connection, id: CeremonyId): Replacement =
    replacement(connection, id).getOrElse(reject())
  def replacementView(ceremony: BrowserReplacementCeremony): BrowserView[P] = {
    if (!issuer.owns(ceremony)) reject(OperationError.ForeignPermit)
    ceremony.view.asInstanceOf[BrowserView[P]]
  }
  def matchReplacement(value: Replacement, view: BrowserView[P]): Unit =
    if (
      !issuer.owns(view) || value.authority != view.identity.authorityStamp ||
      !view.identity.token.map(digest).contains(value.credential) || value.view != view.qsid.viewKey ||
      value.owner != view.ownerId || value.epoch != view.epoch || value.connection.toString != view.connectionId.toString
    ) reject()
  def replacementStructure(connection: Connection, value: Replacement, checkOwner: Boolean): BrowserSlot = {
    val current = sessions.slot(connection, value.binding).getOrElse(reject())
    if (!current.holds(value.generation, Some(value.predecessor))) reject()
    if (checkOwner) {
      sql(
        connection,
        """SELECT binding_hash,owner_id,epoch FROM spoonbill_browser_view
      WHERE realm=? AND namespace=? AND view_id=? FOR UPDATE"""
      ) { query =>
        scope(query); query.setString(3, value.view.value)
        Using.resource(query.executeQuery()) { rows =>
          if (
            !rows.next() || storedBinding(rows.getBytes(1)) != value.binding ||
            rows.getObject(2, classOf[UUID]) != value.owner ||
            rows.getLong(3) != value.epoch
          ) reject()
        }
      }
      // Same authoritative renewal as ordinary output, sampled after row locks.
      renewOwnerLease(connection, value.view.value, value.owner, value.epoch)
    }
    current
  }

  /** Before host work, inspect the lease without reversing host -> slot -> view lock order. */
  def requireReplacementOwnerLease(connection: Connection, value: Replacement): Unit = sql(connection,
    """SELECT binding_hash,owner_id,epoch,last_seen FROM spoonbill_browser_view
    WHERE realm=? AND namespace=? AND view_id=?""") { query =>
    scope(query); query.setString(3, value.view.value)
    Using.resource(query.executeQuery()) { rows =>
      if (!rows.next() || storedBinding(rows.getBytes(1)) != value.binding ||
        rows.getObject(2, classOf[UUID]) != value.owner || rows.getLong(3) != value.epoch) reject()
      if (!now().isBefore(rows.getTimestamp(4).toInstant.plusSeconds(limits.retention.idleViewSeconds)))
        reject(OperationError.Expired)
    }
  }

  def replacementRequestRecord(
    connection: Connection,
    request: BrowserReplacementRequest
  ): (BrowserCeremonyRecord, Replacement) = {
    val id = request.ceremonyId.getOrElse(
      sql(
        connection,
        """SELECT r.ceremony_id FROM spoonbill_browser_replacement r
      JOIN spoonbill_browser_slot s ON s.realm=r.realm AND s.namespace=r.namespace AND s.binding_hash=r.binding_hash
      WHERE r.realm=? AND r.namespace=? AND r.binding_hash=? AND r.successor_session_id IS NOT NULL AND
      ((r.generation=s.generation AND r.predecessor_session_id=s.current_session_id) OR
       (s.generation>0 AND r.generation=s.generation-1 AND r.successor_session_id=s.current_session_id
         AND EXISTS (SELECT 1 FROM spoonbill_browser_session b
         WHERE b.realm=r.realm AND b.namespace=r.namespace AND b.host_session_id=r.successor_session_id
         AND NOT b.revoked AND b.active_generation=s.generation AND b.token_hash=?)))"""
      ) { query =>
        scope(query); query.setBytes(3, digest(request.binding).bytes)
        query.setBytes(4, request.token.map(token => digest(token).bytes).orNull)
        Using.resource(query.executeQuery()) { rows =>
          if (!rows.next()) reject(OperationError.NotPrepared)
          val found = storedCeremonyId(rows.getObject(1, classOf[UUID]))
          if (rows.next()) reject()
          found
        }
      }
    )
    val record = readCeremony(connection, id)
    // Read only credential membership before any host or slot locks. The
    // session's mutable authority is still read afresh under the slot lock.
    // This recovery-only projection leaves ordinary linkage lookups unchanged.
    val (captured, successorCredential) = sql(
      connection,
      s"""SELECT $replacementColumns,
        (SELECT s.token_hash FROM spoonbill_browser_session s
          WHERE s.realm=r.realm AND s.namespace=r.namespace AND s.host_session_id=r.successor_session_id)
        FROM spoonbill_browser_replacement r WHERE r.realm=? AND r.namespace=? AND r.ceremony_id=?"""
    ) { query =>
      scope(query); query.setObject(3, id.value)
      Using.resource(query.executeQuery()) { rows =>
        if (!rows.next()) reject(OperationError.NotPrepared)
        (replacementRow(rows, id), Option(rows.getBytes(18)).map(storedToken))
      }
    }
    if (captured.binding != digest(request.binding)) reject()
    if (request.token.map(digest).exists(hash => hash != captured.credential && !successorCredential.contains(hash)))
      reject()
    (record, captured)
  }

  case class ReplacementSession(
    credential: JdbcTokenDigest,
    binding: JdbcBindingDigest,
    originGeneration: Long,
    activeGeneration: Option[Long],
    revoked: Boolean,
    expiresAt: Instant,
    material: Option[(Int, Instant)]
  )

  def replacementSession(
    connection: Connection,
    successor: UUID,
    completion: UUID
  ): ReplacementSession =
    sql(
      connection,
      """SELECT s.token_hash,s.binding_hash,s.origin_generation,s.active_generation,s.revoked,s.expires_at,
          m.deliveries,m.expires_at
        FROM spoonbill_browser_session s LEFT JOIN spoonbill_auth_material m
          ON m.realm=s.realm AND m.namespace=s.namespace AND m.completion_id=? AND s.active_generation IS NULL
        WHERE s.realm=? AND s.namespace=? AND s.host_session_id=?"""
    ) { query =>
      query.setObject(1, completion); query.setString(2, realm); query.setString(3, namespace)
      query.setObject(4, successor)
      Using.resource(query.executeQuery()) { rows =>
        if (!rows.next()) reject()
        ReplacementSession(
          storedToken(rows.getBytes(1)),
          storedBinding(rows.getBytes(2)),
          rows.getLong(3),
          Option(rows.getObject(4, classOf[java.lang.Long])).map(_.longValue),
          rows.getBoolean(5),
          rows.getTimestamp(6).toInstant,
          Option(rows.getTimestamp(8)).map(expiry => (rows.getInt(7), expiry.toInstant))
        )
      }
    }

  case class ReplacementRecovery(recovery: BrowserReplacementRecovery, pending: Boolean)

  def replacementRecoveryIn(
    connection: Connection,
    request: BrowserReplacementRequest,
    reconcile: Boolean
  ): ReplacementRecovery = {
    val (record, captured) = replacementRequestRecord(connection, request)
    val supplied           = request.token.map(digest)
    if (record.phase != BrowserCeremonyPhase.Committed) {
      // Negative recovery is still bound to the captured slot generation and
      // predecessor. Logout cannot authorize a stale request to reconcile it.
      // No host authorization or physical-owner grant is needed for this fence.
      replacementStructure(connection, captured, checkOwner = false)
      if (reconcile) save(connection, record.reconciled)
      ReplacementRecovery(BrowserReplacementRecovery.NotCommitted, false)
    } else {
      val successor = captured.successor.getOrElse(reject())
      host.resolve(connection, successor, now()) // Acquire host locks before the slot.
      val current = sessions.slot(connection, captured.binding).getOrElse(reject())
      // Direct session-adapter activation/revocation also owns the slot lock.
      // Observe its winner after that lock, rather than retaining a stale row.
      val row       = replacementSession(connection, successor, record.completionId)
      val principal = host.resolve(connection, successor, now())
      val time      = now()
      val reservation = BrowserReplacementReservation.reconstitute(
        BrowserReplacementAttempt(record, captured.captured),
        BrowserReplacementSuccessor(
          successor,
          row.credential,
          captured.successorPrincipal.getOrElse(reject(OperationError.StorageFailure)),
          row.expiresAt
        ),
        captured.deadline.getOrElse(reject(OperationError.StorageFailure))
      ).getOrElse(reject(OperationError.StorageFailure))
      // The core compares captured facts and deadlines. Only the provider can
      // verify that this session has not been revoked or activated elsewhere.
      // The slot reads the pending ceremony id from the committed linkage at
      // its generation, independently of the recovery request's ceremony id.
      // A later reservation revokes this successor, excluding active recovery.
      val pending = row.activeGeneration.isEmpty && current.holds(captured.generation, Some(captured.predecessor)) &&
        current.replacement.contains(captured.id)
      val active = row.activeGeneration.contains(current.generation) && current.current.contains(successor)
      val currentSuccessor = principal.filter(_ =>
        !row.revoked && row.binding == captured.binding && row.originGeneration == captured.generation &&
          (pending || active)
      ).map(_.stamp)
      val available = pureRequired(reservation.recover(
        scope,
        digest(request.binding),
        current,
        currentSuccessor,
        supplied,
        row.material.exists { case (_, expiry) => time.isBefore(expiry) },
        row.material.fold(0) { case (deliveries, _) => limits.maxDeliveries - deliveries },
        time
      ))
      val (recovery, stillPending) = BrowserReplacementRecovery.fromAvailability(available, issuer.replacementDelivery(request, record.completionId))
      ReplacementRecovery(recovery, stillPending)
    }
  }

  val slotRetiresMaterial =
    """b.realm=s.realm AND b.namespace=s.namespace AND b.binding_hash=s.binding_hash
      AND (m.expires_at<=? OR c.expires_at<=? OR s.expires_at<=? OR s.revoked
        OR c.acknowledged_at IS NOT NULL OR b.generation<>s.origin_generation)"""

  def bindRetirementCutoff(query: PreparedStatement, cutoff: Instant): Unit = {
    scope(query)
    val timestamp = Timestamp.from(cutoff)
    (3 to 5).foreach(index => query.setTimestamp(index, timestamp))
  }

  def retire(connection: Connection, time: Instant): Unit = sql(
    connection,
    s"""DELETE FROM spoonbill_auth_material m
      USING spoonbill_browser_completion c,spoonbill_browser_session s,spoonbill_browser_slot b
      WHERE m.realm=? AND m.namespace=? AND c.realm=m.realm AND c.namespace=m.namespace AND c.completion_id=m.completion_id
      AND s.realm=c.realm AND s.namespace=c.namespace AND s.token_hash=c.token_hash
      AND $slotRetiresMaterial"""
  ) { query =>
    bindRetirementCutoff(query, time)
    query.executeUpdate()
    ()
  }

  def retireMaintenanceMaterial(connection: Connection, cutoff: Instant): Unit = {
    val candidates = sql(
      connection,
      s"""SELECT m.completion_id,s.host_session_id FROM spoonbill_auth_material m
      JOIN spoonbill_browser_completion c ON c.realm=m.realm AND c.namespace=m.namespace AND c.completion_id=m.completion_id
      JOIN spoonbill_browser_session s ON s.realm=c.realm AND s.namespace=c.namespace AND s.token_hash=c.token_hash
      WHERE m.realm=? AND m.namespace=?
        AND NOT EXISTS (SELECT 1 FROM spoonbill_browser_slot b WHERE $slotRetiresMaterial)"""
    ) { query =>
      bindRetirementCutoff(query, cutoff)
      Using.resource(query.executeQuery()) { rows =>
        val result = Vector.newBuilder[(UUID, UUID)]
        while (rows.next()) result += rows.getObject(1, classOf[UUID]) -> rows.getObject(2, classOf[UUID])
        result.result()
      }
    }
    // A host lookup may wait on an independent transaction. Finish every lookup before locking material.
    val denied = candidates.filter { case (_, session) =>
      val principal = host.resolve(connection, session, now())
      val time      = now()
      !principal.exists(value => time.isBefore(value.expiresAt))
    }
    retire(connection, cutoff)
    denied.foreach { case (attempt, _) =>
      sql(connection, "DELETE FROM spoonbill_auth_material WHERE realm=? AND namespace=? AND completion_id=?") { query =>
        scope(query); query.setObject(3, attempt); query.executeUpdate()
      }
    }
  }

}

private[jdbc] object JdbcCeremonyStore {
  final class SessionPreparation(val rows: JdbcBrowserContext.SessionRows) {
    import rows.*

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

    def checkPreparationExpiry(prepared: PreparedBrowserSession): Unit = {
      val now = clock()
      if (
        !now.isBefore(prepared.sessionExpiresAt) || !now.isBefore(prepared.completionExpiresAt) ||
        prepared.completionExpiresAt.isAfter(prepared.sessionExpiresAt)
      )
        throw new JdbcAuthException(OperationError.Expired)
    }

    def insertNewPreparation(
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
  }
}
