package spoonbill.security.jdbc

import java.nio.charset.StandardCharsets.UTF_8
import java.sql.{Connection, PreparedStatement, ResultSet, SQLException, Timestamp}
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import java.util.concurrent.{Executors, ScheduledExecutorService, TimeUnit}
import java.util.concurrent.atomic.AtomicBoolean
import javax.sql.DataSource
import scala.concurrent.{ExecutionContext, Promise}
import scala.util.{Try, Using}
import scala.util.control.NonFatal
import spoonbill.core.auth.{
  BrowserAuthorityStamp,
  BrowserCeremonyError,
  BrowserCeremonyPhase,
  BrowserCeremonyRecord,
  BrowserChallenge,
  BrowserContinuation,
  BrowserOwnedView,
  BrowserOwnedViewPage,
  BrowserOwnership,
  BrowserPersistenceLimits,
  BrowserPersistenceUsage,
  BrowserProviderCapabilities,
  BrowserProviderScope,
  BrowserReplacementAttempt,
  BrowserReplacementPredecessor,
  BrowserReplacementReservation,
  BrowserReplacementSuccessor,
  BrowserSlot,
  BrowserSlotError,
  CeremonyId,
  HostPrincipal,
  HostPrincipalStamp
}
import spoonbill.Qsid
import spoonbill.auth.*
import spoonbill.effect.{DrainGateMachine, Effect}
import spoonbill.security.CredentialVault
import spoonbill.core.security.Identifiers.{ConnectionId, ViewOwnerId}
import spoonbill.core.security.Versions.{ViewOwnershipEpoch, ViewRevision}
import spoonbill.core.security.{OwnershipError, Sha256Digest, ViewFence, ViewKey, ViewOwnership}
import spoonbill.security.transaction.*
import spoonbill.server.{BrowserBindingSecret, BrowserSecrets, BrowserSessionToken}

/**
 * Generic durable browser authority, with no account model or proof verifier.
 * Host proof consumption, session creation and audit join the same preparation
 * transaction as the browser session, ceremony outcome and encrypted delivery.
 * The original ceremony row is also the admission/recovery fence; no operation
 * execution ledger or reusable execution authority is created by login.
 *
 * Locks are realm admission -> ceremony -> host -> slot -> view. All operations
 * within a realm are serialized by a transaction advisory lock, including
 * capacity checks; callers of transact must acquire host locks only inside its
 * callback. The explicit durable clock uses an independent reserved connection
 * and therefore survives domain rollback and process restart. Set
 * ownership=BrowserOwnership.SharedViews when multiple providers share this
 * scope: each view is fenced independently, clock observations always consult
 * storage, and claim admission rejects delayed acquisitions overtaken by
 * another owner. With SharedViews and a JdbcHeldHostSessions host, the check
 * of a view captured as authenticated resolves the host once and decides
 * expiry at one durable clock checkpoint; other flows keep resolve and the
 * ordinary clock. Pass concurrentChecks to let the coordinator run authority
 * checks concurrently under a shared realm lock; see JdbcConcurrentChecks. A
 * SharedViews provider opts in through
 * JdbcBrowserPersistence.sharedViewsWithConcurrentChecks instead.
 */
