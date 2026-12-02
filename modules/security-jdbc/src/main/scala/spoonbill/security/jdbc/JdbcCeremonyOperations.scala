package spoonbill.security.jdbc

import java.sql.{Connection, Timestamp}
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import scala.util.Using
import spoonbill.core.auth.{BrowserCeremonyPhase, BrowserCeremonyRecord, BrowserChallenge, BrowserContinuation, BrowserOwnership, CeremonyId}
import spoonbill.auth.*
import spoonbill.effect.Effect
import spoonbill.security.transaction.*

/** Ordinary authentication orchestration over admitted transactions and ceremony rows. */
private[jdbc] final class JdbcCeremonyOperations[F[_], P, Tx](context: JdbcBrowserContext[F, P], execution: JdbcBrowserExecution[F, P], authority: JdbcBrowserViewAuthority[F, P], store: JdbcCeremonyStore[F, P], delivery: JdbcBrowserDelivery[F, P], hostTransaction: JdbcBrowserHostTransaction[Tx])(using F: Effect[F]) {
  import context.*
  import execution.*
  import authority.*
  import store.*
  import delivery.*
  private def withHostTransaction[A](connection: Connection)(body: Tx => A): A = hostTransaction(connection)(body)

  def begin(view: BrowserView[P], purpose: String): F[Either[BrowserFailure, BrowserCeremony]] = admission(
    beginIn(_, view, purpose)
  )

  def beginIn(connection: Connection, view: BrowserView[P], purpose: String): BrowserCeremony = {
    if (purpose.isEmpty || purpose.length > 96) reject()
    reap(connection)
    current(connection, view)
    if (count(connection, "spoonbill_auth_ceremony") >= limits.retainedCeremonies)
      reject(OperationError.CapacityExceeded)
    val perBinding =
      sql(connection, "SELECT count(*) FROM spoonbill_auth_ceremony WHERE realm=? AND namespace=? AND binding_hash=?") {
        query =>
          scope(query); query.setBytes(3, digest(view.identity.binding).bytes)
          Using.resource(query.executeQuery()) { rows =>
            rows.next(); rows.getLong(1)
          }
      }
    if (perBinding >= limits.ceremoniesPerBinding) reject(OperationError.CapacityExceeded)
    val record = BrowserCeremonyRecord.begin(
      CeremonyId(retention.identifier(connection)),
      retention.identifier(connection),
      digest(view.identity.binding),
      view.identity.generation,
      purpose,
      now().plusSeconds(limits.ceremonySeconds).truncatedTo(ChronoUnit.MICROS)
    )
    sql(
      connection,
      """INSERT INTO spoonbill_auth_ceremony(realm,namespace,id,completion_id,binding_hash,generation,purpose,expires_at,phase)
      VALUES (?,?,?,?,?,?,?,?,'Begun')"""
    ) { query =>
      scope(query); query.setObject(3, record.id.value); query.setObject(4, record.completionId);
      query.setBytes(5, record.bindingKey.bytes)
      query.setLong(6, record.generation); query.setString(7, record.purpose);
      query.setTimestamp(8, Timestamp.from(record.expiresAt)); query.executeUpdate()
    }
    capability(view, record)
  }
  def bindChallenge(
    ceremony: BrowserCeremony,
    challenge: BrowserChallenge
  ): F[Either[BrowserFailure, BrowserCeremony]] = run { connection =>
    val view   = ceremonyView(ceremony)
    val record = readCeremony(connection, ceremony.id)
    requireOrdinary(connection, record.id)
    current(connection, view); validate(record, view, ceremony.purpose)
    val next = pureRequired(record.bind(challenge))
    save(connection, next); capability(view, next)
  }
  def resume(view: BrowserView[P], id: CeremonyId, purpose: String): F[Either[BrowserFailure, BrowserCeremony]] = run {
    connection =>
      val record = readCeremony(connection, id)
      requireOrdinary(connection, id)
      current(connection, view); validate(record, view, purpose)
      if (record.phase != BrowserCeremonyPhase.Begun && record.phase != BrowserCeremonyPhase.Challenged)
        reject(OperationError.PermitUsed)
      capability(view, record)
  }

  def pending(view: BrowserView[P]): F[Either[BrowserFailure, Option[BrowserContinuation]]] =
    readRun(ownership == BrowserOwnership.ExclusiveScope) { (connection, _) =>
      if (!issuer.owns(view)) reject(OperationError.ForeignPermit)
      val time = now()
      val candidate = sql(
        connection,
        """SELECT c.id FROM spoonbill_auth_ceremony c
        WHERE c.realm=? AND c.namespace=? AND c.binding_hash=? AND c.generation=? AND c.expires_at>?
        AND NOT EXISTS (SELECT 1 FROM spoonbill_browser_replacement r WHERE r.realm=c.realm AND r.namespace=c.namespace AND r.ceremony_id=c.id)
        AND (c.phase IN ('Challenged','Admitted') OR (c.phase='Committed' AND EXISTS (
          SELECT 1 FROM spoonbill_auth_material m WHERE m.realm=c.realm AND m.namespace=c.namespace
            AND m.completion_id=c.completion_id AND m.expires_at>? AND m.deliveries<?)))
        ORDER BY c.expires_at DESC,c.id DESC LIMIT 1"""
      ) { query =>
        scope(query); query.setBytes(3, digest(view.identity.binding).bytes); query.setLong(4, view.identity.generation)
        query.setTimestamp(5, Timestamp.from(time)); query.setTimestamp(6, Timestamp.from(time));
        query.setInt(7, limits.maxDeliveries)
        Using.resource(query.executeQuery()) { rows =>
          if (rows.next()) Some(CeremonyId(rows.getObject(1, classOf[UUID]))) else None
        }
      }
      val record = candidate.map(readCeremony(connection, _))
      current(connection, view)
      record.map { value =>
        validate(value, view, value.purpose)
        BrowserContinuation(
          value.id,
          value.purpose,
          value.challenge,
          value.phase == BrowserCeremonyPhase.Admitted || value.phase == BrowserCeremonyPhase.Committed,
          value.expiresAt
        )
      }
    }

  val preparation = new BrowserPreparation[F, Direct, Connection, P](
    issuer,
    new TransactionExecutor[F, Direct, Connection] {
      val program                                                              = runner.program
      val scopePolicy                                                          = runner.scopePolicy
      def transact[A](body: Connection => A): F[Either[TransactionFailure, A]] = transaction(body)
    },
    ceremony =>
      transaction { connection =>
        val view   = ceremonyView(ceremony)
        val record = readCeremony(connection, ceremony.id)
        requireOrdinary(connection, record.id)
        current(connection, view); validate(record, view, ceremony.purpose)
        if (record.challenge != ceremony.challenge || record.expiresAt != ceremony.expiresAt) reject()
        save(connection, pureRequired(record.admit))
      }
  )

  def prepare(
    ceremony: BrowserCeremony
  )(consume: Tx => HostSessionPrepared): F[Either[TransactionFailure, CommittedAuthentication]] = owned() {
    preparation.prepare(ceremony) { connection =>
      val view   = ceremonyView(ceremony)
      val record = readCeremony(connection, ceremony.id)
      requireOrdinary(connection, record.id)
      validate(record, view, ceremony.purpose)
      if (record.phase != BrowserCeremonyPhase.Admitted || record.challenge != ceremony.challenge || record.expiresAt != ceremony.expiresAt)
        reject(OperationError.PermitUsed)
      // Proof/host-session work precedes framework slot/view locks. The
      // exact physical owner is rechecked before committing all writes.
      val prepared  = withHostTransaction(connection)(consume)
      val principal = host.resolve(connection, prepared.sessionId, now()).getOrElse(reject())
      if (
        record.challenge
          .exists(value => value.subject != principal.subject || value.policyVersion != principal.policyVersion)
      ) reject()
      current(connection, view)
      val time          = now()
      val sessionExpiry = prepared.expiresAt.truncatedTo(ChronoUnit.MICROS)
      if (!time.isBefore(sessionExpiry) || sessionExpiry.isAfter(principal.expiresAt)) reject(OperationError.Expired)
      if (sessionExpiry.isAfter(time.plusSeconds(limits.retention.maxSessionSeconds))) reject(OperationError.Expired)
      val credential = issueCredential(connection, prepared, record)
      validate(record, view, ceremony.purpose)
      retire(connection, time)
      if (count(connection, "spoonbill_auth_material") >= limits.deliveryMaterials)
        reject(OperationError.CapacityExceeded)
      val deadline = Vector(record.expiresAt, sessionExpiry, time.plusSeconds(limits.deliverySeconds)).min
        .truncatedTo(ChronoUnit.MICROS)
      sessionPreparation.prepareNew(
        connection,
        PreparedBrowserSession(
          record.completionId,
          prepared.completionId,
          prepared.sessionId,
          digest(view.identity.binding),
          digest(credential),
          record.generation,
          sessionExpiry,
          deadline
        )
      )
      val ciphertext = delivery.seal(record.completionId, record.bindingKey, credential)
      sql(
        connection,
        "INSERT INTO spoonbill_auth_material(realm,namespace,completion_id,payload,deliveries,expires_at) VALUES (?,?,?,?,0,?)"
      ) { query =>
        scope(query); query.setObject(3, record.completionId); query.setBytes(4, ciphertext);
        query.setTimestamp(5, Timestamp.from(deadline)); query.executeUpdate()
      }
      validate(record, view, ceremony.purpose)
      save(connection, pureRequired(record.committed))
      record.completionId
    }
  }

  private case class PreparedDelivery(sessionId: UUID, deadlines: Vector[Instant], deliveries: Int)

  def recover(view: BrowserView[P], id: CeremonyId): F[Either[BrowserFailure, BrowserRecovery]] = run { connection =>
    val record = readCeremony(connection, id)
    requireOrdinary(connection, id)
    if (record.phase == BrowserCeremonyPhase.Committed) {
      val prepared = sql(
        connection,
        """SELECT s.host_session_id,s.expires_at,c.expires_at,m.expires_at,m.deliveries
        FROM spoonbill_browser_completion c JOIN spoonbill_browser_session s
          ON s.realm=c.realm AND s.namespace=c.namespace AND s.token_hash=c.token_hash
        JOIN spoonbill_auth_material m ON m.realm=c.realm AND m.namespace=c.namespace AND m.completion_id=c.completion_id
        WHERE c.realm=? AND c.namespace=? AND c.completion_id=? AND c.acknowledged_at IS NULL AND NOT s.revoked"""
      ) { query =>
        scope(query); query.setObject(3, record.completionId)
        Using.resource(query.executeQuery()) { rows =>
          if (!rows.next()) reject(OperationError.Expired)
          PreparedDelivery(
            rows.getObject(1, classOf[UUID]),
            Vector(rows.getTimestamp(2).toInstant, rows.getTimestamp(3).toInstant, rows.getTimestamp(4).toInstant),
            rows.getInt(5)
          )
        }
      }
      val principal = host.resolve(connection, prepared.sessionId, now()).getOrElse(reject())
      val time      = now()
      if (
        prepared.deadlines.exists(deadline => !time.isBefore(deadline)) || !time.isBefore(
          principal.expiresAt
        ) || prepared.deliveries >= limits.maxDeliveries
      )
        reject(OperationError.Expired)
    }
    current(connection, view)
    validate(record, view, record.purpose)
    val next = record.reconciled
    if (next.phase == BrowserCeremonyPhase.Committed) BrowserRecovery.Committed(issuer.committed(record.completionId))
    else { save(connection, next); BrowserRecovery.NotCommitted }
  }

}
