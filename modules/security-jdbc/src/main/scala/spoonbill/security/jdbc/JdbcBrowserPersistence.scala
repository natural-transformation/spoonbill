package spoonbill.security.jdbc

import java.sql.{Connection, SQLException}
import java.time.Instant
import java.util.UUID
import javax.sql.DataSource
import scala.concurrent.ExecutionContext
import scala.util.Using
import spoonbill.core.auth.{BrowserChallenge, BrowserContinuation, BrowserOwnedView, BrowserOwnedViewPage, BrowserPersistenceLimits, BrowserPersistenceUsage, BrowserProviderCapabilities, BrowserProviderScope, CeremonyId}
import spoonbill.Qsid
import spoonbill.auth.*
import spoonbill.effect.Effect
import spoonbill.security.CredentialVault
import spoonbill.core.security.Identifiers.ConnectionId
import spoonbill.security.transaction.*
import spoonbill.server.{BrowserBindingSecret, BrowserSessionToken}

/**
 * Generic durable browser authority, with no account model or proof verifier.
 * Host proof consumption, session creation and audit join the same preparation
 * transaction as the browser session, ceremony outcome and encrypted delivery.
 * The original ceremony row is also the admission/recovery fence; no operation
 * execution ledger or reusable execution authority is created by login.
 *
 * Locks are realm admission -> ceremony -> host -> slot -> view. A transaction advisory lock
 * serializes writers and capacity checks within a realm. Eligible concurrent
 * checks share that lock. Callers of transact acquire host locks inside its callback. The explicit durable clock uses an independent reserved connection
 * and therefore survives domain rollback and process restart. The ownership mode
 * selects the host resolution contract and optional check concurrency.
 */
