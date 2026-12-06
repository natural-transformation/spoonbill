package spoonbill.security.jdbc

import java.sql.{Connection, Timestamp}
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import scala.util.Using
import spoonbill.core.auth.{BrowserCeremonyPhase, BrowserChallenge, BrowserReplacementAttempt, BrowserReplacementSuccessor, BrowserSlotError, CeremonyId, HostPrincipalStamp}
import spoonbill.auth.*
import spoonbill.effect.Effect
import spoonbill.security.transaction.*
import spoonbill.server.BrowserSessionToken

/** Authenticated replacement orchestration over the shared row store and delivery protocol. */
private[jdbc] final class JdbcReplacementOperations[F[_], P, Tx](context: JdbcBrowserContext[F, P], execution: JdbcBrowserExecution[F, P], authority: JdbcBrowserViewAuthority[F, P], store: JdbcCeremonyStore[F, P], delivery: JdbcBrowserDelivery[F, P], ceremonies: JdbcCeremonyOperations[F, P, Tx], hostTransaction: JdbcBrowserHostTransaction[Tx])(using F: Effect[F]) {
  import context.*
  import execution.*
  import authority.*
  import store.*
  import delivery.*
  import ceremonies.beginIn
  private def withHostTransaction[A](connection: Connection)(body: Tx => A): A = hostTransaction(connection)(body)

  def beginReplacement(view: BrowserView[P], purpose: String): F[Either[BrowserFailure, BrowserReplacementCeremony]] =
    admission { connection =>
      if (view.identity.host.isEmpty || view.identity.sessionId.isEmpty || view.identity.token.isEmpty) reject()
      val ceremony  = beginIn(connection, view, purpose)
      val principal = view.identity.host.get.stamp
      sql(
        connection,
        """INSERT INTO spoonbill_browser_replacement(realm,namespace,ceremony_id,binding_hash,generation,
      predecessor_session_id,predecessor_token_hash,subject_key,security_version,policy_version,predecessor_expires_at,
      view_id,owner_id,owner_epoch,connection_id) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)"""
      ) { query =>
        scope(query); query.setObject(3, ceremony.id.value); query.setBytes(4, digest(view.identity.binding).bytes)
        query.setLong(5, view.identity.generation); query.setObject(6, view.identity.sessionId.get)
        query.setBytes(7, digest(view.identity.token.get).bytes); query.setString(8, principal.subject)
        query.setLong(9, principal.securityVersion); query.setLong(10, principal.policyVersion)
        query.setString(11, principal.expiresAt.toString); query.setString(12, BrowserView.key(view.qsid))
        query.setObject(13, view.ownerId); query.setLong(14, view.epoch);
        query.setObject(15, UUID.fromString(view.connectionId.toString))
        query.executeUpdate()
      }
      issuer.replacementCeremony(view, ceremony.id, purpose, ceremony.expiresAt, None)
    }
  def bindReplacementChallenge(
    ceremony: BrowserReplacementCeremony,
    challenge: BrowserChallenge
  ): F[Either[BrowserFailure, BrowserReplacementCeremony]] = run { connection =>
    val view     = replacementView(ceremony)
    val record   = readCeremony(connection, ceremony.id)
    val captured = requiredReplacement(connection, record.id)
    matchReplacement(captured, view); current(connection, view); validate(record, view, ceremony.purpose)
    val next = pureRequired(record.bind(challenge))
    if (challenge.subject != captured.principal.subject || challenge.policyVersion != captured.principal.policyVersion)
      reject()
    save(connection, next)
    issuer.replacementCeremony(view, next.id, next.purpose, next.expiresAt, next.challenge)
  }
  def resumeReplacement(
    view: BrowserView[P],
    id: CeremonyId,
    purpose: String
  ): F[Either[BrowserFailure, BrowserReplacementCeremony]] = run { connection =>
    val record   = readCeremony(connection, id)
    val captured = requiredReplacement(connection, id)
    current(connection, view); validate(record, view, purpose)
    if (
      captured.authority != view.identity.authorityStamp ||
      !view.identity.token.map(digest).contains(captured.credential) ||
      captured.view != view.qsid.viewKey
    ) reject()
    if (record.phase != BrowserCeremonyPhase.Begun && record.phase != BrowserCeremonyPhase.Challenged)
      reject(OperationError.PermitUsed)
    sql(
      connection,
      """UPDATE spoonbill_browser_replacement SET owner_id=?,owner_epoch=?,connection_id=?
      WHERE realm=? AND namespace=? AND ceremony_id=?"""
    ) { query =>
      query.setObject(1, view.ownerId); query.setLong(2, view.epoch);
      query.setObject(3, UUID.fromString(view.connectionId.toString))
      query.setString(4, realm); query.setString(5, namespace); query.setObject(6, id.value); query.executeUpdate()
    }
    issuer.replacementCeremony(view, id, purpose, record.expiresAt, record.challenge)
  }

  val replacementPreparation = new BrowserReplacementPreparation[F, Direct, Connection, P](
    issuer,
    new TransactionExecutor[F, Direct, Connection] {
      val program                                                              = runner.program
      val scopePolicy                                                          = runner.scopePolicy
      def transact[A](body: Connection => A): F[Either[TransactionFailure, A]] = transaction(body)
    },
    (ceremony, _) =>
      transaction { connection =>
        val view   = replacementView(ceremony)
        val record = readCeremony(connection, ceremony.id)
        matchReplacement(requiredReplacement(connection, record.id), view)
        current(connection, view); validate(record, view, ceremony.purpose)
        if (record.challenge != ceremony.challenge || record.expiresAt != ceremony.expiresAt) reject()
        save(connection, pureRequired(record.admit))
      }
  )

  def prepareReplacement(ceremony: BrowserReplacementCeremony, invocation: BrowserReplacementInvocation)(
    consume: Tx => HostSessionPrepared
  ): F[Either[TransactionFailure, CommittedReplacement]] = owned() {
    replacementPreparation.prepare(ceremony, invocation) { connection =>
      val view     = replacementView(ceremony)
      val record   = readCeremony(connection, ceremony.id)
      val captured = requiredReplacement(connection, record.id)
      matchReplacement(captured, view); validate(record, view, ceremony.purpose)
      if (
        record.phase != BrowserCeremonyPhase.Admitted || record.challenge != ceremony.challenge ||
        record.expiresAt != ceremony.expiresAt || captured.successor.nonEmpty
      )
        reject(OperationError.PermitUsed)
      if (record.generation == Long.MaxValue) reject(OperationError.CapacityExceeded)
      // resolve must lock the host authority against independent administrative revocation.
      val before = host.resolve(connection, captured.predecessor, now()).getOrElse(reject())
      if (before.stamp != captured.principal || !now().isBefore(before.expiresAt)) reject()
      sql(
        connection,
        """SELECT active_generation,revoked FROM spoonbill_browser_session
        WHERE realm=? AND namespace=? AND host_session_id=? AND token_hash=?"""
      ) { query =>
        scope(query); query.setObject(3, captured.predecessor); query.setBytes(4, captured.credential.bytes)
        Using.resource(query.executeQuery()) { rows =>
          if (!rows.next() || rows.getBoolean(2) || rows.getLong(1) != captured.generation) reject()
        }
      }
      requireReplacementOwnerLease(connection, captured)
      val prepared              = withHostTransaction(connection)(consume)
      val successor             = host.resolve(connection, prepared.sessionId, now()).getOrElse(reject())
      val predecessorAuthorized = host.resolve(connection, captured.predecessor, now()).nonEmpty
      val time                  = now()
      val sessionExpiry         = prepared.expiresAt.truncatedTo(ChronoUnit.MICROS)
      if (sessionExpiry.isAfter(time.plusSeconds(limits.retention.maxSessionSeconds))) reject(OperationError.Expired)
      val credential = issueCredential(connection, prepared, record)
      val deadline = Vector(record.expiresAt, sessionExpiry, time.plusSeconds(limits.deliverySeconds)).min
        .truncatedTo(ChronoUnit.MICROS)
      val reservation = pureRequired(
        BrowserReplacementAttempt(record, captured.captured).prepare(
          BrowserReplacementSuccessor(
            prepared.sessionId,
            digest(credential),
            successor.stamp,
            sessionExpiry
          ),
          predecessorAuthorized,
          deadline,
          time
        )
      )
      val current = replacementStructure(connection, captured, checkOwner = true)
      val reserved = current.reserve(reservation).fold(
        {
          case BrowserSlotError.Exhausted => reject(OperationError.CapacityExceeded)
          case BrowserSlotError.Expired   => reject(OperationError.Expired)
          case BrowserSlotError.Denied    => reject()
        },
        identity
      )
      retire(connection, time)
      if (count(connection, "spoonbill_auth_material") >= limits.deliveryMaterials)
        reject(OperationError.CapacityExceeded)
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
      sql(
        connection,
        """UPDATE spoonbill_browser_session SET revoked=TRUE
        WHERE realm=? AND namespace=? AND host_session_id=? AND token_hash=? AND NOT revoked"""
      ) { query =>
        scope(query); query.setObject(3, captured.predecessor); query.setBytes(4, captured.credential.bytes)
        if (query.executeUpdate() != 1) reject()
      }
      sql(
        connection,
        """UPDATE spoonbill_browser_replacement SET successor_session_id=?,successor_security_version=?,
        successor_policy_version=?,successor_expires_at=?,completion_expires_at=?
        WHERE realm=? AND namespace=? AND ceremony_id=? AND successor_session_id IS NULL"""
      ) { query =>
        query.setObject(1, prepared.sessionId); query.setLong(2, successor.securityVersion);
        query.setLong(3, successor.policyVersion)
        query.setString(4, successor.expiresAt.toString); query.setTimestamp(5, Timestamp.from(deadline))
        query.setString(6, realm); query.setString(7, namespace)
        query.setObject(8, reserved.replacement.getOrElse(reject(OperationError.StorageFailure)).value)
        if (query.executeUpdate() != 1) reject(OperationError.PermitUsed)
      }
      val encrypted = delivery.sealReplacement(record.completionId, captured.binding, prepared.sessionId, credential)
      sql(
        connection,
        "INSERT INTO spoonbill_auth_material(realm,namespace,completion_id,payload,deliveries,expires_at) VALUES (?,?,?,?,0,?)"
      ) { query =>
        scope(query); query.setObject(3, record.completionId); query.setBytes(4, encrypted);
        query.setTimestamp(5, Timestamp.from(deadline)); query.executeUpdate()
      }
      validate(record, view, ceremony.purpose)
      if (!now().isBefore(deadline)) reject(OperationError.Expired)
      save(connection, pureRequired(record.committed)); record.completionId
    }
  }
  def recoverReplacement(request: BrowserReplacementRequest): F[Either[BrowserFailure, BrowserReplacementRecovery]] =
    run(connection => replacementRecoveryIn(connection, request, reconcile = true).recovery)
  def replacementPending(request: BrowserReplacementRequest): F[Either[BrowserFailure, Boolean]] =
    run { connection =>
      try replacementRecoveryIn(connection, request, reconcile = false).pending
      catch { case error: OperationProtocolException if error.error == OperationError.NotPrepared => false }
    }

  def deliverReplacement(
    request: BrowserReplacementRequest,
    delivery: BrowserReplacementDelivery
  ): F[Either[BrowserFailure, BrowserSessionToken]] = run { connection =>
    if (!issuer.consumeReplacementDelivery(delivery, request)) reject()
    replacementRecoveryIn(connection, request, reconcile = false).recovery match {
      case BrowserReplacementRecovery.Deliver(current) if current.completionId == delivery.completionId =>
        deliverIn(connection, delivery.completionId, request.binding, replacementOnly = true)
      case _ => reject()
    }
  }
  def admitReplacementCompletion(
    handoff: CommittedReplacement,
    invocation: BrowserReplacementInvocation
  ): F[Either[BrowserFailure, BrowserReplacementControl]] = run { connection =>
    if (!issuer.owns(handoff) || !issuer.owns(invocation)) reject(OperationError.ForeignPermit)
    val record   = readCeremony(connection, handoff.ceremonyId)
    val captured = requiredReplacement(connection, record.id)
    if (
      record.phase != BrowserCeremonyPhase.Committed || record.completionId != handoff.completionId ||
      captured.authority != handoff.authority || captured.fence != handoff.fence || captured.connection.toString != handoff.connectionId.toString
    ) reject()
    val principal = captured.successor.flatMap(host.resolve(connection, _, now()))
    if (
      !principal.exists(value => captured.successorPrincipal.contains(value.stamp) && now().isBefore(value.expiresAt))
    ) reject()
    val current = replacementStructure(connection, captured, checkOwner = true)
    if (!current.replacement.contains(record.id)) reject()
    if (
      !captured.successor
        .flatMap(host.resolve(connection, _, now()))
        .exists(value => captured.successorPrincipal.contains(value.stamp) && now().isBefore(value.expiresAt))
    ) reject()
    sql(
      connection,
      """SELECT 1 FROM spoonbill_browser_session WHERE realm=? AND namespace=?
      AND host_session_id=? AND NOT revoked AND active_generation IS NULL AND expires_at>?"""
    ) { query =>
      scope(query); query.setObject(3, captured.successor.getOrElse(reject()));
      query.setTimestamp(4, Timestamp.from(now()))
      Using.resource(query.executeQuery())(rows => if (!rows.next()) reject())
    }
    if (!captured.deadline.exists(now().isBefore)) reject(OperationError.Expired)
    renewOwnerLease(connection, captured.view.value, captured.owner, captured.epoch)
    issuer.replacementControl(handoff, invocation).getOrElse(reject())
  }
  def withSuccessorCompletion[A](
    view: BrowserView[P]
  )(body: (Tx, VerifiedSuccessorCompletion) => A): F[Either[TransactionFailure, A]] = {
    // Capture outside owned's deferred body: evaluating the same lazy outer
    // effect again must not create a fresh callback execution allowance.
    val entered = new AtomicBoolean()
    owned() {
      transaction { connection =>
        if (!entered.compareAndSet(false, true)) reject(OperationError.PermitUsed)
        val identity  = current(connection, view)
        val successor = identity.sessionId.getOrElse(reject())
        val completion = sql(
          connection,
          """SELECT c.host_completion_id,r.subject_key,r.successor_security_version,
      r.successor_policy_version,r.successor_expires_at FROM spoonbill_browser_replacement r
      JOIN spoonbill_auth_ceremony a ON a.realm=r.realm AND a.namespace=r.namespace AND a.id=r.ceremony_id
      JOIN spoonbill_browser_completion c ON c.realm=a.realm AND c.namespace=a.namespace AND c.completion_id=a.completion_id
      WHERE r.realm=? AND r.namespace=? AND r.successor_session_id=? AND a.phase='Committed' AND c.acknowledged_at IS NOT NULL"""
        ) { query =>
          scope(query); query.setObject(3, successor)
          Using.resource(query.executeQuery()) { rows =>
            if (!rows.next()) reject()
            val expected = JdbcBrowserContext.storedStamp(
              rows.getString(2),
              rows.getObject(3, classOf[java.lang.Long]),
              rows.getObject(4, classOf[java.lang.Long]),
              rows.getString(5)
            ).getOrElse(reject(OperationError.StorageFailure))
            if (!identity.host.exists(_.stamp == expected)) reject()
            rows.getObject(1, classOf[UUID])
          }
        }
        val result = withHostTransaction(connection)(tx => body(tx, issuer.successorCompletion(completion, successor)))
        current(connection, view)
        result
      }
    }
  }

}
