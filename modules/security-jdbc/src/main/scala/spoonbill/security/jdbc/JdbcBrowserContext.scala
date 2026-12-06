package spoonbill.security.jdbc

import java.sql.{Connection, PreparedStatement, Timestamp}
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import javax.sql.DataSource
import scala.concurrent.{ExecutionContext, Promise}
import scala.util.Using
import spoonbill.core.auth.{BrowserCeremonyError, BrowserOwnership, BrowserPersistenceLimits, BrowserProviderCapabilities, BrowserProviderScope, BrowserSlot, BrowserSlotError, CeremonyId, HostPrincipal, HostPrincipalStamp, SlotReservation}
import spoonbill.auth.*
import spoonbill.effect.{DrainGateMachine, Effect}
import spoonbill.security.CredentialVault
import spoonbill.core.security.Identifiers.ViewOwnerId
import spoonbill.core.security.Versions.ViewOwnershipEpoch
import spoonbill.core.security.{OwnershipError, ViewKey, ViewOwnership}
import spoonbill.security.transaction.*
import spoonbill.server.{BrowserBindingSecret, BrowserSecrets, BrowserSessionToken}

/** Shared provider state, durable clock and SQL primitives. Each provider creates exactly one context. */
private[jdbc] final class JdbcBrowserContext[F[_], P](
  val source: DataSource,
  val blockingContext: ExecutionContext,
  val realm: String,
  val namespace: String,
  clock: () => Instant,
  mode: JdbcOwnershipMode[P],
  val vault: CredentialVault,
  val limits: BrowserPersistenceLimits,
  clockSource: Option[DataSource],
  val newId: () => UUID
)(using F: Effect[F]) {
  import JdbcBrowserContext.Lane

  val host = mode.host
  val ownership = mode.ownership
  val concurrentChecks = mode.concurrentChecks
  val heldHost = mode match {
    case JdbcOwnershipMode.SharedHeld(host, _) => Some(host)
    case _                                     => None
  }
  // With concurrent checks the reserved clock source is mandatory: a check that
  // commits a checkpoint must not need a second main-pool connection.
  val reservedClockSource = concurrentChecks.map(_.clockSource).orElse(clockSource)
  // Built once: a scope checks its parts when it is built.
  val scope: BrowserProviderScope = BrowserProviderScope(realm, namespace)
  def capabilities: BrowserProviderCapabilities =
    BrowserProviderCapabilities(
      atomicHostPreparation = true,
      durable = true,
      ownership = ownership
    )
  def checkConcurrency: Option[BrowserCheckConcurrency] =
    concurrentChecks.map(setting => BrowserCheckConcurrency(setting.maxConcurrentChecks))

  /** True once a transaction of this instance has observed the realm's retention row. */
  def isEnrolled: Boolean = enrolled.get()
  val issuer = new BrowserCapabilityScope[P]
  val retention = new JdbcBrowserRetention(realm, namespace, limits.retention, vault, () => now(), reservedClockSource.getOrElse(source))
  val durableClock = new JdbcBrowserClock(
    reservedClockSource.getOrElse(source),
    realm,
    namespace,
    clock,
    exclusiveClockWriter = ownership == BrowserOwnership.ExclusiveScope
  )
  val lifecycle        = new Object
  final case class AdmissionLanes(
    ordinary: DrainGateMachine.State,
    cleanup: DrainGateMachine.State,
    checks: DrainGateMachine.State
  )
  var lanes = AdmissionLanes(DrainGateMachine.initial, DrainGateMachine.initial, DrainGateMachine.initial)
  // With concurrent checks, checks have their own admission lane, so they never
  // make ungated host calls fail with capacity errors. The lane matches the
  // coordinator's read cap: the setting's cap plus one for maintenance.
  val checkBudget = concurrentChecks.fold(limits.pendingJobs)(_.maxConcurrentChecks + 1)
  val ordinaryAdmissionBudget = Some(limits.pendingJobs)
  val checkAdmissionBudget = Some(checkBudget)
  // Set only when a transaction observes the retention row already present.
  val enrolled = new AtomicBoolean()
  val realmKey = s"spoonbill-auth:${realm.length}:$realm$namespace"
  var closeWaiters     = List.empty[Effect.Promise[Unit]]
  val maintaining      = new AtomicBoolean()
  case class OwnedView(binding: JdbcBindingDigest, owner: UUID, epoch: Long)
  var ownedViews = Map.empty[(String, UUID), OwnedView]
  val ownedViewLimit = limits.retainedViews.toLong + limits.pendingJobs.toLong
  def ownedViewCount: Int = lifecycle.synchronized(ownedViews.size)
  val closing    = new AtomicBoolean()
  val closed     = Promise[Unit]()

  def accepts(receipt: CommittedAuthentication): Boolean = issuer.owns(receipt)
  def now(): Instant                             = durableClock.now()
  def reject(error: OperationError = OperationError.HostDenied): Nothing = throw new OperationProtocolException(
    error
  )
  def digest(value: BrowserBindingSecret): JdbcBindingDigest = JdbcBindingDigest.from(value)
  def digest(value: BrowserSessionToken): JdbcTokenDigest = JdbcTokenDigest.from(value)
  // Every stored hash column holds 32 bytes; any other value is a storage fault, never a mismatch.
  def storedBinding(bytes: Array[Byte]): JdbcBindingDigest =
    JdbcBindingDigest.read(bytes).fold(_ => reject(OperationError.StorageFailure), identity)
  def storedToken(bytes: Array[Byte]): JdbcTokenDigest =
    JdbcTokenDigest.read(bytes).fold(_ => reject(OperationError.StorageFailure), identity)
  // A stored ceremony id that the core refuses, a missing one, is a storage fault too. A stored stamp
  // is read by `JdbcBrowserContext.storedStamp`.
  def storedCeremonyId(value: UUID): CeremonyId =
    CeremonyId.reconstitute(value).getOrElse(reject(OperationError.StorageFailure))
  def viewOwnership(
    key: ViewKey,
    binding: JdbcBindingDigest,
    epoch: Long,
    owner: Option[UUID]
  ): ViewOwnership =
    (for {
      version <- ViewOwnershipEpoch.fromLong(epoch).toOption
      value <- ViewOwnership.reconstitute(key, binding, version, owner.map(ViewOwnerId.fromUuid))
    } yield value).getOrElse(reject(OperationError.StorageFailure))

  def ownershipDecision(value: Either[OwnershipError, ViewOwnership]): ViewOwnership =
    value.fold({
      case OwnershipError.EpochExhausted => reject(OperationError.CapacityExceeded)
      case _                            => reject()
    }, identity)

  // The UPDATE's complete fence makes this candidate authoritative only when
  // it still matches storage. A stale release remains a single-statement no-op.
  def releasedEpoch(key: ViewKey, binding: JdbcBindingDigest, owner: UUID, epoch: Long): Long = {
    val candidate = viewOwnership(key, binding, epoch, Some(owner))
    ownershipDecision(candidate.release(candidate.fence.toOption.get)).epoch.toLong
  }
  // A missing (null) secret is a caller's error: it is refused before any
  // connection is taken, never reported as a storage failure.
  def present[A](binding: BrowserBindingSecret, token: Option[BrowserSessionToken])(
    body: => F[Either[BrowserFailure, A]]
  ): F[Either[BrowserFailure, A]] =
    if (BrowserSecrets.present(binding, token)) body else F.pure(Left(BrowserFailure.Denied))
  def sql[A](connection: Connection, text: String)(body: PreparedStatement => A): A =
    Using.resource(connection.prepareStatement(text))(body)
  def scope(query: PreparedStatement): Unit = { query.setString(1, realm); query.setString(2, namespace) }
  def realmLock(connection: Connection): Unit =
    sql(connection, "SELECT pg_advisory_xact_lock(hashtextextended(?,0))") { query =>
      query.setString(1, realmKey)
      Using.resource(query.executeQuery())(_.next()); ()
    }
  /** The realm lock in shared mode: checks run beside each other and exclude only writers. */
  def sharedRealmLock(connection: Connection): Unit =
    sql(connection, "SELECT pg_advisory_xact_lock_shared(hashtextextended(?,0))") { query =>
      query.setString(1, realmKey)
      Using.resource(query.executeQuery())(_.next()); ()
    }
  def failure(value: TransactionFailure): BrowserFailure = value match {
    case TransactionFailure.Rejected(OperationError.Expired)                                   => BrowserFailure.Expired
    case TransactionFailure.Rejected(OperationError.NotPrepared)                               => BrowserFailure.Missing
    case TransactionFailure.Rejected(OperationError.PermitUsed | OperationError.EvidenceUsed)  => BrowserFailure.Used
    case TransactionFailure.Rejected(OperationError.CapacityExceeded)                          => BrowserFailure.Capacity
    case TransactionFailure.Rejected(OperationError.ScopeClosed)                               => BrowserFailure.Closed
    case TransactionFailure.Rejected(OperationError.HostDenied | OperationError.ForeignPermit) => BrowserFailure.Denied
    case other                                                                                 => BrowserFailure.Settlement(other)
  }
  def pureRequired[A](value: Either[BrowserCeremonyError, A]): A = value.fold(
    {
      case BrowserCeremonyError.Expired => reject(OperationError.Expired)
      case BrowserCeremonyError.Used    => reject(OperationError.PermitUsed)
      case BrowserCeremonyError.Denied  => reject()
    },
    identity
  )

  /** Admission lanes: cleanup is reserved, and checks have their own budget when concurrent. */

  def laneState(lane: Lane): DrainGateMachine.State = lane match {
    case Lane.Ordinary => lanes.ordinary
    case Lane.Cleanup  => lanes.cleanup
    case Lane.Check    => lanes.checks
  }
  /** The caller holds lifecycle, so all lane closure and waiter ownership remain atomic. */
  def updateLane(lane: Lane, state: DrainGateMachine.State): Unit = {
    lanes = lane match {
      case Lane.Ordinary => lanes.copy(ordinary = state)
      case Lane.Cleanup  => lanes.copy(cleanup = state)
      case Lane.Check    => lanes.copy(checks = state)
    }
  }
  def allDrained: Boolean =
    DrainGateMachine.drained(lanes.ordinary) && DrainGateMachine.drained(lanes.cleanup) &&
      DrainGateMachine.drained(lanes.checks)

  val authorization = new HostSessionAuthorization[HostPrincipal[P]] {
    def authorize(connection: Connection, sessionId: UUID, time: Instant): Option[HostPrincipal[P]] =
      host.resolve(connection, sessionId, time).filter(value => time.isBefore(value.expiresAt))
  }
  val hooks = new HostSessionHooks {
    def isCurrent(connection: Connection, sessionId: UUID, time: Instant): Boolean =
      authorization.authorize(connection, sessionId, time).nonEmpty
    override def isReplacementCurrent(
      connection: Connection,
      sessionId: UUID,
      expected: HostPrincipalStamp,
      time: Instant
    ): Boolean =
      authorization.authorize(connection, sessionId, time).exists(_.stamp == expected)
    def acknowledge(connection: Connection, completionId: UUID, sessionId: UUID, time: Instant): Unit = {
      host.acknowledge(connection, completionId, sessionId, time)
      sql(
        connection,
        """DELETE FROM spoonbill_auth_material m USING spoonbill_browser_completion c,
        spoonbill_browser_session s WHERE m.realm=? AND m.namespace=? AND c.realm=m.realm
        AND c.namespace=m.namespace AND c.completion_id=m.completion_id AND s.realm=c.realm
        AND s.namespace=c.namespace AND s.token_hash=c.token_hash AND c.host_completion_id=? AND s.host_session_id=?"""
      ) { query =>
        scope(query); query.setObject(3, completionId); query.setObject(4, sessionId); query.executeUpdate(); ()
      }
    }
  }
  val sessions = new JdbcBrowserContext.SessionRows(realm, namespace, () => now(), hooks)

  def reap(connection: Connection, pressure: Boolean = false): Boolean = {
    val time = now()
    if (!retention.reserveSweep(time, pressure)) return false
    retention.reap(connection, time)
    true
  }

  def touchBinding(connection: Connection, binding: BrowserBindingSecret): Unit =
    touchBindingAt(connection, binding, now())
  def touchBindingAt(
    connection: Connection,
    binding: BrowserBindingSecret,
    time: Instant
  ): Unit = sql(connection,
    "UPDATE spoonbill_browser_slot SET last_seen=GREATEST(last_seen,?) WHERE realm=? AND namespace=? AND binding_hash=?") { query =>
    query.setTimestamp(1, Timestamp.from(time)); query.setString(2, realm); query.setString(3, namespace)
    query.setBytes(4, digest(binding).bytes); query.executeUpdate(); ()
  }

  def count(connection: Connection, table: String, column: String = "namespace"): Long =
    sql(connection, s"SELECT count(*) FROM $table WHERE realm=? AND $column=?") { query =>
      scope(query);
      Using.resource(query.executeQuery()) { rows =>
        rows.next(); rows.getLong(1)
      }
    }

}