final class JdbcBrowserPersistence[F[_], P](
  source: DataSource,
  blockingContext: ExecutionContext,
  val realm: String,
  val namespace: String,
  clock: () => Instant,
  mode: JdbcOwnershipMode[P],
  vault: CredentialVault,
  limits: BrowserPersistenceLimits = BrowserPersistenceLimits(),
  existingRunner: Option[TransactionExecutor[F, Direct, Connection]] = None,
  clockSource: Option[DataSource] = None,
  newId: () => UUID = () => UUID.randomUUID()
)(using F: Effect[F])
    extends ReplacementBrowserPersistence[F, Direct, P] {
  require(BrowserProviderScope.parse(realm, namespace).isRight, "Invalid browser provider scope")
  require(
    mode.concurrentChecks.forall(setting => clockSource.forall(_ eq setting.clockSource)),
    "Concurrent checks name the reserved clock source; do not pass a different clockSource"
  )
  private val context = new JdbcBrowserContext(source, blockingContext, realm, namespace, clock, mode, vault, limits, clockSource, newId)
  private def now(): Instant = context.now()
  private def reject(error: OperationError = OperationError.HostDenied): Nothing = context.reject(error)

  final class Transaction private[JdbcBrowserPersistence] (raw: Connection) {
    private val thread = Thread.currentThread()
    private var active = true
    def connection: Connection = {
      if (!active || Thread.currentThread() != thread) reject(OperationError.ScopeClosed)
      raw
    }
    def now: Instant = {
      connection
      try JdbcBrowserPersistence.this.now()
      catch { case error: JdbcAuthException => reject(error.error) }
    }
    private[JdbcBrowserPersistence] def close(): Unit = active = false
  }
  type Tx = Transaction
  val replacement: Option[BrowserReplacementCapability[F, P]] = Some(this)

  private def withHostTransaction[A](connection: Connection)(body: Tx => A): A = {
    val tx = new Transaction(connection)
    try body(tx)
    finally tx.close()
  }
  private val execution = new JdbcBrowserExecution(context, existingRunner)
  private val hostTransaction = new JdbcBrowserHostTransaction[Tx] {
    def apply[A](connection: Connection)(body: Tx => A): A = withHostTransaction(connection)(body)
  }
  private val administration = new JdbcBrowserAdministration(context, execution, hostTransaction)
  private val authority = new JdbcBrowserViewAuthority(context, execution, administration.reconcileOwnedViews)
  private val store = new JdbcCeremonyStore(context, authority)
  private val delivery = new JdbcBrowserDelivery(context, execution, store)
  private val ceremonies = new JdbcCeremonyOperations(context, execution, authority, store, delivery, hostTransaction)
  private val replacements = new JdbcReplacementOperations(context, execution, authority, store, delivery, ceremonies, hostTransaction)
  def scope: BrowserProviderScope = context.scope
  def capabilities: BrowserProviderCapabilities = context.capabilities
  override def checkConcurrency: Option[BrowserCheckConcurrency] = context.checkConcurrency

  /** True once a transaction of this instance has observed the realm's retention row. */
  private[jdbc] def isEnrolled: Boolean = context.isEnrolled

  /** True while the background clock renewal runs. */
  private[jdbc] def renewingInBackground: Boolean = execution.renewingInBackground
  private[jdbc] def ownedViewCount: Int = context.ownedViewCount

  /** Admitted operations that have not finished their lane yet; `close()` waits for them. */
  private[jdbc] def admittedOperations: Int = context.lifecycle.synchronized {
    import spoonbill.effect.DrainGateMachine.count
    count(context.lanes.ordinary) + count(context.lanes.cleanup) + count(context.lanes.checks)
  }

  def accepts(receipt: CommittedAuthentication): Boolean = context.accepts(receipt)

  /** Create a fresh V8 schema; existing installations must apply the versioned migrations first. */
  @throws[SQLException]
  def initialize(connection: Connection): Unit = {
    requireCurrentSchema(connection)
    context.durableClock.initialize(connection)
    JdbcBrowserPersistence.initializeSessions(connection)
    schema.foreach(text => Using.resource(connection.createStatement())(_.executeUpdate(text)))
    context.retention.initialize(connection)
  }

  private def requireCurrentSchema(connection: Connection): Unit = {
    // Resolve each unqualified name exactly as the runtime SQL does, including
    // tables later in search_path. Check every table before executing any DDL.
    val columns = Vector(
      "spoonbill_browser_slot" -> "cookie_namespace",
      "spoonbill_browser_session" -> "cookie_namespace",
      "spoonbill_browser_completion" -> "cookie_namespace",
      "spoonbill_browser_view" -> "cookie_namespace",
      "spoonbill_view_snapshot" -> "cookie_namespace",
      "spoonbill_snapshot_reference" -> "cookie_namespace",
      "spoonbill_snapshot_read_pin" -> "cookie_namespace",
      "spoonbill_auth_ceremony" -> "attempt",
      "spoonbill_auth_material" -> "attempt"
    )
    columns.foreach { case (table, legacy) =>
      Using.resource(connection.prepareStatement(
        "SELECT attname FROM pg_attribute WHERE attrelid=to_regclass(?) AND attnum>0 AND NOT attisdropped"
      )) { query =>
        query.setString(1, table)
        val names = Using.resource(query.executeQuery()) { rows =>
          val result = Set.newBuilder[String]
          while (rows.next()) result += rows.getString(1)
          result.result()
        }
        val current = if (legacy == "attempt") "completion_id" else "namespace"
        if (names.nonEmpty && (names.contains(legacy) || !names.contains(current)))
          throw new SQLException(
            s"$table requires the V8 schema: drain all serving instances and apply " +
              "spoonbill/migrations/postgresql/V8__normalize_browser_auth_columns.sql " +
              "(apply any missing V4–V7 migrations first); initialize does not upgrade existing storage",
            "55000"
          )
      }
    }
  }

  /**
   * Restricted bookkeeping for the publication capability: one realm-locked
   * transaction without a view authority check, in the cleanup lane for
   * maintenance claims and the ordinary lane for request-path reconciliation.
   */
  private[jdbc] def bookkeeping[A](cleanup: Boolean)(body: (Connection, Instant) => A): F[Either[TransactionFailure, A]] = execution.bookkeeping(cleanup)(body)

  override def inspectPrincipal(binding: BrowserBindingSecret, token: Option[BrowserSessionToken])(using
    Effect[F]
  ): F[Either[BrowserFailure, Option[P]]] = authority.inspectPrincipal(binding, token)

  def capture(
    binding: BrowserBindingSecret,
    token: Option[BrowserSessionToken],
    activate: Boolean
  ): F[Either[BrowserFailure, BrowserIdentity[P]]] = authority.capture(binding, token, activate)

  /**
   * Reserve a server-generated HTTP bootstrap view without taking ownership.
   */
  override def registerView(identity: BrowserIdentity[P], qsid: Qsid)(using
    Effect[F]
  ): F[Either[BrowserFailure, Unit]] = authority.registerView(identity, qsid)

  def claim(
    identity: BrowserIdentity[P],
    qsid: Qsid,
    connectionId: ConnectionId,
    existingOnly: Boolean
  ): F[Either[BrowserFailure, BrowserView[P]]] = authority.claim(identity, qsid, connectionId, existingOnly)

  def authorize(view: BrowserView[P]): F[Either[BrowserFailure, BrowserIdentity[P]]] = authority.authorize(view)

  /**
   * One check of the view, as authorize, that also reads its snapshot revision
   * in the same locked view read. The receipt is issued only after the
   * transaction's acknowledged commit and binds this provider, the view, its
   * owner and its epoch.
   */
  override def guardedWriteObservations: Option[BrowserWriteObservations[F, P]] = authority.guardedWriteObservations

  /**
   * Admit one already materialized output under the same authoritative lock as
   * takeover, logout and host writes. No frame escapes an unknown settlement. A
   * frame admitted before takeover may still arrive afterward in transport.
   */
  override def admitOutput[A](view: BrowserView[P], output: A)(using Effect[F]): F[Either[BrowserFailure, A]] = authority.admitOutput(view, output)

  override def admitOutputIf[A](view: BrowserView[P], output: A)(allowed: BrowserIdentity[P] => Boolean)(using
    Effect[F]
  ): F[Either[BrowserFailure, A]] = authority.admitOutputIf(view, output)(allowed)

  /**
   * Protected host writes recheck the exact captured authority inside their own
   * transaction. No execution authority is recovered from a ceremony ID.
   */
  def transact[A](view: BrowserView[P])(body: Tx => A): F[Either[TransactionFailure, A]] = execution.owned() {
    execution.transaction { connection =>
      authority.current(connection, view, held = true); withHostTransaction(connection)(body)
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
  override def capacity(using Effect[F]): F[Either[BrowserFailure, Option[BrowserPersistenceUsage]]] = administration.capacity

  def usage(): F[Either[TransactionFailure, BrowserPersistenceUsage]] = administration.usage()

  /**
   * Bounded administrative discovery; identifiers are lookup metadata only. A
   * page is current at its transaction boundary, not a lease for later work.
   */
  def ownedViewPage(
    after: Option[String] = None,
    limit: Int = 100
  ): F[Either[TransactionFailure, BrowserOwnedViewPage]] = administration.ownedViewPage(after, limit)

  /**
   * Privileged, explicit retirement of one observed owner. The host callback
   * must authorize the administrator using this transaction (and may audit the
   * attempt); false or a thrown rejection rolls all writes back. Target
   * metadata is never sufficient authorization. Returning false means its fence
   * was no longer current. A successful retirement retains the snapshot and
   * permanent view row while advancing the epoch when possible; at the final
   * epoch it still clears ownership. It does not reclaim history capacity.
   */
  def retireView(target: BrowserOwnedView)(authorize: Tx => Boolean): F[Either[TransactionFailure, Boolean]] = administration.retireView(target)(authorize)

  def release(view: BrowserView[P]): F[Unit] = authority.release(view)

  def begin(view: BrowserView[P], purpose: String): F[Either[BrowserFailure, BrowserCeremony]] = ceremonies.begin(view, purpose)
  def bindChallenge(
    ceremony: BrowserCeremony,
    challenge: BrowserChallenge
  ): F[Either[BrowserFailure, BrowserCeremony]] = ceremonies.bindChallenge(ceremony, challenge)
  def resume(view: BrowserView[P], id: CeremonyId, purpose: String): F[Either[BrowserFailure, BrowserCeremony]] = ceremonies.resume(view, id, purpose)

  def pending(view: BrowserView[P]): F[Either[BrowserFailure, Option[BrowserContinuation]]] = ceremonies.pending(view)

  def beginReplacement(view: BrowserView[P], purpose: String): F[Either[BrowserFailure, BrowserReplacementCeremony]] = replacements.beginReplacement(view, purpose)
  def bindReplacementChallenge(
    ceremony: BrowserReplacementCeremony,
    challenge: BrowserChallenge
  ): F[Either[BrowserFailure, BrowserReplacementCeremony]] = replacements.bindReplacementChallenge(ceremony, challenge)
  def resumeReplacement(
    view: BrowserView[P],
    id: CeremonyId,
    purpose: String
  ): F[Either[BrowserFailure, BrowserReplacementCeremony]] = replacements.resumeReplacement(view, id, purpose)

  def prepareReplacement(ceremony: BrowserReplacementCeremony, invocation: BrowserReplacementInvocation)(
    consume: Tx => HostSessionPrepared
  ): F[Either[TransactionFailure, CommittedReplacement]] = replacements.prepareReplacement(ceremony, invocation)(consume)
  def recoverReplacement(request: BrowserReplacementRequest): F[Either[BrowserFailure, BrowserReplacementRecovery]] = replacements.recoverReplacement(request)
  def replacementPending(request: BrowserReplacementRequest): F[Either[BrowserFailure, Boolean]] = replacements.replacementPending(request)

  def deliverReplacement(
    request: BrowserReplacementRequest,
    delivery: BrowserReplacementDelivery
  ): F[Either[BrowserFailure, BrowserSessionToken]] = replacements.deliverReplacement(request, delivery)
  def admitReplacementCompletion(
    handoff: CommittedReplacement,
    invocation: BrowserReplacementInvocation
  ): F[Either[BrowserFailure, BrowserReplacementControl]] = replacements.admitReplacementCompletion(handoff, invocation)
  def withSuccessorCompletion[A](
    view: BrowserView[P]
  )(body: (Tx, VerifiedSuccessorCompletion) => A): F[Either[TransactionFailure, A]] = replacements.withSuccessorCompletion(view)(body)

  def prepare(
    ceremony: BrowserCeremony
  )(consume: Tx => HostSessionPrepared): F[Either[TransactionFailure, CommittedAuthentication]] = ceremonies.prepare(ceremony)(consume)

  def recover(view: BrowserView[P], id: CeremonyId): F[Either[BrowserFailure, BrowserRecovery]] = ceremonies.recover(view, id)

  def deliver(
    completionId: UUID,
    binding: BrowserBindingSecret
  ): F[Option[BrowserSessionToken]] = delivery.deliver(completionId, binding)

  def logout(
    binding: BrowserBindingSecret,
    token: Option[BrowserSessionToken]
  ): F[Either[BrowserFailure, Unit]] = authority.logout(binding, token)
  def maintenance(): F[Unit] = administration.maintenance(store.retireMaintenanceMaterial)
  def close(): F[Unit] = execution.close()

  private val schema = Vector(
    """CREATE TABLE IF NOT EXISTS spoonbill_auth_ceremony (
      realm VARCHAR(96) NOT NULL, namespace VARCHAR(96) NOT NULL, id UUID NOT NULL, completion_id UUID NOT NULL,
      binding_hash BYTEA NOT NULL CHECK(octet_length(binding_hash)=32), generation BIGINT NOT NULL CHECK(generation>=0),
      purpose VARCHAR(96) NOT NULL, expires_at TIMESTAMP WITH TIME ZONE NOT NULL,
      phase VARCHAR(16) NOT NULL CHECK(phase IN ('Begun','Challenged','Admitted','Committed','NotCommitted')),
      subject_key VARCHAR(256), credential_version BIGINT, policy_version BIGINT, challenge_reference VARCHAR(256),
      PRIMARY KEY(realm,namespace,id), CONSTRAINT spoonbill_auth_ceremony_realm_namespace_completion_id_key UNIQUE(realm,namespace,completion_id))""",
    """CREATE INDEX IF NOT EXISTS spoonbill_auth_ceremony_binding ON spoonbill_auth_ceremony(realm,namespace,binding_hash)""",
    """CREATE TABLE IF NOT EXISTS spoonbill_auth_material (
      realm VARCHAR(96) NOT NULL, namespace VARCHAR(96) NOT NULL, completion_id UUID NOT NULL, payload BYTEA NOT NULL,
      deliveries INTEGER NOT NULL CHECK(deliveries>=0), expires_at TIMESTAMP WITH TIME ZONE NOT NULL,
      PRIMARY KEY(realm,namespace,completion_id), CONSTRAINT spoonbill_auth_material_realm_namespace_completion_id_fkey FOREIGN KEY(realm,namespace,completion_id)
        REFERENCES spoonbill_auth_ceremony(realm,namespace,completion_id))"""
  )
}

/**
 * The JDBC provider's opt-in to concurrent authority checks. The coordinator
 * then runs checks in concurrent read turns, keyed by the browser binding, at
 * most maxConcurrentChecks at once plus one for maintenance, under the realm
 * lock in shared mode; writers keep the exclusive lock. clockSource is the
 * reserved clock connection source, so a check that commits a clock checkpoint
 * never needs a second main-pool connection while it holds one; bound its own
 * pool, statement, lock and socket timeouts. Size the main pool for the cap
 * plus one, plus one exclusive writer. Hosts must support concurrent
 * calls and lock host rows in one global order before framework slot and view locks.
 */
final case class JdbcConcurrentChecks(clockSource: DataSource, maxConcurrentChecks: Int) {
  require(maxConcurrentChecks > 0, "maxConcurrentChecks must be positive")
}

object JdbcBrowserPersistence {

  /** Explicit migration/bootstrap step. Never called implicitly by requests. */
  private[jdbc] def initializeSessions(connection: Connection): Unit = {
    sessionSchema.foreach(sql => Using.resource(connection.createStatement())(_.executeUpdate(sql)))
    JdbcBrowserRetention.initialize(connection)
    // The inline snapshot writer clears the reference pointer column.
    JdbcSnapshotReferences.initialize(connection)
  }

  private val sessionSchema = Vector(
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