final class JdbcBrowserPersistence[F[_], P] private[jdbc] (
  source: DataSource,
  blockingContext: ExecutionContext,
  val realm: String,
  val namespace: String,
  clock: () => Instant,
  host: JdbcHostSessions[P],
  vault: CredentialVault,
  ownership: BrowserOwnership,
  limits: BrowserPersistenceLimits,
  existingRunner: Option[TransactionExecutor[F, Direct, Connection]],
  clockSource: Option[DataSource],
  newId: () => UUID,
  concurrentChecks: Option[JdbcConcurrentChecks],
  // Set only by sharedViewsWithConcurrentChecks: SharedViews with concurrentChecks.
  sharedConcurrentChecks: Boolean
)(using F: Effect[F])
    extends ReplacementBrowserPersistence[F, Direct, P] {

  /** The public constructor. concurrentChecks refuses SharedViews ownership. */
  def this(
    source: DataSource,
    blockingContext: ExecutionContext,
    realm: String,
    namespace: String,
    clock: () => Instant,
    host: JdbcHostSessions[P],
    vault: CredentialVault,
    ownership: BrowserOwnership,
    limits: BrowserPersistenceLimits = BrowserPersistenceLimits(),
    existingRunner: Option[TransactionExecutor[F, Direct, Connection]] = None,
    clockSource: Option[DataSource] = None,
    newId: () => UUID = () => UUID.randomUUID(),
    concurrentChecks: Option[JdbcConcurrentChecks] = None
  )(using F: Effect[F]) =
    this(source, blockingContext, realm, namespace, clock, host, vault, ownership, limits, existingRunner, clockSource,
      newId, concurrentChecks, false)

  /** The constructor of earlier releases, kept for binary compatibility. */
  def this(
    source: DataSource,
    blockingContext: ExecutionContext,
    realm: String,
    namespace: String,
    clock: () => Instant,
    host: JdbcHostSessions[P],
    vault: CredentialVault,
    ownership: BrowserOwnership,
    limits: BrowserPersistenceLimits,
    existingRunner: Option[TransactionExecutor[F, Direct, Connection]],
    clockSource: Option[DataSource],
    newId: () => UUID
  )(using Effect[F]) =
    this(source, blockingContext, realm, namespace, clock, host, vault, ownership, limits, existingRunner, clockSource,
      newId, None, false)
  final class Transaction private[JdbcBrowserPersistence] (raw: Connection) {
    private val thread = Thread.currentThread()
    private var active = true
    def connection: Connection = {
      if (!active || Thread.currentThread() != thread) reject(OperationError.ScopeClosed)
      raw
    }
    def now: Instant                                  = { connection; JdbcBrowserPersistence.this.now() }
    private[JdbcBrowserPersistence] def close(): Unit = active = false
  }
  type Tx = Transaction
  val replacement: Option[BrowserReplacementCapability[F, P]] = Some(this)

  private def withHostTransaction[A](connection: Connection)(body: Tx => A): A = {
    val tx = new Transaction(connection)
    try body(tx)
    finally tx.close()
  }
  require(realm.matches("[A-Za-z0-9_.-]{1,96}") && namespace.matches("[A-Za-z0-9_.-]{1,96}"))
  require(
    concurrentChecks.isEmpty || ownership != BrowserOwnership.SharedViews || sharedConcurrentChecks,
    "Concurrent checks with SharedViews ownership need JdbcBrowserPersistence.sharedViewsWithConcurrentChecks"
  )
  require(
    !sharedConcurrentChecks || (ownership == BrowserOwnership.SharedViews && concurrentChecks.nonEmpty &&
      host.isInstanceOf[JdbcHeldHostSessions[?]]),
    "Shared-view concurrent checks need SharedViews ownership, a concurrent-checks setting and a held host"
  )
  require(
    concurrentChecks.forall(setting => clockSource.forall(_ eq setting.clockSource)),
    "Concurrent checks name the reserved clock source; do not pass a different clockSource"
  )
  // With concurrent checks the reserved clock source is mandatory: a check that
  // commits a checkpoint must not need a second main-pool connection.
  private val reservedClockSource = concurrentChecks.map(_.clockSource).orElse(clockSource)
  def scope: BrowserProviderScope = BrowserProviderScope(realm, namespace)
  def capabilities: BrowserProviderCapabilities =
    BrowserProviderCapabilities(
      atomicHostPreparation = true,
      durable = true,
      ownership = ownership
    )
  override def checkConcurrency: Option[BrowserCheckConcurrency] =
    concurrentChecks.map(setting => BrowserCheckConcurrency(setting.maxConcurrentChecks))

  /** True once a transaction of this instance has observed the realm's retention row. */
  private[jdbc] def isEnrolled: Boolean = enrolled.get()
  private val issuer = new BrowserCapabilityScope[P]
  private val retention = new JdbcBrowserRetention(realm, namespace, limits.retention, vault, () => now(), reservedClockSource.getOrElse(source))
  private val runner = existingRunner.getOrElse(new JdbcTransactionExecutor[F](source, blockingContext))
  private val durableClock = new JdbcBrowserClock(
    reservedClockSource.getOrElse(source),
    realm,
    namespace,
    clock,
    exclusiveClockWriter = ownership == BrowserOwnership.ExclusiveScope
  )
  // With concurrent checks, a daemon thread renews the clock lease ahead of
  // expiry while observations happen, so checks perform no clock I/O inside
  // their transactions in the normal case. An expired lease still falls back
  // to the caller's own renewal, so the clock source's timeouts stay required.
  // A shared clock writer has no lease to renew: each eligible check takes its own checkpoint.
  private val renewalTask: Option[ScheduledExecutorService] =
    concurrentChecks.filter(_ => ownership == BrowserOwnership.ExclusiveScope).map { _ =>
      val executor = Executors.newSingleThreadScheduledExecutor { runnable =>
        val thread = new Thread(runnable, s"spoonbill-clock-renewal-$realm")
        thread.setDaemon(true)
        thread
      }
      val period = JdbcBrowserClock.RenewAheadPeriod.toMillis
      executor.scheduleWithFixedDelay(
        () =>
          try { durableClock.renewAhead(); () }
          catch { case NonFatal(_) => () },
        period,
        period,
        TimeUnit.MILLISECONDS
      )
      executor
    }

  /** True while the background clock renewal runs. */
  private[jdbc] def renewingInBackground: Boolean = renewalTask.exists(task => !task.isShutdown)
  private val lifecycle        = new Object
  private final case class AdmissionLanes(
    ordinary: DrainGateMachine.State,
    cleanup: DrainGateMachine.State,
    checks: DrainGateMachine.State
  )
  private var lanes = AdmissionLanes(DrainGateMachine.initial, DrainGateMachine.initial, DrainGateMachine.initial)
  // With concurrent checks, checks have their own admission lane, so they never
  // make ungated host calls fail with capacity errors. The lane matches the
  // coordinator's read cap: the setting's cap plus one for maintenance.
  private val checkBudget = concurrentChecks.fold(limits.pendingJobs)(_.maxConcurrentChecks + 1)
  private val ordinaryAdmissionBudget = Some(limits.pendingJobs)
  private val checkAdmissionBudget = Some(checkBudget)
  // Set only when a transaction observes the retention row already present.
  private val enrolled = new AtomicBoolean()
  private val realmKey = s"spoonbill-auth:${realm.length}:$realm$namespace"
  private var closeWaiters     = List.empty[Effect.Promise[Unit]]
  private val maintaining      = new AtomicBoolean()
  private case class OwnedView(binding: Sha256Digest, owner: UUID, epoch: Long)
  private var ownedViews = Map.empty[(String, UUID), OwnedView]
  private val ownedViewLimit = limits.retainedViews.toLong + limits.pendingJobs.toLong
  private[jdbc] def ownedViewCount: Int = lifecycle.synchronized(ownedViews.size)
  private val closing    = new AtomicBoolean()
  private val closed     = Promise[Unit]()

  def accepts(receipt: CommittedAuthentication): Boolean = issuer.owns(receipt)
  private def now(): Instant                             = durableClock.now()
  private def reject(error: OperationError = OperationError.HostDenied): Nothing = throw new OperationProtocolException(
    error
  )
  private def digest(value: BrowserBindingSecret): Sha256Digest = value.digest
  private def digest(value: BrowserSessionToken): Sha256Digest  = value.digest
  // Every stored hash column holds 32 bytes; any other value is a storage fault, never a mismatch.
  private def stored(bytes: Array[Byte]): Sha256Digest =
    Sha256Digest.fromBytes(bytes).fold(_ => reject(OperationError.StorageFailure), identity)
  private def viewOwnership(
    key: ViewKey,
    binding: Sha256Digest,
    epoch: Long,
    owner: Option[UUID]
  ): ViewOwnership =
    (for {
      version <- ViewOwnershipEpoch.fromLong(epoch).toOption
      value <- ViewOwnership.reconstitute(key, binding, version, owner.map(ViewOwnerId.fromUuid))
    } yield value).getOrElse(reject(OperationError.StorageFailure))

  private def ownershipDecision(value: Either[OwnershipError, ViewOwnership]): ViewOwnership =
    value.fold({
      case OwnershipError.EpochExhausted => reject(OperationError.CapacityExceeded)
      case _                            => reject()
    }, identity)

  // The UPDATE's complete fence makes this candidate authoritative only when
  // it still matches storage. A stale release remains a single-statement no-op.
  private def releasedEpoch(key: ViewKey, binding: Sha256Digest, owner: UUID, epoch: Long): Long = {
    val candidate = viewOwnership(key, binding, epoch, Some(owner))
    ownershipDecision(candidate.release(candidate.fence.toOption.get)).epoch.toLong
  }
  // A missing (null) secret is a caller's error: it is refused before any
  // connection is taken, never reported as a storage failure.
  private def present[A](binding: BrowserBindingSecret, token: Option[BrowserSessionToken])(
    body: => F[Either[BrowserFailure, A]]
  ): F[Either[BrowserFailure, A]] =
    if (BrowserSecrets.present(binding, token)) body else F.pure(Left(BrowserFailure.Denied))
  private def sql[A](connection: Connection, text: String)(body: PreparedStatement => A): A =
    Using.resource(connection.prepareStatement(text))(body)
  private def scope(query: PreparedStatement): Unit = { query.setString(1, realm); query.setString(2, namespace) }
  private def realmLock(connection: Connection): Unit =
    sql(connection, "SELECT pg_advisory_xact_lock(hashtextextended(?,0))") { query =>
      query.setString(1, realmKey)
      Using.resource(query.executeQuery())(_.next()); ()
    }
  /** The realm lock in shared mode: checks run beside each other and exclude only writers. */
  private def sharedRealmLock(connection: Connection): Unit =
    sql(connection, "SELECT pg_advisory_xact_lock_shared(hashtextextended(?,0))") { query =>
      query.setString(1, realmKey)
      Using.resource(query.executeQuery())(_.next()); ()
    }
  private def browserError(error: JdbcAuthError): OperationError = error match {
    case JdbcAuthError.Expired                                                  => OperationError.Expired
    case JdbcAuthError.NotFound                                                 => OperationError.NotPrepared
    case JdbcAuthError.StorageFailure                                           => OperationError.StorageFailure
    case JdbcAuthError.ViewCapacityExceeded | JdbcAuthError.GenerationExhausted => OperationError.CapacityExceeded
    case JdbcAuthError.InvalidConfiguration | JdbcAuthError.InvalidViewId       => OperationError.InvalidDefinition
    case JdbcAuthError.TransactionRequired                                      => OperationError.TransactionRequired
    case JdbcAuthError.AlreadyAcknowledged                                      => OperationError.PermitUsed
    case JdbcAuthError.Conflict                                                 => OperationError.CapacityOrConflict
    case JdbcAuthError.BindingMismatch | JdbcAuthError.Revoked | JdbcAuthError.StaleGeneration |
        JdbcAuthError.StaleViewFence | JdbcAuthError.HostDenied => OperationError.HostDenied
  }
  private def failure(value: TransactionFailure): BrowserFailure = value match {
    case TransactionFailure.Rejected(OperationError.Expired)                                   => BrowserFailure.Expired
    case TransactionFailure.Rejected(OperationError.NotPrepared)                               => BrowserFailure.Missing
    case TransactionFailure.Rejected(OperationError.PermitUsed | OperationError.EvidenceUsed)  => BrowserFailure.Used
    case TransactionFailure.Rejected(OperationError.CapacityExceeded)                          => BrowserFailure.Capacity
    case TransactionFailure.Rejected(OperationError.ScopeClosed)                               => BrowserFailure.Closed
    case TransactionFailure.Rejected(OperationError.HostDenied | OperationError.ForeignPermit) => BrowserFailure.Denied
    case other                                                                                 => BrowserFailure.Settlement(other)
  }
  private def pureRequired[A](value: Either[BrowserCeremonyError, A]): A = value.fold(
    {
      case BrowserCeremonyError.Expired => reject(OperationError.Expired)
      case BrowserCeremonyError.Used    => reject(OperationError.PermitUsed)
      case BrowserCeremonyError.Denied  => reject()
    },
    identity
  )

  /** Admission lanes: cleanup is reserved, and checks have their own budget when concurrent. */
  private enum Lane { case Ordinary, Cleanup, Check }
  private def laneState(lane: Lane): DrainGateMachine.State = lane match {
    case Lane.Ordinary => lanes.ordinary
    case Lane.Cleanup  => lanes.cleanup
    case Lane.Check    => lanes.checks
  }
  /** The caller holds lifecycle, so all lane closure and waiter ownership remain atomic. */
  private def updateLane(lane: Lane, state: DrainGateMachine.State): Unit = {
    lanes = lane match {
      case Lane.Ordinary => lanes.copy(ordinary = state)
      case Lane.Cleanup  => lanes.copy(cleanup = state)
      case Lane.Check    => lanes.copy(checks = state)
    }
  }
  private def allDrained: Boolean =
    DrainGateMachine.drained(lanes.ordinary) && DrainGateMachine.drained(lanes.cleanup) &&
      DrainGateMachine.drained(lanes.checks)

  private def finish(lane: Lane): Unit = {
    val waiters = lifecycle.synchronized {
      updateLane(lane, DrainGateMachine.finished(laneState(lane)))
      if (allDrained) {
        val result = closeWaiters; closeWaiters = Nil; result
      } else Nil
    }
    waiters.foreach(_(Right(())))
  }
  private def owned[A](
    lane: Lane = Lane.Ordinary
  )(body: => F[Either[TransactionFailure, A]]): F[Either[TransactionFailure, A]] =
    F.uncancelable {
      F.flatMap(F.delay(lifecycle.synchronized {
        val before = laneState(lane)
        val budget = lane match {
          case Lane.Ordinary | Lane.Cleanup => ordinaryAdmissionBudget
          case Lane.Check                  => checkAdmissionBudget
        }
        DrainGateMachine.admission(before, budget) match {
          case DrainGateMachine.Admission.Closed => Some(OperationError.ScopeClosed)
          case DrainGateMachine.Admission.AtCapacity => Some(OperationError.CapacityExceeded)
          case DrainGateMachine.Admission.Accepted =>
            updateLane(lane, DrainGateMachine.entered(before))
            None
        }
      })) {
        case Some(error) => F.pure(Left(TransactionFailure.Rejected(error)))
        case None =>
          val released        = new AtomicBoolean()
          def release(): Unit = if (released.compareAndSet(false, true)) finish(lane)
          F.recoverF(F.map(F.delayAsync(body)) { result =>
            release(); result
          }) { case NonFatal(error) =>
            release(); F.fail(error)
          }
      }
    }
  private def transaction[A](body: Connection => A): F[Either[TransactionFailure, A]] = {
    val evaluated = new AtomicBoolean()
    runner.transact { connection =>
      if (!evaluated.compareAndSet(false, true)) reject(OperationError.PermitUsed)
      if (connection.getAutoCommit) reject(OperationError.TransactionRequired)
      try {
        realmLock(connection)
        // Enrollment is known only once a transaction observes the row already
        // present: an insert may still roll back with this transaction.
        if (retention.enable(connection)) enrolled.set(true)
        body(connection)
      } catch { case error: JdbcAuthException => reject(browserError(error.error)) }
    }
  }
  private def run[A](body: Connection => A): F[Either[BrowserFailure, A]] =
    F.map(owned()(transaction(body)))(_.left.map(failure))

  /** True when an abort's cause is a PostgreSQL deadlock (SQLSTATE 40P01). */
  private def deadlock(error: Throwable): Boolean = error match {
    case sql: SQLException       => sql.getSQLState == "40P01"
    case auth: JdbcAuthException => Option(auth.getCause).exists(deadlock)
    case _                       => false
  }

  /**
   * One transaction attempt of a check. A deadlock abort lets the check run
   * once more only while the attempt is replayable: no host callback that may
   * write, such as the held host's accepted hook, has started in it.
   */
  private final class CheckAttempt {
    private val started = new AtomicBoolean()
    def nonReplayable(): Unit = started.set(true)
    def replayable: Boolean   = !started.get()
  }

  /**
   * A check's transaction. Without the concurrent-checks setting, until the
   * realm is known to be enrolled, or when the caller chose the exclusive mode
   * before opening it, it is the exclusive transaction above. Otherwise it
   * takes the realm lock in shared mode, so checks run beside each other and
   * exclude only writers, skips enrollment, and retries once after a deadlock
   * abort that the runner reports as a settled rollback of a replayable
   * attempt. An unresolved commit, any other failure, or an attempt whose host
   * callback had started is never retried.
   */
  private def readTransaction[A](shared: Boolean)(body: (Connection, Option[CheckAttempt]) => A): F[Either[TransactionFailure, A]] =
    if (!shared || concurrentChecks.isEmpty || !enrolled.get()) transaction(body(_, None))
    else {
      def attempt: F[(Either[TransactionFailure, A], Boolean)] = {
        val evaluated = new AtomicBoolean()
        val aborted   = new AtomicBoolean()
        val check     = new CheckAttempt
        F.map(runner.transact { connection =>
          if (!evaluated.compareAndSet(false, true)) reject(OperationError.PermitUsed)
          if (connection.getAutoCommit) reject(OperationError.TransactionRequired)
          try { sharedRealmLock(connection); body(connection, Some(check)) }
          catch {
            case error: JdbcAuthException =>
              if (deadlock(error)) aborted.set(true)
              reject(browserError(error.error))
            case error: SQLException if deadlock(error) =>
              aborted.set(true)
              throw error
          }
        })(result => (result, aborted.get() && check.replayable))
      }
      F.flatMap(attempt) {
        case (Left(TransactionFailure.Rejected(_) | TransactionFailure.RolledBack), true) => F.map(attempt)(_._1)
        case (result, _)                                                                 => F.pure(result)
      }
    }
  private def readRun[A](shared: Boolean)(body: (Connection, Option[CheckAttempt]) => A): F[Either[BrowserFailure, A]] =
    F.map(owned(if (concurrentChecks.isDefined) Lane.Check else Lane.Ordinary)(readTransaction(shared)(body)))(
      _.left.map(failure)
    )

  /**
   * Whether a check of this view may take the shared realm lock. An
   * ExclusiveScope provider's checks may, as before. With SharedViews, only an
   * eligible check of an authenticated view may: the one that resolves the
   * host once and decides at one checkpoint. Every other check, and every
   * writer, stays exclusive.
   */
  private def sharedCheck(view: BrowserView[P]): Boolean =
    ownership == BrowserOwnership.ExclusiveScope || (heldHost.nonEmpty && heldEligible(view))

  /** Retry only pure admission after a separately settled pressure cleanup. */
  private def admission[A](body: Connection => A): F[Either[BrowserFailure, A]] =
    F.flatMap(run(body)) {
      case Left(BrowserFailure.Capacity) =>
        F.flatMap(run(connection => reap(connection, pressure = true))) {
          case Right(true) => run(body)
          case Right(false) => F.pure(Left(BrowserFailure.Capacity))
          case Left(error) => F.pure(Left(error))
        }
      case result => F.pure(result)
    }

  private val authorization = new HostSessionAuthorization[HostPrincipal[P]] {
    def authorize(connection: Connection, sessionId: UUID, time: Instant): Option[HostPrincipal[P]] =
      host.resolve(connection, sessionId, time).filter(value => time.isBefore(value.expiresAt))
  }
  private val hooks = new HostSessionHooks {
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
        AND c.cookie_namespace=m.namespace AND c.completion_id=m.attempt AND s.realm=c.realm
        AND s.cookie_namespace=c.cookie_namespace AND s.token_hash=c.token_hash AND c.host_completion_id=? AND s.host_session_id=?"""
      ) { query =>
        scope(query); query.setObject(3, completionId); query.setObject(4, sessionId); query.executeUpdate(); ()
      }
    }
  }
  private val browser =
    new JdbcBrowserSessions(source, realm, namespace, () => now(), hooks, limits.activeViewsPerBinding, managedLifecycle = true)

  /** Explicit deployment migration; never run implicitly from a request. */
  def initialize(connection: Connection): Unit = {
    durableClock.initialize(connection)
    browser.initialize(connection)
    schema.foreach(text => Using.resource(connection.createStatement())(_.executeUpdate(text)))
    retention.initialize(connection)
  }

  /**
   * Restricted bookkeeping for the publication capability: one realm-locked
   * transaction without a view authority check, in the cleanup lane for
   * maintenance claims and the ordinary lane for request-path reconciliation.
   */
  private[jdbc] def bookkeeping[A](cleanup: Boolean)(body: (Connection, Instant) => A): F[Either[TransactionFailure, A]] =
    owned(if (cleanup) Lane.Cleanup else Lane.Ordinary)(transaction(connection => body(connection, now())))

  /** Check committed loss before this transaction stages any ownership changes. */
  private def reconcileOwnedViews(connection: Connection): Unit = {
    // A peer can expire or retire ownership while this process remains alive.
    // Do not let its local cleanup bookkeeping become a new retained-history cap.
    val candidates = lifecycle.synchronized(ownedViews.toVector)
    if (candidates.nonEmpty) {
      // One bounded query, not a round trip for every active connection.
      val owners = connection.createArrayOf("uuid", candidates.map(_._1._2).distinct.map(_.asInstanceOf[AnyRef]).toArray)
      val current = try sql(connection,
        "SELECT view_id,owner_id,epoch FROM spoonbill_browser_view WHERE realm=? AND cookie_namespace=? AND owner_id=ANY(?)") { query =>
        scope(query); query.setArray(3, owners)
        Using.resource(query.executeQuery()) { rows =>
          val result = Set.newBuilder[(String, UUID, Long)]
          while (rows.next()) result += ((rows.getString(1), rows.getObject(2, classOf[UUID]), rows.getLong(3)))
          result.result()
        }
      } finally owners.free()
      lifecycle.synchronized {
        candidates.foreach { case (id @ (viewId, owner), value) =>
          if (!current((viewId, owner, value.epoch)) && ownedViews.get(id).contains(value)) ownedViews -= id
        }
      }
    }
  }

  private def reap(connection: Connection, pressure: Boolean = false): Boolean = {
    val time = now()
    if (!retention.reserveSweep(time, pressure)) return false
    retention.reap(connection, time)
    true
  }

  private def touchBinding(connection: Connection, binding: BrowserBindingSecret): Unit =
    touchBindingAt(connection, binding, now())
  private def touchBindingAt(
    connection: Connection,
    binding: BrowserBindingSecret,
    time: Instant
  ): Unit = sql(connection,
    "UPDATE spoonbill_browser_slot SET last_seen=GREATEST(last_seen,?) WHERE realm=? AND cookie_namespace=? AND binding_hash=?") { query =>
    query.setTimestamp(1, Timestamp.from(time)); query.setString(2, realm); query.setString(3, namespace)
    query.setBytes(4, digest(binding).bytes); query.executeUpdate(); ()
  }

  private def issueCredential(connection: Connection, prepared: HostSessionPrepared, record: BrowserCeremonyRecord): BrowserSessionToken = {
    // Never accept an already exposed browser cookie as a new host secret.
    val exposed = sql(connection,
      "SELECT 1 FROM spoonbill_browser_session WHERE realm=? AND cookie_namespace=? AND token_hash=?") { query =>
      scope(query); query.setBytes(3, digest(prepared.credential).bytes)
      Using.resource(query.executeQuery())(_.next())
    }
    if (exposed) reject()
    val key = retention.credentialKey(connection)
    try BrowserIssuance.credential(key, prepared.credential, scope, record.bindingKey, record.completionId)
    finally java.util.Arrays.fill(key, 0.toByte)
  }

  private def count(connection: Connection, table: String, column: String = "namespace"): Long =
    sql(connection, s"SELECT count(*) FROM $table WHERE realm=? AND $column=?") { query =>
      scope(query);
      Using.resource(query.executeQuery()) { rows =>
        rows.next(); rows.getLong(1)
      }
    }

  private def captureIn(
    connection: Connection,
    binding: BrowserBindingSecret,
    token: Option[BrowserSessionToken],
    activate: Boolean,
    generation: Option[Long] = None,
    fence: Option[JdbcViewFence] = None
  ): BrowserIdentity[P] = captureObservedIn(connection, binding, token, activate, generation, fence)._1

  /** captureIn, also returning the fenced view's snapshot revision, read under its lock. */
  private def captureObservedIn(
    connection: Connection,
    binding: BrowserBindingSecret,
    token: Option[BrowserSessionToken],
    activate: Boolean,
    generation: Option[Long],
    fence: Option[JdbcViewFence]
  ): (BrowserIdentity[P], Option[Long]) = {
    val bindingHash = digest(binding)
    if (activate) token.foreach(value => browser.activateIn(connection, digest(value), bindingHash))
    val (decided, revision) = browser.authorizeObservedIn(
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
  private def current(
    connection: Connection,
    view: BrowserView[P],
    held: Boolean = false,
    attempt: Option[CheckAttempt] = None
  ): BrowserIdentity[P] =
    currentObserved(connection, view, held, attempt)._1

  /** One fresh observation of the view, with its snapshot revision read in the same locked view read. */
  private def currentObserved(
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

  /**
   * A host that holds its resolution, when this provider shares views: its
   * authenticated checks then resolve the host once and decide at one instant.
   */
  private val heldHost: Option[JdbcHeldHostSessions[P]] = host match {
    case held: JdbcHeldHostSessions[P] @unchecked if ownership == BrowserOwnership.SharedViews => Some(held)
    case _                                                                                   => None
  }

  /** Decided from the captured view alone, before any host code runs. */
  private def heldEligible(view: BrowserView[P]): Boolean = {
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
  private def heldCurrent(
    connection: Connection,
    view: BrowserView[P],
    held: JdbcHeldHostSessions[P],
    attempt: Option[CheckAttempt]
  ): (BrowserIdentity[P], Long) = {
    val captured = view.identity
    val token    = captured.token.getOrElse(reject())
    val viewKey = BrowserView.key(view.qsid)
    val decided = browser.authorizeHeldIn(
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

  private def renewOwnerLease(connection: Connection, view: String, owner: UUID, epoch: Long): Unit =
    renewOwnerLeaseAt(connection, view, owner, epoch, now())

  private def renewOwnerLeaseAt(connection: Connection, view: String, owner: UUID, epoch: Long, time: Instant): Unit = {
    val renewed = sql(connection,
      """UPDATE spoonbill_browser_view SET last_seen=GREATEST(last_seen,?) WHERE realm=? AND cookie_namespace=?
      AND view_id=? AND owner_id=? AND epoch=? AND last_seen>?""") { query =>
      query.setTimestamp(1, Timestamp.from(time)); query.setString(2, realm); query.setString(3, namespace)
      query.setString(4, view); query.setObject(5, owner); query.setLong(6, epoch)
      query.setTimestamp(7, Timestamp.from(time.minusSeconds(limits.retention.idleViewSeconds)))
      query.executeUpdate()
    }
    if (renewed != 1) reject(OperationError.Expired)
  }

  override def inspectPrincipal(binding: BrowserBindingSecret, token: Option[BrowserSessionToken])(using
    Effect[F]
  ): F[Either[BrowserFailure, Option[P]]] =
    present(binding, token)(readRun(ownership == BrowserOwnership.ExclusiveScope) { (connection, _) =>
    val exists = sql(
      connection,
      "SELECT 1 FROM spoonbill_browser_slot WHERE realm=? AND cookie_namespace=? AND binding_hash=?"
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
        "SELECT 1 FROM spoonbill_browser_slot WHERE realm=? AND cookie_namespace=? AND binding_hash=?"
      ) { query =>
        scope(query); query.setBytes(3, digest(binding).bytes); Using.resource(query.executeQuery())(_.next())
      }
      if (!exists) {
        if (count(connection, "spoonbill_browser_slot", "cookie_namespace") >= limits.retainedBindings)
          reject(OperationError.CapacityExceeded)
        val anonymous = sql(connection,
          "SELECT count(*) FROM spoonbill_browser_slot WHERE realm=? AND cookie_namespace=? AND current_session_id IS NULL") { query =>
          scope(query); Using.resource(query.executeQuery()) { rows => rows.next(); rows.getLong(1) }
        }
        if (anonymous >= limits.anonymousBindings) reject(OperationError.CapacityExceeded)
        sql(
          connection,
          "INSERT INTO spoonbill_browser_slot(realm,cookie_namespace,binding_hash,generation,last_seen) VALUES (?,?,?,?,?)"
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

  private case class ClaimAdmission(epoch: ViewOwnershipEpoch, unownedSince: Option[Instant])

  private case class ClaimState(
    identity: BrowserIdentity[P],
    key: ViewKey,
    previous: Option[ViewOwnership],
    unownedSince: Option[Instant]
  ) {
    def admission: Option[ClaimAdmission] = previous.map(value => ClaimAdmission(value.epoch, unownedSince))
  }

  private def claimState(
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
      WHERE realm=? AND cookie_namespace=? AND view_id=? FOR UPDATE"""
    ) { query =>
      scope(query); query.setString(3, key.value)
      Using.resource(query.executeQuery()) { rows =>
        if (!rows.next()) (None, None)
        else {
          val current = viewOwnership(key, stored(rows.getBytes(1)), rows.getLong(2),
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
  override def registerView(identity: BrowserIdentity[P], qsid: Qsid)(using
    Effect[F]
  ): F[Either[BrowserFailure, Unit]] =
    admission { connection =>
      val state = claimState(connection, identity, qsid, existingOnly = false)
      if (state.previous.isEmpty) {
        if (count(connection, "spoonbill_browser_view", "cookie_namespace") >= limits.retainedViews)
          reject(OperationError.CapacityExceeded)
        // A reservation owns no fence: its first acquisition reaches the
        // raised floor, including the final epoch. V4 requires epoch > 0, so
        // the default floor 1 retains the first registered claim at epoch 2.
        val reservedEpoch = ViewOwnershipEpoch.fromLong(math.max(1L, retention.viewFloor(connection) - 1L))
          .fold(_ => reject(OperationError.StorageFailure), value => value)
        val registered = ViewOwnership.create(state.key, digest(identity.binding), reservedEpoch)
        sql(
          connection,
          """INSERT INTO spoonbill_browser_view(realm,cookie_namespace,view_id,binding_hash,owner_id,epoch,last_seen)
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

  private def claimIn(
    connection: Connection,
    state: ClaimState,
    connectionId: ConnectionId,
    qsid: Qsid
  ): BrowserView[P] = {
    val ClaimState(identity, key, previous, _) = state
    if (previous.exists(_.epoch.next.isLeft)) reject(OperationError.CapacityExceeded)
    if (previous.isEmpty && count(connection, "spoonbill_browser_view", "cookie_namespace") >= limits.retainedViews)
      reject(OperationError.CapacityExceeded)
    if (!previous.exists(_.owner.nonEmpty)) {
      val active = sql(
        connection,
        "SELECT count(*) FROM spoonbill_browser_view WHERE realm=? AND cookie_namespace=? AND binding_hash=? AND owner_id IS NOT NULL"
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
      ownedViews += (key.value -> owner) -> OwnedView(acquired.binding, owner, epoch)
    }
    sql(
      connection,
      """INSERT INTO spoonbill_browser_view(realm,cookie_namespace,view_id,binding_hash,owner_id,epoch,last_seen)
      VALUES (?,?,?,?,?,?,?) ON CONFLICT(realm,cookie_namespace,view_id) DO UPDATE SET owner_id=EXCLUDED.owner_id,epoch=EXCLUDED.epoch,last_seen=EXCLUDED.last_seen"""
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
  override def guardedWriteObservations: Option[BrowserWriteObservations[F, P]] = Some(writeObservations)
  private object writeObservations extends BrowserWriteObservations[F, P] {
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
  override def admitOutput[A](view: BrowserView[P], output: A)(using Effect[F]): F[Either[BrowserFailure, A]] =
    readRun(sharedCheck(view)) { (connection, attempt) =>
      current(connection, view, held = true, attempt); output
    }

  override def admitOutputIf[A](view: BrowserView[P], output: A)(allowed: BrowserIdentity[P] => Boolean)(using
    Effect[F]
  ): F[Either[BrowserFailure, A]] = readRun(sharedCheck(view)) { (connection, attempt) =>
    if (!allowed(current(connection, view, held = true, attempt))) reject()
    output
  }

  /**
   * Protected host writes recheck the exact captured authority inside their own
   * transaction. No execution authority is recovered from a ceremony ID.
   */
  def transact[A](view: BrowserView[P])(body: Tx => A): F[Either[TransactionFailure, A]] = owned() {
    transaction { connection =>
      current(connection, view, held = true); withHostTransaction(connection)(body)
    }
  }

  /**
   * Recover explicitly selected, non-sensitive presentation under the current
   * authenticated view's durable authority and owner fence. Anonymous views
   * have no snapshot session. project and restore must be pure, nonblocking
   * transformations; restore overlays presentation onto freshly authorized
   * state and must not replace its authority or current business results.
   * Format decoders and compatibility conversions must likewise be pure and
   * bounded because reading may hold the provider transaction's locks. An
   * incompatible schema fails without replacing the stored projection.
   */
  def projectedSnapshots[S, D](
    format: spoonbill.snapshot.SnapshotFormat[D],
    project: S => D,
    restore: (S, D) => S
  ): BrowserView[P] => Option[spoonbill.snapshot.ViewSnapshotSession[F, S]] =
    JdbcBrowserSnapshots.projected(this, format, project, restore)

  /**
   * projectedSnapshots whose queued top-level write skips an unchanged
   * projection. The coordinator pairs the session with this provider's
   * guarded write observation: one fresh check that also reads the view's
   * snapshot revision. When that revision is the session's expected revision
   * and the candidate's encoded bytes equal those of the session's last
   * acknowledged write, the write saves nothing; otherwise it saves those
   * bytes once, with the expected revision, and a revision conflict fails the
   * write. A restored projection has no confirmed copy, so its first write
   * saves. The session's public commit always performs the ordinary fenced
   * save, also for an owner that has lost the view. A session wrapped by
   * application code keeps the ordinary path. Selecting projectedSnapshots
   * restores ordinary guarded saves.
   */
  def projectedSnapshotsIfChanged[S, D](
    format: spoonbill.snapshot.SnapshotFormat[D],
    project: S => D,
    restore: (S, D) => S
  ): BrowserView[P] => Option[spoonbill.snapshot.ViewSnapshotSession[F, S]] =
    JdbcBrowserSnapshots.projectedIfChanged(this, format, project, restore)

  /**
   * The optional publication capability for reference-backed snapshots: this
   * provider publishes payload references under its view fences, and a payload
   * adapter stores the bytes elsewhere. Compose it with
   * spoonbill.recovery.PayloadRecovery.projectedWithPayloads; inline
   * projectedSnapshots stays the default. Requires the V7 migration.
   */
  def snapshotReferences(
    settings: spoonbill.recovery.SnapshotReferenceSettings = spoonbill.recovery.SnapshotReferenceSettings()
  ): spoonbill.recovery.SnapshotReferenceSupport[F, P] = new JdbcSnapshotReferences(this, settings)

  /**
   * Explicit administrative observation, never part of request authorization.
   * Counts share one authoritative transaction; applications control who may
   * see them. Local in-flight resources are bounded separately by pendingJobs.
   */
  override def capacity(using Effect[F]): F[Either[BrowserFailure, Option[BrowserPersistenceUsage]]] =
    F.map(owned() {
      // Do not acquire the realm lock for an unsampled observation. The
      // independently committed reservation also survives a failed sample.
      F.flatMap(F.blocking(retention.reserveCapacity(now()))(blockingContext)) {
        case true => transaction[Option[BrowserPersistenceUsage]](connection => Some(usageIn(connection)))
        case false => F.pure[Either[TransactionFailure, Option[BrowserPersistenceUsage]]](Right(None))
      }
    })(_.left.map(failure))

  def usage(): F[Either[TransactionFailure, BrowserPersistenceUsage]] = owned() {
    transaction(usageIn)
  }

  private def usageIn(connection: Connection): BrowserPersistenceUsage = {
      def views(active: Boolean): Long = sql(
        connection,
        "SELECT count(*) FROM spoonbill_browser_view WHERE realm=? AND cookie_namespace=?" +
          (if (active) " AND owner_id IS NOT NULL" else "")
      ) { query =>
        scope(query)
        Using.resource(query.executeQuery()) { rows =>
          rows.next(); rows.getLong(1)
        }
      }
      def maximum(table: String, namespaceColumn: String, condition: String): Long = sql(
        connection,
        s"""SELECT COALESCE(MAX(amount),0) FROM (SELECT count(*) AS amount FROM $table
        WHERE realm=? AND $namespaceColumn=? $condition GROUP BY binding_hash) AS bindings"""
      ) { query =>
        scope(query)
        Using.resource(query.executeQuery()) { rows =>
          rows.next(); rows.getLong(1)
        }
      }
      BrowserPersistenceUsage(
        count(connection, "spoonbill_browser_slot", "cookie_namespace"),
        views(active = false),
        views(active = true),
        count(connection, "spoonbill_auth_ceremony"),
        count(connection, "spoonbill_auth_material"),
        maximum("spoonbill_browser_view", "cookie_namespace", "AND owner_id IS NOT NULL"),
        maximum("spoonbill_auth_ceremony", "namespace", ""),
        limits,
        sql(connection, "SELECT count(*) FROM spoonbill_browser_slot WHERE realm=? AND cookie_namespace=? AND current_session_id IS NULL") { query =>
          scope(query); Using.resource(query.executeQuery()) { rows => rows.next(); rows.getLong(1) }
        }
      )
  }

  /**
   * Bounded administrative discovery; identifiers are lookup metadata only. A
   * page is current at its transaction boundary, not a lease for later work.
   */
  def ownedViewPage(
    after: Option[String] = None,
    limit: Int = 100
  ): F[Either[TransactionFailure, BrowserOwnedViewPage]] = owned() {
    transaction { connection =>
      if (
        limit <= 0 || limit > 1000 || after
          .exists(value => value.isEmpty || value.length > 192 || !value.forall(c => c >= ' ' && c <= '~'))
      ) reject(OperationError.InvalidDefinition)
      val found = sql(
        connection,
        """SELECT view_id,owner_id,epoch FROM spoonbill_browser_view
        WHERE realm=? AND cookie_namespace=? AND owner_id IS NOT NULL AND view_id>?
        ORDER BY view_id LIMIT ?"""
      ) { query =>
        scope(query); query.setString(3, after.getOrElse("")); query.setInt(4, limit + 1)
        Using.resource(query.executeQuery()) { rows =>
          val result = Vector.newBuilder[BrowserOwnedView]
          while (rows.next())
            result += BrowserOwnedView(
              scope,
              rows.getString(1),
              rows.getObject(2, classOf[UUID]),
              ViewOwnershipEpoch.fromLong(rows.getLong(3)).fold(_ => reject(OperationError.StorageFailure), identity)
            )
          result.result()
        }
      }
      val page = found.take(limit)
      BrowserOwnedViewPage(page, Option.when(found.size > limit)(page.last.viewId))
    }
  }

  /**
   * Privileged, explicit retirement of one observed owner. The host callback
   * must authorize the administrator using this transaction (and may audit the
   * attempt); false or a thrown rejection rolls all writes back. Target
   * metadata is never sufficient authorization. Returning false means its fence
   * was no longer current. A successful retirement retains the snapshot and
   * permanent view row while advancing the epoch when possible; at the final
   * epoch it still clears ownership. It does not reclaim history capacity.
   */
  def retireView(target: BrowserOwnedView)(authorize: Tx => Boolean): F[Either[TransactionFailure, Boolean]] =
    F.map(owned(Lane.Cleanup) {
      transaction { connection =>
        if (
          target.scope != scope || target.viewId.isEmpty || target.viewId.length > 192 ||
          !target.viewId.forall(c => c >= ' ' && c <= '~') || target.epoch.toLong <= 0
        )
          reject(OperationError.InvalidDefinition)
        if (!withHostTransaction(connection)(authorize)) reject()
        val observed = sql(
          connection,
          """SELECT view_id,binding_hash,epoch,owner_id FROM spoonbill_browser_view WHERE realm=? AND cookie_namespace=?
          AND view_id=? AND owner_id=? AND epoch=? FOR UPDATE"""
        ) { query =>
          scope(query); query.setString(3, target.viewId); query.setObject(4, target.ownerId)
          query.setLong(5, target.epoch.toLong)
          Using.resource(query.executeQuery()) { rows =>
            if (rows.next()) Some((rows.getString(1), stored(rows.getBytes(2)), rows.getLong(3),
              rows.getObject(4, classOf[UUID]))) else None
          }
        }
        observed match {
          case None => false
          case Some((id, binding, currentEpoch, owner)) =>
            // Adopted low-level rows may predate canonical ViewKey IDs. Keep
            // their retirement supported without inventing a domain key.
            val nextEpoch = ViewKey.parse(id) match {
              case Some(key) => releasedEpoch(key, binding, owner, currentEpoch)
              case None     => if (currentEpoch < Long.MaxValue) currentEpoch + 1 else currentEpoch
            }
            sql(
              connection,
              """UPDATE spoonbill_browser_view SET owner_id=NULL,epoch=?,last_seen=? WHERE realm=? AND cookie_namespace=?
              AND view_id=? AND owner_id=? AND epoch=?"""
            ) { query =>
              query.setLong(1, nextEpoch); query.setTimestamp(2, Timestamp.from(now()))
              query.setString(3, realm); query.setString(4, namespace)
              query.setString(5, target.viewId); query.setObject(6, target.ownerId); query.setLong(7, currentEpoch)
              if (query.executeUpdate() != 1) reject(OperationError.StorageFailure)
              true
            }
        }
      }
    }) { result =>
      if (result == Right(true)) lifecycle.synchronized {
        val key = target.viewId -> target.ownerId
        if (ownedViews.get(key).exists(_.epoch == target.epoch.toLong)) ownedViews -= key
      }
      result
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
        WHERE realm=? AND cookie_namespace=? AND view_id=? AND binding_hash=? AND owner_id=? AND epoch=?"""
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
    case Left(_)                                                       => throw new JdbcAuthException(JdbcAuthError.StorageFailure)
  }

  private def readCeremony(connection: Connection, id: CeremonyId): BrowserCeremonyRecord =
    sql(
      connection,
      """SELECT attempt,binding_hash,generation,purpose,expires_at,phase,subject_key,credential_version,policy_version,challenge_reference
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
            stored(rows.getBytes(2)),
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
  private def storedChallenge(rows: ResultSet): Option[BrowserChallenge] = {
    val subject    = Option(rows.getString(7))
    val credential = Option(rows.getLong(8)).filterNot(_ => rows.wasNull())
    val policy     = Option(rows.getLong(9)).filterNot(_ => rows.wasNull())
    val reference  = Option(rows.getString(10))
    (subject, credential, policy, reference) match {
      case (None, None, None, None) | (None, Some(0L), Some(0L), None) => None
      case (Some(name), Some(credentialVersion), Some(policyVersion), Some(proof)) =>
        Some(
          Try(BrowserChallenge(name, credentialVersion, policyVersion, proof))
            .getOrElse(reject(OperationError.StorageFailure))
        )
      case _ => reject(OperationError.StorageFailure)
    }
  }
  private def save(connection: Connection, value: BrowserCeremonyRecord): Unit =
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
  private def validate(record: BrowserCeremonyRecord, view: BrowserView[P], purpose: String): Unit =
    pureRequired(record.validate(digest(view.identity.binding), view.identity.generation, purpose, now()))
  private def capability(view: BrowserView[P], record: BrowserCeremonyRecord): BrowserCeremony =
    issuer.ceremony(view, record.id, record.purpose, record.expiresAt, record.challenge)
  private def ceremonyView(value: BrowserCeremony): BrowserView[P] = {
    if (!issuer.owns(value)) reject(OperationError.ForeignPermit)
    value.view.asInstanceOf[BrowserView[P]]
  }

  def begin(view: BrowserView[P], purpose: String): F[Either[BrowserFailure, BrowserCeremony]] = admission(
    beginIn(_, view, purpose)
  )

  private def beginIn(connection: Connection, view: BrowserView[P], purpose: String): BrowserCeremony = {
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
      """INSERT INTO spoonbill_auth_ceremony(realm,namespace,id,attempt,binding_hash,generation,purpose,expires_at,phase)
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
            AND m.attempt=c.attempt AND m.expires_at>? AND m.deliveries<?)))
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

  private val preparation = new BrowserPreparation[F, Direct, Connection, P](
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

  // Captured host-stamp expiries are lossless ISO Instant text in the linkage
  // table. PostgreSQL timestamp rounding must not change identity equality;
  // operational session/completion deadlines retain their timestamp columns.
  private case class Replacement(
    id: CeremonyId,
    binding: Sha256Digest,
    generation: Long,
    predecessor: UUID,
    credential: Sha256Digest,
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

  private val replacementColumns =
    """binding_hash,generation,predecessor_session_id,predecessor_token_hash,subject_key,security_version,
      policy_version,predecessor_expires_at,view_id,owner_id,owner_epoch,connection_id,successor_session_id,
      successor_security_version,successor_policy_version,successor_expires_at,completion_expires_at"""

  private def replacementRow(rows: ResultSet, id: CeremonyId): Replacement = {
    val successor = Option(rows.getObject(13, classOf[UUID]))
    Replacement(
      id,
      stored(rows.getBytes(1)),
      rows.getLong(2),
      rows.getObject(3, classOf[UUID]),
      stored(rows.getBytes(4)),
      HostPrincipalStamp(rows.getString(5), rows.getLong(6), rows.getLong(7), Instant.parse(rows.getString(8))),
      // Every path reads the row here, so a view id that is no key, or an
      // owner epoch below 1, which no fence has, fails the same on all.
      ViewKey.parse(rows.getString(9)).getOrElse(reject(OperationError.StorageFailure)),
      rows.getObject(10, classOf[UUID]),
      Some(rows.getLong(11)).filter(_ >= 1).getOrElse(reject(OperationError.StorageFailure)),
      rows.getObject(12, classOf[UUID]),
      successor,
      successor.map(_ =>
        HostPrincipalStamp(
          rows.getString(5),
          rows.getLong(14),
          rows.getLong(15),
          Instant.parse(rows.getString(16))
        )
      ),
      Option(rows.getTimestamp(17)).map(_.toInstant)
    )
  }

  private def replacement(connection: Connection, id: CeremonyId): Option[Replacement] = sql(
    connection,
    s"""SELECT $replacementColumns
      FROM spoonbill_browser_replacement WHERE realm=? AND namespace=? AND ceremony_id=?"""
  ) { query =>
    scope(query); query.setObject(3, id.value)
    Using.resource(query.executeQuery()) { rows =>
      Option.when(rows.next())(replacementRow(rows, id))
    }
  }
  private def requireOrdinary(connection: Connection, id: CeremonyId): Unit =
    if (replacement(connection, id).nonEmpty) reject()
  private def requiredReplacement(connection: Connection, id: CeremonyId): Replacement =
    replacement(connection, id).getOrElse(reject())
  private def replacementView(ceremony: BrowserReplacementCeremony): BrowserView[P] = {
    if (!issuer.owns(ceremony)) reject(OperationError.ForeignPermit)
    ceremony.view.asInstanceOf[BrowserView[P]]
  }
  private def matchReplacement(value: Replacement, view: BrowserView[P]): Unit =
    if (
      !issuer.owns(view) || value.authority != view.identity.authorityStamp ||
      !view.identity.token.map(digest).contains(value.credential) || value.view != view.qsid.viewKey ||
      value.owner != view.ownerId || value.epoch != view.epoch || value.connection.toString != view.connectionId.toString
    ) reject()
  private def replacementStructure(connection: Connection, value: Replacement, checkOwner: Boolean): BrowserSlot = {
    val current = browser.slot(connection, value.binding).getOrElse(reject())
    if (!current.holds(value.generation, Some(value.predecessor))) reject()
    if (checkOwner) {
      sql(
        connection,
        """SELECT binding_hash,owner_id,epoch FROM spoonbill_browser_view
      WHERE realm=? AND cookie_namespace=? AND view_id=? FOR UPDATE"""
      ) { query =>
        scope(query); query.setString(3, value.view.value)
        Using.resource(query.executeQuery()) { rows =>
          if (
            !rows.next() || stored(rows.getBytes(1)) != value.binding ||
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
  private def requireReplacementOwnerLease(connection: Connection, value: Replacement): Unit = sql(connection,
    """SELECT binding_hash,owner_id,epoch,last_seen FROM spoonbill_browser_view
    WHERE realm=? AND cookie_namespace=? AND view_id=?""") { query =>
    scope(query); query.setString(3, value.view.value)
    Using.resource(query.executeQuery()) { rows =>
      if (!rows.next() || stored(rows.getBytes(1)) != value.binding ||
        rows.getObject(2, classOf[UUID]) != value.owner || rows.getLong(3) != value.epoch) reject()
      if (!now().isBefore(rows.getTimestamp(4).toInstant.plusSeconds(limits.retention.idleViewSeconds)))
        reject(OperationError.Expired)
    }
  }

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

  private val replacementPreparation = new BrowserReplacementPreparation[F, Direct, Connection, P](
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
        WHERE realm=? AND cookie_namespace=? AND host_session_id=? AND token_hash=?"""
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
      browser.prepareNew(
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
        WHERE realm=? AND cookie_namespace=? AND host_session_id=? AND token_hash=? AND NOT revoked"""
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
      val plaintext = credential.reveal.getBytes(UTF_8)
      val encrypted =
        try
          Array(1.toByte) ++ vault.seal(
            plaintext,
            replacementAssociated(record.completionId, captured.binding, prepared.sessionId)
          )
        finally java.util.Arrays.fill(plaintext, 0.toByte)
      sql(
        connection,
        "INSERT INTO spoonbill_auth_material(realm,namespace,attempt,payload,deliveries,expires_at) VALUES (?,?,?,?,0,?)"
      ) { query =>
        scope(query); query.setObject(3, record.completionId); query.setBytes(4, encrypted);
        query.setTimestamp(5, Timestamp.from(deadline)); query.executeUpdate()
      }
      validate(record, view, ceremony.purpose)
      if (!now().isBefore(deadline)) reject(OperationError.Expired)
      save(connection, pureRequired(record.committed)); record.completionId
    }
  }

  private def replacementAssociated(attempt: UUID, binding: Sha256Digest, successor: UUID): Array[Byte] =
    "replacement:v1:".getBytes(UTF_8) ++ associated(attempt, binding) ++ successor.toString.getBytes(UTF_8)

  private def replacementRequestRecord(
    connection: Connection,
    request: BrowserReplacementRequest
  ): (BrowserCeremonyRecord, Replacement) = {
    val id = request.ceremonyId.getOrElse(
      sql(
        connection,
        """SELECT r.ceremony_id FROM spoonbill_browser_replacement r
      JOIN spoonbill_browser_slot s ON s.realm=r.realm AND s.cookie_namespace=r.namespace AND s.binding_hash=r.binding_hash
      WHERE r.realm=? AND r.namespace=? AND r.binding_hash=? AND r.successor_session_id IS NOT NULL AND
      ((r.generation=s.generation AND r.predecessor_session_id=s.current_session_id) OR
       (s.generation>0 AND r.generation=s.generation-1 AND r.successor_session_id=s.current_session_id
         AND EXISTS (SELECT 1 FROM spoonbill_browser_session b
         WHERE b.realm=r.realm AND b.cookie_namespace=r.namespace AND b.host_session_id=r.successor_session_id
         AND NOT b.revoked AND b.active_generation=s.generation AND b.token_hash=?)))"""
      ) { query =>
        scope(query); query.setBytes(3, digest(request.binding).bytes)
        query.setBytes(4, request.token.map(token => digest(token).bytes).orNull)
        Using.resource(query.executeQuery()) { rows =>
          if (!rows.next()) reject(OperationError.NotPrepared)
          val found = CeremonyId(rows.getObject(1, classOf[UUID]))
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
          WHERE s.realm=r.realm AND s.cookie_namespace=r.namespace AND s.host_session_id=r.successor_session_id)
        FROM spoonbill_browser_replacement r WHERE r.realm=? AND r.namespace=? AND r.ceremony_id=?"""
    ) { query =>
      scope(query); query.setObject(3, id.value)
      Using.resource(query.executeQuery()) { rows =>
        if (!rows.next()) reject(OperationError.NotPrepared)
        (replacementRow(rows, id), Option(rows.getBytes(18)).map(stored))
      }
    }
    if (captured.binding != digest(request.binding)) reject()
    if (request.token.map(digest).exists(hash => hash != captured.credential && !successorCredential.contains(hash)))
      reject()
    (record, captured)
  }

  private case class ReplacementSession(
    credential: Sha256Digest,
    binding: Sha256Digest,
    originGeneration: Long,
    activeGeneration: Option[Long],
    revoked: Boolean,
    expiresAt: Instant,
    material: Option[(Int, Instant)]
  )

  private def replacementSession(
    connection: Connection,
    successor: UUID,
    completion: UUID
  ): ReplacementSession =
    sql(
      connection,
      """SELECT s.token_hash,s.binding_hash,s.origin_generation,s.active_generation,s.revoked,s.expires_at,
          m.deliveries,m.expires_at
        FROM spoonbill_browser_session s LEFT JOIN spoonbill_auth_material m
          ON m.realm=s.realm AND m.namespace=s.cookie_namespace AND m.attempt=? AND s.active_generation IS NULL
        WHERE s.realm=? AND s.cookie_namespace=? AND s.host_session_id=?"""
    ) { query =>
      query.setObject(1, completion); query.setString(2, realm); query.setString(3, namespace)
      query.setObject(4, successor)
      Using.resource(query.executeQuery()) { rows =>
        if (!rows.next()) reject()
        ReplacementSession(
          stored(rows.getBytes(1)),
          stored(rows.getBytes(2)),
          rows.getLong(3),
          Option(rows.getObject(4, classOf[java.lang.Long])).map(_.longValue),
          rows.getBoolean(5),
          rows.getTimestamp(6).toInstant,
          Option(rows.getTimestamp(8)).map(expiry => (rows.getInt(7), expiry.toInstant))
        )
      }
    }

  private def replacementRecoveryIn(
    connection: Connection,
    request: BrowserReplacementRequest,
    reconcile: Boolean
  ): (BrowserReplacementRecovery, Boolean) = {
    val (record, captured) = replacementRequestRecord(connection, request)
    val supplied           = request.token.map(digest)
    if (record.phase != BrowserCeremonyPhase.Committed) {
      // Negative recovery is still bound to the captured slot generation and
      // predecessor. Logout cannot authorize a stale request to reconcile it.
      // No host authorization or physical-owner grant is needed for this fence.
      replacementStructure(connection, captured, checkOwner = false)
      if (reconcile) save(connection, record.reconciled)
      (BrowserReplacementRecovery.NotCommitted, false)
    } else {
      val successor = captured.successor.getOrElse(reject())
      host.resolve(connection, successor, now()) // Acquire host locks before the slot.
      val current = browser.slot(connection, captured.binding).getOrElse(reject())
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
        current.generation,
        current.current,
        current.replacement,
        currentSuccessor,
        supplied,
        row.material.exists { case (_, expiry) => time.isBefore(expiry) },
        row.material.fold(0) { case (deliveries, _) => limits.maxDeliveries - deliveries },
        time
      ))
      BrowserReplacementRecovery.fromAvailability(available, issuer.replacementDelivery(request, record.completionId))
    }
  }
  def recoverReplacement(request: BrowserReplacementRequest): F[Either[BrowserFailure, BrowserReplacementRecovery]] =
    run(connection => replacementRecoveryIn(connection, request, reconcile = true)._1)
  def replacementPending(request: BrowserReplacementRequest): F[Either[BrowserFailure, Boolean]] =
    run { connection =>
      try replacementRecoveryIn(connection, request, reconcile = false)._2
      catch { case error: OperationProtocolException if error.error == OperationError.NotPrepared => false }
    }

  def deliverReplacement(
    request: BrowserReplacementRequest,
    delivery: BrowserReplacementDelivery
  ): F[Either[BrowserFailure, BrowserSessionToken]] = run { connection =>
    if (!issuer.consumeReplacementDelivery(delivery, request)) reject()
    replacementRecoveryIn(connection, request, reconcile = false)._1 match {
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
      """SELECT 1 FROM spoonbill_browser_session WHERE realm=? AND cookie_namespace=?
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
      JOIN spoonbill_browser_completion c ON c.realm=a.realm AND c.cookie_namespace=a.namespace AND c.completion_id=a.attempt
      WHERE r.realm=? AND r.namespace=? AND r.successor_session_id=? AND a.phase='Committed' AND c.acknowledged_at IS NOT NULL"""
        ) { query =>
          scope(query); query.setObject(3, successor)
          Using.resource(query.executeQuery()) { rows =>
            if (!rows.next()) reject()
            val expected =
              HostPrincipalStamp(rows.getString(2), rows.getLong(3), rows.getLong(4), Instant.parse(rows.getString(5)))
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
      browser.prepareNew(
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
      val plaintext = credential.reveal.getBytes(UTF_8)
      val ciphertext =
        try vault.seal(plaintext, associated(record.completionId, record.bindingKey))
        finally java.util.Arrays.fill(plaintext, 0.toByte)
      sql(
        connection,
        "INSERT INTO spoonbill_auth_material(realm,namespace,attempt,payload,deliveries,expires_at) VALUES (?,?,?,?,0,?)"
      ) { query =>
        scope(query); query.setObject(3, record.completionId); query.setBytes(4, ciphertext);
        query.setTimestamp(5, Timestamp.from(deadline)); query.executeUpdate()
      }
      validate(record, view, ceremony.purpose)
      save(connection, pureRequired(record.committed))
      record.completionId
    }
  }

  def recover(view: BrowserView[P], id: CeremonyId): F[Either[BrowserFailure, BrowserRecovery]] = run { connection =>
    val record = readCeremony(connection, id)
    requireOrdinary(connection, id)
    if (record.phase == BrowserCeremonyPhase.Committed) {
      val prepared = sql(
        connection,
        """SELECT s.host_session_id,s.expires_at,c.expires_at,m.expires_at,m.deliveries
        FROM spoonbill_browser_completion c JOIN spoonbill_browser_session s
          ON s.realm=c.realm AND s.cookie_namespace=c.cookie_namespace AND s.token_hash=c.token_hash
        JOIN spoonbill_auth_material m ON m.realm=c.realm AND m.namespace=c.cookie_namespace AND m.attempt=c.completion_id
        WHERE c.realm=? AND c.cookie_namespace=? AND c.completion_id=? AND c.acknowledged_at IS NULL AND NOT s.revoked"""
      ) { query =>
        scope(query); query.setObject(3, record.completionId)
        Using.resource(query.executeQuery()) { rows =>
          if (!rows.next()) reject(OperationError.Expired)
          (
            rows.getObject(1, classOf[UUID]),
            Vector(rows.getTimestamp(2).toInstant, rows.getTimestamp(3).toInstant, rows.getTimestamp(4).toInstant),
            rows.getInt(5)
          )
        }
      }
      val principal = host.resolve(connection, prepared._1, now()).getOrElse(reject())
      val time      = now()
      if (
        prepared._2.exists(deadline => !time.isBefore(deadline)) || !time.isBefore(
          principal.expiresAt
        ) || prepared._3 >= limits.maxDeliveries
      )
        reject(OperationError.Expired)
    }
    current(connection, view)
    validate(record, view, record.purpose)
    val next = record.reconciled
    if (next.phase == BrowserCeremonyPhase.Committed) BrowserRecovery.Committed(issuer.committed(record.completionId))
    else { save(connection, next); BrowserRecovery.NotCommitted }
  }

  private def associated(attempt: UUID, binding: Sha256Digest): Array[Byte] =
    s"${realm.length}:$realm${namespace.length}:$namespace$attempt:".getBytes(UTF_8) ++ binding.bytes

  def deliver(
    completionId: UUID,
    binding: BrowserBindingSecret
  ): F[Option[BrowserSessionToken]] = F.map(present(binding, None)(run { connection =>
    val replacementId = sql(
      connection,
      """SELECT r.ceremony_id FROM spoonbill_browser_replacement r
      JOIN spoonbill_auth_ceremony c ON c.realm=r.realm AND c.namespace=r.namespace AND c.id=r.ceremony_id
      WHERE c.realm=? AND c.namespace=? AND c.attempt=?"""
    ) { query =>
      scope(query); query.setObject(3, completionId)
      Using.resource(query.executeQuery()) { rows =>
        if (rows.next()) Some(CeremonyId(rows.getObject(1, classOf[UUID]))) else None
      }
    }
    replacementId.foreach { id =>
      val request = new BrowserReplacementRequest(binding, None, Some(id))
      replacementRecoveryIn(connection, request, reconcile = false)._1 match {
        case BrowserReplacementRecovery.Deliver(value) if value.completionId == completionId => ()
        case _                                                                               => reject()
      }
    }
    deliverIn(connection, completionId, binding, replacementOnly = replacementId.nonEmpty)
  }))(_.toOption)

  private def deliverIn(
    connection: Connection,
    completionId: UUID,
    binding: BrowserBindingSecret,
    replacementOnly: Boolean
  ): BrowserSessionToken = {
    val recordId =
      sql(connection, "SELECT id FROM spoonbill_auth_ceremony WHERE realm=? AND namespace=? AND attempt=?") { query =>
        scope(query); query.setObject(3, completionId)
        Using.resource(query.executeQuery()) { rows =>
          if (!rows.next()) reject(OperationError.NotPrepared); CeremonyId(rows.getObject(1, classOf[UUID]))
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
      AND s.cookie_namespace=c.cookie_namespace AND s.token_hash=c.token_hash
      WHERE c.realm=? AND c.cookie_namespace=? AND c.completion_id=?"""
    ) { query =>
      scope(query); query.setObject(3, completionId)
      Using.resource(query.executeQuery()) { rows =>
        if (!rows.next()) reject(OperationError.NotPrepared)
        (
          rows.getObject(1, classOf[UUID]),
          stored(rows.getBytes(2)),
          rows.getTimestamp(3).toInstant,
          rows.getTimestamp(4).toInstant,
          rows.getTimestamp(5) != null || rows.getBoolean(6)
        )
      }
    }
    val principal = host.resolve(connection, tokenRow._1, now()).getOrElse(reject())
    val current = browser.slot(connection, digest(binding)).getOrElse(reject())
    val time = now()
    if (current.replacement != replacementRecord.map(_.id) ||
      replacementRecord.exists(row => !row.successor.contains(tokenRow._1))) reject()
    pureRequired(record.validate(digest(binding), current.generation, record.purpose, time))
    if (
      tokenRow._5 || !time.isBefore(tokenRow._3) || !time.isBefore(tokenRow._4) || !time.isBefore(principal.expiresAt)
    ) reject(OperationError.Expired)
    val encrypted = sql(
      connection,
      "SELECT payload,deliveries,expires_at FROM spoonbill_auth_material WHERE realm=? AND namespace=? AND attempt=? FOR UPDATE"
    ) { query =>
      scope(query); query.setObject(3, completionId)
      Using.resource(query.executeQuery()) { rows =>
        if (!rows.next()) reject(OperationError.NotPrepared)
        if (rows.getInt(2) >= limits.maxDeliveries || !time.isBefore(rows.getTimestamp(3).toInstant))
          reject(OperationError.Expired)
        rows.getBytes(1) -> (rows.getInt(2) + 1)
      }
    }
    val plaintext = replacementRecord match {
      case None => vault.open(encrypted._1, associated(completionId, record.bindingKey))
      case Some(value) =>
        if (encrypted._1.headOption != Some(1.toByte)) reject()
        vault.open(
          encrypted._1.drop(1),
          replacementAssociated(completionId, record.bindingKey, value.successor.getOrElse(reject()))
        )
    }
    val credential =
      try {
        // The token hashes its text once, when it is parsed.
        val token = BrowserSessionToken.fromString(new String(plaintext, UTF_8)).fold(_ => reject(), identity)
        if (token.digest != tokenRow._2) reject()
        token
      } finally java.util.Arrays.fill(plaintext, 0.toByte)
    if (encrypted._2 >= limits.maxDeliveries)
      sql(connection, "DELETE FROM spoonbill_auth_material WHERE realm=? AND namespace=? AND attempt=?") { query =>
        scope(query); query.setObject(3, completionId); query.executeUpdate()
      }
    else
      sql(connection, "UPDATE spoonbill_auth_material SET deliveries=? WHERE realm=? AND namespace=? AND attempt=?") {
        query =>
          query.setInt(1, encrypted._2); query.setString(2, realm); query.setString(3, namespace);
          query.setObject(4, completionId); query.executeUpdate()
      }
    credential
  }

  def logout(
    binding: BrowserBindingSecret,
    token: Option[BrowserSessionToken]
  ): F[Either[BrowserFailure, Unit]] = present(binding, token)(run { connection =>
    browser.logoutIn(connection, digest(binding))
    sql(
      connection,
      """DELETE FROM spoonbill_auth_material m USING spoonbill_auth_ceremony c
      WHERE m.realm=? AND m.namespace=? AND c.realm=m.realm AND c.namespace=m.namespace AND c.attempt=m.attempt AND c.binding_hash=?"""
    ) { query =>
      scope(query); query.setBytes(3, digest(binding).bytes); query.executeUpdate(); ()
    }
  })

  private val slotRetiresMaterial =
    """b.realm=s.realm AND b.cookie_namespace=s.cookie_namespace AND b.binding_hash=s.binding_hash
      AND (m.expires_at<=? OR c.expires_at<=? OR s.expires_at<=? OR s.revoked
        OR c.acknowledged_at IS NOT NULL OR b.generation<>s.origin_generation)"""

  private def bindRetirementCutoff(query: PreparedStatement, cutoff: Instant): Unit = {
    scope(query)
    val timestamp = Timestamp.from(cutoff)
    (3 to 5).foreach(index => query.setTimestamp(index, timestamp))
  }

  private def retire(connection: Connection, time: Instant): Unit = sql(
    connection,
    s"""DELETE FROM spoonbill_auth_material m
      USING spoonbill_browser_completion c,spoonbill_browser_session s,spoonbill_browser_slot b
      WHERE m.realm=? AND m.namespace=? AND c.realm=m.realm AND c.cookie_namespace=m.namespace AND c.completion_id=m.attempt
      AND s.realm=c.realm AND s.cookie_namespace=c.cookie_namespace AND s.token_hash=c.token_hash
      AND $slotRetiresMaterial"""
  ) { query =>
    bindRetirementCutoff(query, time)
    query.executeUpdate()
    ()
  }

  private def retireMaintenanceMaterial(connection: Connection, cutoff: Instant): Unit = {
    val candidates = sql(
      connection,
      s"""SELECT m.attempt,s.host_session_id FROM spoonbill_auth_material m
      JOIN spoonbill_browser_completion c ON c.realm=m.realm AND c.cookie_namespace=m.namespace AND c.completion_id=m.attempt
      JOIN spoonbill_browser_session s ON s.realm=c.realm AND s.cookie_namespace=c.cookie_namespace AND s.token_hash=c.token_hash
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
      sql(connection, "DELETE FROM spoonbill_auth_material WHERE realm=? AND namespace=? AND attempt=?") { query =>
        scope(query); query.setObject(3, attempt); query.executeUpdate()
      }
    }
  }
  def maintenance(): F[Unit] = F.flatMap(F.delay(maintaining.compareAndSet(false, true))) {
    case false => F.unit
    case true =>
      F.recoverF(F.map(owned(Lane.Cleanup)(transaction { connection =>
        reconcileOwnedViews(connection)
        retireMaintenanceMaterial(connection, now())
        reap(connection)
      })) { result =>
        maintaining.set(false)
        result match {
          case Right(_) | Left(TransactionFailure.Rejected(OperationError.ScopeClosed)) => ()
          case Left(_)                                                                  => throw new JdbcAuthException(JdbcAuthError.StorageFailure)
        }
      }) { case NonFatal(error) => maintaining.set(false); F.fail(error) }
  }
  def close(): F[Unit] = F.uncancelable {
    renewalTask.foreach(_.shutdownNow())
    val drained = F.promise[Unit] { callback =>
      val finished = lifecycle.synchronized {
        lanes = AdmissionLanes(DrainGateMachine.close(lanes.ordinary), DrainGateMachine.close(lanes.cleanup),
          DrainGateMachine.close(lanes.checks))
        if (allDrained) true
        else { closeWaiters = callback :: closeWaiters; false }
      }
      if (finished) callback(Right(()))
    }
    F.flatMap(drained) { _ =>
      F.flatMap(F.delay(closing.compareAndSet(false, true))) {
        case false =>
          F.promise(callback => closed.future.onComplete(value => callback(value.toEither))(ExecutionContext.parasitic))
        case true =>
          F.recoverF(F.map(F.blocking {
            val retained = lifecycle.synchronized(ownedViews)
            if (retained.nonEmpty)
              JdbcTransactions
                .run[JdbcAuthError, Unit](source, JdbcAuthError.StorageFailure, JdbcAuthError.StorageFailure) {
                  connection =>
                    realmLock(connection)
                    retained.foreach { case ((id, _), value) =>
                      val key = ViewKey.parse(id).getOrElse(reject(OperationError.StorageFailure))
                      val nextEpoch = releasedEpoch(key, value.binding, value.owner, value.epoch)
                      sql(
                        connection,
                        """UPDATE spoonbill_browser_view SET owner_id=NULL,epoch=?
                  WHERE realm=? AND cookie_namespace=? AND view_id=? AND binding_hash=? AND owner_id=? AND epoch=?"""
                      ) { query =>
                        query.setLong(1, nextEpoch); query.setString(2, realm); query.setString(3, namespace)
                        query.setString(4, id); query.setBytes(5, value.binding.bytes)
                        query.setObject(6, value.owner); query.setLong(7, value.epoch); query.executeUpdate()
                      }
                    }
                    Right(())
                }
                .fold(error => throw new JdbcAuthException(error), identity)
          }(blockingContext)) { _ =>
            lifecycle.synchronized { ownedViews = Map.empty }
            issuer.close(); closed.trySuccess(()); ()
          }) { case NonFatal(error) =>
            issuer.close(); closed.tryFailure(error); F.fail(error)
          }
      }
    }
  }

  private val schema = Vector(
    """CREATE TABLE IF NOT EXISTS spoonbill_auth_ceremony (
      realm VARCHAR(96) NOT NULL, namespace VARCHAR(96) NOT NULL, id UUID NOT NULL, attempt UUID NOT NULL,
      binding_hash BYTEA NOT NULL CHECK(octet_length(binding_hash)=32), generation BIGINT NOT NULL CHECK(generation>=0),
      purpose VARCHAR(96) NOT NULL, expires_at TIMESTAMP WITH TIME ZONE NOT NULL,
      phase VARCHAR(16) NOT NULL CHECK(phase IN ('Begun','Challenged','Admitted','Committed','NotCommitted')),
      subject_key VARCHAR(256), credential_version BIGINT, policy_version BIGINT, challenge_reference VARCHAR(256),
      PRIMARY KEY(realm,namespace,id), UNIQUE(realm,namespace,attempt))""",
    """CREATE INDEX IF NOT EXISTS spoonbill_auth_ceremony_binding ON spoonbill_auth_ceremony(realm,namespace,binding_hash)""",
    """CREATE TABLE IF NOT EXISTS spoonbill_auth_material (
      realm VARCHAR(96) NOT NULL, namespace VARCHAR(96) NOT NULL, attempt UUID NOT NULL, payload BYTEA NOT NULL,
      deliveries INTEGER NOT NULL CHECK(deliveries>=0), expires_at TIMESTAMP WITH TIME ZONE NOT NULL,
      PRIMARY KEY(realm,namespace,attempt), FOREIGN KEY(realm,namespace,attempt)
        REFERENCES spoonbill_auth_ceremony(realm,namespace,attempt))"""
  )
}

object JdbcBrowserPersistence {

  /**
   * A SharedViews provider whose eligible checks run concurrently. A check of
   * a view captured as authenticated, through authorize, output admission or a
   * guarded write observation, takes the realm lock in shared mode once the
   * realm is enrolled; it resolves the held host once and takes one short
   * row-locked clock checkpoint on checks.clockSource. Enrollment, every other
   * check and every writer, including takeover, logout, snapshot saves and host
   * transactions, keep the exclusive realm lock, so nodes without this opt-in
   * stay ordered against these checks. The coordinator runs checks in read
   * turns keyed by the browser binding, at most checks.maxConcurrentChecks at
   * once plus one for maintenance.
   *
   * The host must be safe for concurrent calls and lock its rows in one global
   * order before the framework's slot and view locks. A check aborted by a
   * PostgreSQL deadlock is retried once, only while its accepted hook has not
   * started. Size the main pool and the blocking executor for the cap plus
   * maintenance and one writer, give the reserved clock source its own
   * capacity, and bound connection acquisition, statement, lock and socket
   * waits on both.
   */
  def sharedViewsWithConcurrentChecks[F[_], P](
    source: DataSource,
    blockingContext: ExecutionContext,
    realm: String,
    namespace: String,
    clock: () => Instant,
    host: JdbcHeldHostSessions[P],
    vault: CredentialVault,
    checks: JdbcConcurrentChecks,
    limits: BrowserPersistenceLimits = BrowserPersistenceLimits(),
    existingRunner: Option[TransactionExecutor[F, Direct, Connection]] = None,
    newId: () => UUID = () => UUID.randomUUID()
  )(using Effect[F]): JdbcBrowserPersistence[F, P] =
    new JdbcBrowserPersistence(source, blockingContext, realm, namespace, clock, host, vault,
      BrowserOwnership.SharedViews, limits, existingRunner, None, newId, Some(checks), sharedConcurrentChecks = true)
}

/**
 * The JDBC provider's opt-in to concurrent authority checks. The coordinator
 * then runs checks in concurrent read turns, keyed by the browser binding, at
 * most maxConcurrentChecks at once plus one for maintenance, under the realm
 * lock in shared mode; writers keep the exclusive lock. clockSource is the
 * reserved clock connection source, so a check that commits a clock checkpoint
 * never needs a second main-pool connection while it holds one; bound its own
 * pool, statement, lock and socket timeouts. Size the main pool for the cap
 * plus one, plus one exclusive writer. Hosts must make resolve safe for
 * concurrent calls and lock host rows in one global order. The provider's
 * concurrentChecks parameter refuses SharedViews ownership; such a provider
 * opts in through JdbcBrowserPersistence.sharedViewsWithConcurrentChecks.
 */
final case class JdbcConcurrentChecks(clockSource: DataSource, maxConcurrentChecks: Int) {
  require(maxConcurrentChecks > 0, "maxConcurrentChecks must be positive")
}