private[jdbc] object JdbcBrowserContext {

  /**
   * A stamp read back from its four columns, or `None` when the core refuses it: a value missing or
   * out of range, or an expiry text that is no instant. That is a storage fault, as a stored hash of
   * another length is, and each path reports it as its other storage failures.
   *
   * The versions come boxed, as `getObject(column, classOf[java.lang.Long])` reads them, because the
   * successor's columns may hold NULL, and a NULL version is missing, not version zero: `getLong`
   * would read it as 0.
   */
  def storedStamp(
    subject: String,
    securityVersion: java.lang.Long,
    policyVersion: java.lang.Long,
    expiresAt: String
  ): Option[HostPrincipalStamp] =
    for {
      security <- Option(securityVersion)
      policy   <- Option(policyVersion)
      text     <- Option(expiresAt)
      expiry   <- scala.util.Try(Instant.parse(text)).toOption
      stamp    <- HostPrincipalStamp.reconstitute(subject, security.longValue, policy.longValue, expiry)
    } yield stamp
  enum Lane { case Ordinary, Cleanup, Check }
  /** Shared session rows; callers establish the realm admission and lock order. */
  final class SessionRows(
    val realm: String,
    val cookieNamespace: String,
    val clock: () => Instant,
    val host: HostSessionHooks
  ) {
    // Read-only position for checks which do not inspect a pending replacement.
    // A transition always reconstructs the complete BrowserSlot instead.
    case class SlotPosition(generation: Long, current: Option[UUID])
    case class PendingReplacement(id: CeremonyId, predecessor: UUID, successor: UUID, expiresAt: Instant)
    // The slot holds the replacement's completion deadline and decides with it, so the session
    // row's linkage carries none.
    case class ReplacementActivation(
      id: CeremonyId,
      predecessor: UUID,
      principal: HostPrincipalStamp
    )
    case class Row(
      prepared: PreparedBrowserSession,
      activeGeneration: Option[Long],
      revoked: Boolean,
      acknowledged: Boolean,
      replacement: Option[ReplacementActivation]
    )
    case class View(binding: JdbcBindingDigest, owner: Option[UUID], epoch: Long, snapshotRevision: Long)

    def validViewId(value: String): Boolean =
      value.nonEmpty && value.length <= 192 && value.forall(character => character >= ' ' && character <= '~')

    def checkView(value: View, binding: JdbcBindingDigest, owner: UUID, epoch: Long): Either[OperationError, Unit] =
      if (value.binding != binding || value.epoch != epoch || !value.owner.contains(owner)) Left(OperationError.HostDenied)
      else Right(())

    def view(connection: Connection, id: String): Option[View] =
      statement(
        connection,
        """SELECT binding_hash, owner_id, epoch, snapshot_revision FROM spoonbill_browser_view
      WHERE realm = ? AND namespace = ? AND view_id = ? FOR UPDATE"""
      ) { query =>
        scope(query); query.setString(3, id)
        Using.resource(query.executeQuery()) { result =>
          if (!result.next()) None
          else {
            val binding = JdbcBindingDigest
              .read(result.getBytes(1))
              .fold(_ => throw new JdbcAuthException(OperationError.StorageFailure), identity)
            Some(View(binding, Option(result.getObject(2, classOf[UUID])), result.getLong(3), result.getLong(4)))
          }
        }
      }

    def checkHost(
      connection: Connection,
      row: Row,
      binding: JdbcBindingDigest,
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

    def checkSession(row: Row, now: Instant): Either[OperationError, Unit] =
      if (row.revoked) Left(OperationError.HostDenied)
      else if (!now.isBefore(row.prepared.sessionExpiresAt)) Left(OperationError.Expired)
      else Right(())

    def pending(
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
    def pendingLinkage(
      connection: Connection,
      binding: JdbcBindingDigest,
      generation: Long
    ): Option[PendingReplacement] =
      statement(
        connection,
        """SELECT ceremony_id, predecessor_session_id, successor_session_id, completion_expires_at
      FROM spoonbill_browser_replacement
      WHERE realm=? AND namespace=? AND binding_hash=? AND generation=? AND successor_session_id IS NOT NULL"""
      ) { query =>
        scope(query); query.setBytes(3, binding.bytes); query.setLong(4, generation)
        Using.resource(query.executeQuery()) { rows =>
          if (rows.next())
            Some(PendingReplacement(
              CeremonyId.reconstitute(rows.getObject(1, classOf[UUID]))
                .getOrElse(throw new JdbcAuthException(OperationError.StorageFailure)),
              rows.getObject(2, classOf[UUID]), rows.getObject(3, classOf[UUID]),
              Option(rows.getTimestamp(4)).map(_.toInstant).orNull))
          else None
        }
      }

    def active(current: SlotPosition, row: Row): Either[OperationError, ActiveBrowserSession] =
      if (
        row.activeGeneration
          .contains(current.generation) && current.current.contains(row.prepared.hostSessionId) && row.acknowledged
      )
        Right(ActiveBrowserSession(row.prepared.hostSessionId, current.generation, row.prepared.sessionExpiresAt))
      else Left(OperationError.HostDenied)

    def slotError(error: BrowserSlotError): OperationError = error match {
      case BrowserSlotError.Denied    => OperationError.HostDenied
      case BrowserSlotError.Expired   => OperationError.Expired
      case BrowserSlotError.Exhausted => OperationError.CapacityExceeded
    }

    def receipt(value: PreparedBrowserSession): PreparedReceipt =
      PreparedReceipt(value.completionId, value.hostSessionId, value.expectedSlotGeneration)

    def scope(query: PreparedStatement): Unit = { query.setString(1, realm); query.setString(2, cookieNamespace) }
    def micros(value: Instant): Instant       = value.truncatedTo(ChronoUnit.MICROS)

    def slotPosition(connection: Connection, binding: JdbcBindingDigest): Option[SlotPosition] =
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

    def slot(connection: Connection, binding: JdbcBindingDigest): Option[BrowserSlot] =
      slotPosition(connection, binding).map { current =>
        // Read linkage after acquiring the slot lock: a reservation may have
        // committed while this transaction waited on the preceding statement.
        completeSlot(current, pendingLinkage(connection, binding, current.generation))
      }

    def completeSlot(current: SlotPosition, replacement: Option[PendingReplacement]): BrowserSlot = {
      // The slot row names the current session, the replacement row the predecessor: they must agree.
      if (replacement.exists(row => !current.current.contains(row.predecessor)))
        throw new JdbcAuthException(OperationError.StorageFailure)
      // The slot holds the replacement's ceremony, successor and completion deadline. A row with a
      // missing value is a storage failure.
      val held = replacement.map(row =>
        SlotReservation.reconstitute(row.id, row.successor, row.expiresAt)
          .getOrElse(throw new JdbcAuthException(OperationError.StorageFailure))
      )
      BrowserSlot.reconstitute(current.generation, current.current, held)
        .getOrElse(throw new JdbcAuthException(OperationError.StorageFailure))
    }

    def rowByToken(connection: Connection, hash: JdbcTokenDigest): Option[Row] =
      statement(
        connection,
        """SELECT c.completion_id, c.host_completion_id, s.host_session_id,
      s.binding_hash, s.token_hash, s.origin_generation, s.expires_at AS session_expiry,
      c.expires_at AS completion_expiry, s.active_generation, s.revoked, c.acknowledged_at,
      r.subject_key AS replacement_subject,r.successor_security_version,r.successor_policy_version,
      r.successor_expires_at,
      r.ceremony_id AS replacement_id,r.predecessor_session_id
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
            def bindingDigest(column: String): JdbcBindingDigest = JdbcBindingDigest
              .read(result.getBytes(column))
              .fold(_ => throw new JdbcAuthException(OperationError.StorageFailure), identity)
            def tokenDigest(column: String): JdbcTokenDigest = JdbcTokenDigest
              .read(result.getBytes(column))
              .fold(_ => throw new JdbcAuthException(OperationError.StorageFailure), identity)
            val prepared = PreparedBrowserSession(
              result.getObject("completion_id", classOf[UUID]),
              result.getObject("host_completion_id", classOf[UUID]),
              result.getObject("host_session_id", classOf[UUID]),
              bindingDigest("binding_hash"),
              tokenDigest("token_hash"),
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
                    storedStamp(
                      result.getString("replacement_subject"),
                      result.getObject("successor_security_version", classOf[java.lang.Long]),
                      result.getObject("successor_policy_version", classOf[java.lang.Long]),
                      result.getString("successor_expires_at")
                    ).getOrElse(throw new JdbcAuthException(OperationError.StorageFailure))
                  )
                )
              )
            )
          }
        }
      }

    def statement[A](connection: Connection, sql: String)(run: PreparedStatement => A): A =
      Using.resource(connection.prepareStatement(sql))(run)
  }

}
