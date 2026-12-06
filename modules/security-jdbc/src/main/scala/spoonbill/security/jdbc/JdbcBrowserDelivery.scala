package spoonbill.security.jdbc

import java.nio.charset.StandardCharsets.UTF_8
import java.sql.Connection
import java.time.Instant
import java.util.UUID
import scala.util.Using
import spoonbill.core.auth.{BrowserCeremonyPhase, CeremonyId}
import spoonbill.auth.*
import spoonbill.effect.Effect
import spoonbill.security.transaction.*
import spoonbill.server.{BrowserBindingSecret, BrowserSessionToken}

/** Credential framing, custody and delivery under the existing session and material fences. */
private[jdbc] final class JdbcBrowserDelivery[F[_], P](context: JdbcBrowserContext[F, P], execution: JdbcBrowserExecution[F, P], store: JdbcCeremonyStore[F, P])(using F: Effect[F]) {
  import context.*
  import execution.*
  import store.*

  private case class DeliverySession(sessionId: UUID, credential: JdbcTokenDigest, sessionExpiresAt: Instant,
    completionExpiresAt: Instant, unavailable: Boolean)
  private case class EncryptedDelivery(payload: Array[Byte], deliveries: Int)

  def seal(completionId: UUID, binding: JdbcBindingDigest, credential: BrowserSessionToken): Array[Byte] = {
    val plaintext = credential.reveal.getBytes(UTF_8)
    try vault.seal(plaintext, associated(completionId, binding))
    finally java.util.Arrays.fill(plaintext, 0.toByte)
  }

  def sealReplacement(completionId: UUID, binding: JdbcBindingDigest, successor: UUID, credential: BrowserSessionToken): Array[Byte] = {
    val plaintext = credential.reveal.getBytes(UTF_8)
    try Array(1.toByte) ++ vault.seal(plaintext, replacementAssociated(completionId, binding, successor))
    finally java.util.Arrays.fill(plaintext, 0.toByte)
  }

  def replacementAssociated(attempt: UUID, binding: JdbcBindingDigest, successor: UUID): Array[Byte] =
    "replacement:v1:".getBytes(UTF_8) ++ associated(attempt, binding) ++ successor.toString.getBytes(UTF_8)

  def associated(attempt: UUID, binding: JdbcBindingDigest): Array[Byte] =
    s"${realm.length}:$realm${namespace.length}:$namespace$attempt:".getBytes(UTF_8) ++ binding.bytes

  def deliver(
    completionId: UUID,
    binding: BrowserBindingSecret
  ): F[Option[BrowserSessionToken]] = F.map(present(binding, None)(run { connection =>
    val replacementId = sql(
      connection,
      """SELECT r.ceremony_id FROM spoonbill_browser_replacement r
      JOIN spoonbill_auth_ceremony c ON c.realm=r.realm AND c.namespace=r.namespace AND c.id=r.ceremony_id
      WHERE c.realm=? AND c.namespace=? AND c.completion_id=?"""
    ) { query =>
      scope(query); query.setObject(3, completionId)
      Using.resource(query.executeQuery()) { rows =>
        if (rows.next()) Some(storedCeremonyId(rows.getObject(1, classOf[UUID]))) else None
      }
    }
    replacementId.foreach { id =>
      val request = new BrowserReplacementRequest(binding, None, Some(id))
      replacementRecoveryIn(connection, request, reconcile = false).recovery match {
        case BrowserReplacementRecovery.Deliver(value) if value.completionId == completionId => ()
        case _                                                                               => reject()
      }
    }
    deliverIn(connection, completionId, binding, replacementOnly = replacementId.nonEmpty)
  }))(_.toOption)

  def deliverIn(
    connection: Connection,
    completionId: UUID,
    binding: BrowserBindingSecret,
    replacementOnly: Boolean
  ): BrowserSessionToken = {
    val recordId =
      sql(connection, "SELECT id FROM spoonbill_auth_ceremony WHERE realm=? AND namespace=? AND completion_id=?") { query =>
        scope(query); query.setObject(3, completionId)
        Using.resource(query.executeQuery()) { rows =>
          if (!rows.next()) reject(OperationError.NotPrepared); storedCeremonyId(rows.getObject(1, classOf[UUID]))
        }
      }
    val record            = readCeremony(connection, recordId)
    val replacementRecord = replacement(connection, recordId)
    if (replacementOnly != replacementRecord.nonEmpty) reject()
    if (record.bindingKey != digest(binding) || record.phase != BrowserCeremonyPhase.Committed) reject()
    val tokenRow = sql(
      connection,
      """SELECT s.host_session_id,s.token_hash,s.expires_at,c.expires_at,c.acknowledged_at,s.revoked
      FROM spoonbill_browser_session s JOIN spoonbill_browser_completion c ON s.realm=c.realm
      AND s.namespace=c.namespace AND s.token_hash=c.token_hash
      WHERE c.realm=? AND c.namespace=? AND c.completion_id=?"""
    ) { query =>
      scope(query); query.setObject(3, completionId)
      Using.resource(query.executeQuery()) { rows =>
        if (!rows.next()) reject(OperationError.NotPrepared)
        DeliverySession(
          rows.getObject(1, classOf[UUID]),
          storedToken(rows.getBytes(2)),
          rows.getTimestamp(3).toInstant,
          rows.getTimestamp(4).toInstant,
          rows.getTimestamp(5) != null || rows.getBoolean(6)
        )
      }
    }
    val principal = host.resolve(connection, tokenRow.sessionId, now()).getOrElse(reject())
    val current = sessions.slot(connection, digest(binding)).getOrElse(reject())
    val time = now()
    if (current.replacement != replacementRecord.map(_.id) ||
      replacementRecord.exists(row => !row.successor.contains(tokenRow.sessionId))) reject()
    pureRequired(record.validate(digest(binding), current.generation, record.purpose, time))
    if (
      tokenRow.unavailable || !time.isBefore(tokenRow.sessionExpiresAt) || !time.isBefore(tokenRow.completionExpiresAt) || !time.isBefore(principal.expiresAt)
    ) reject(OperationError.Expired)
    val encrypted = sql(
      connection,
      "SELECT payload,deliveries,expires_at FROM spoonbill_auth_material WHERE realm=? AND namespace=? AND completion_id=? FOR UPDATE"
    ) { query =>
      scope(query); query.setObject(3, completionId)
      Using.resource(query.executeQuery()) { rows =>
        if (!rows.next()) reject(OperationError.NotPrepared)
        if (rows.getInt(2) >= limits.maxDeliveries || !time.isBefore(rows.getTimestamp(3).toInstant))
          reject(OperationError.Expired)
        EncryptedDelivery(rows.getBytes(1), rows.getInt(2) + 1)
      }
    }
    val plaintext = replacementRecord match {
      case None => vault.open(encrypted.payload, associated(completionId, JdbcBindingDigest.from(record)))
      case Some(value) =>
        if (encrypted.payload.headOption != Some(1.toByte)) reject()
        vault.open(
          encrypted.payload.drop(1),
          replacementAssociated(completionId, JdbcBindingDigest.from(record), value.successor.getOrElse(reject()))
        )
    }
    val credential =
      try {
        // The token hashes its text once, when it is parsed.
        val token = BrowserSessionToken.fromString(new String(plaintext, UTF_8)).fold(_ => reject(), identity)
        if (digest(token) != tokenRow.credential) reject()
        token
      } finally java.util.Arrays.fill(plaintext, 0.toByte)
    if (encrypted.deliveries >= limits.maxDeliveries)
      sql(connection, "DELETE FROM spoonbill_auth_material WHERE realm=? AND namespace=? AND completion_id=?") { query =>
        scope(query); query.setObject(3, completionId); query.executeUpdate()
      }
    else
      sql(connection, "UPDATE spoonbill_auth_material SET deliveries=? WHERE realm=? AND namespace=? AND completion_id=?") {
        query =>
          query.setInt(1, encrypted.deliveries); query.setString(2, realm); query.setString(3, namespace);
          query.setObject(4, completionId); query.executeUpdate()
      }
    credential
  }

}
