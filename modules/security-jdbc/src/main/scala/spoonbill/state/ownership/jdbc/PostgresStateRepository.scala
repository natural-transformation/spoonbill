package spoonbill.state.ownership.jdbc

import avocet.Id
import java.sql.{Connection, PreparedStatement, ResultSet, SQLException, Types}
import java.util.UUID
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean
import javax.sql.DataSource
import scala.annotation.tailrec
import scala.concurrent.{blocking, ExecutionContext, Future}
import scala.util.Using
import scala.util.control.NonFatal
import spoonbill.core.security.ViewKey
import spoonbill.effect.Effect
import spoonbill.security.jdbc.{JdbcIsolation, JdbcTransactions}
import spoonbill.state.ownership.{GuardedRepository, LeaseRetirement, StateRepository}
import spoonbill.state.ownership.StorageProtocol.*

/** Provision and open page storage in a dedicated PostgreSQL schema.
  * All connections must use the same search path and a writable primary.
  */
object PostgresStateRepository {
  /** Resolve the original operation id on a fresh connection. For a lost
    * provisioning reply, open this store id before attempting a new creation.
    */
  final class Failure(val store: StoreId, val unresolved: Boolean, cause: Throwable)
      extends RuntimeException(if (unresolved) "Unresolved state transaction" else "State transaction failed", cause)
      with StateRepository.CallFailure {
    // The receiver refused a command or clock sample, the namespace
    // disappeared, or the database lacks a required protocol function.
    override def invalidatesLease: Boolean = cause match {
      case sql: SQLException => sql.getSQLState match {
        case "P0001" | "P0002" | "42883" => true
        case _ => false
      }
      case _ => false
    }

    // Retry lock contention, transaction conflicts and interrupted connections.
    // Query cancellation (57014) can be deliberate, so never restart a read or admission for it.
    def retryableBeforeSubmission: Boolean = cause match {
      case sql: SQLException => sql.getSQLState match {
        case "55P03" | "40001" | "40P01" | "08000" | "08001" | "08003" | "08006" | "08007" => true
        case null => sql.isInstanceOf[java.sql.SQLTransientException] || sql.isInstanceOf[java.sql.SQLRecoverableException]
        case _ => false
      }
      case _ => false
    }
  }

  /** The lookup succeeded and no committed row was visible for this store. */
  final class Missing(val store: StoreId) extends RuntimeException("No such state store")

  private final class Refused(val error: SQLException) extends RuntimeException(error)

  // Only an execution error can establish that PostgreSQL refused this statement.
  // A failure decoding rows or closing a statement can follow a successful commit.
  private def execute[A](run: => A): A = try run catch {
    case error: SQLException if Option(error.getSQLState).exists { code =>
      code == "P0001" || code == "P0002" || code == "55P03" || code == "57014" || code.startsWith("42")
    } => throw new Refused(error)
  }

  /** The caller owns the connection, fresh schema and search path. */
  def initialize(connection: Connection): Unit = {
    val resource = "/spoonbill/state/postgresql/ownership.sql"
    val sql =
      Using.resource(scala.io.Source.fromInputStream(getClass.getResourceAsStream(resource), "UTF-8"))(_.mkString)
    Using.resource(connection.createStatement())(_.execute(sql))
    ()
  }

  // A connection can serve several autocommitted statements. End the locked
  // statement before transferring a snapshot or a batch of expiry hints.
  private def withConnection[A](source: DataSource, store: StoreId)(body: Connection => A): A = {
    val connection = try source.getConnection catch { case NonFatal(cause) => throw new Failure(store, false, cause) }
    // ALLOW-VAR: local disposition of this one borrowed connection.
    var settled = false
    try {
      // Enabling autocommit here could commit a previous borrower's work.
      if (!connection.getAutoCommit)
        throw new Failure(store, false, new IllegalStateException("State storage requires autocommit"))
      if (!JdbcIsolation.certified(source)) connection.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED)
      val answer = body(connection)
      settled = true
      answer
    } catch {
      case error: Failure => throw error
      case error: Missing =>
        settled = error.getSuppressed.isEmpty
        throw error
      case refusal: Refused =>
        settled = refusal.getSuppressed.isEmpty
        refusal.getSuppressed.filterNot(_ eq refusal.error).foreach(refusal.error.addSuppressed)
        throw new Failure(store, false, refusal.error)
      case NonFatal(cause) => throw new Failure(store, true, cause)
    } finally JdbcTransactions.dispose(connection, settled)
  }

  private def statement[A](source: DataSource, store: StoreId, sql: String)(body: PreparedStatement => A): A =
    withConnection(source, store)(connection => statement(connection, store, sql)(body))

  private def statement[A](connection: Connection, store: StoreId, sql: String)(body: PreparedStatement => A): A =
    Using.resource(connection.prepareStatement(sql)) { query =>
      query.setObject(1, store.value)
      body(query)
    }

  private def results[A](query: PreparedStatement)(read: ResultSet => A): A =
    Using.resource(execute(query.executeQuery()))(read)

  /** Create an empty namespace. Persist the returned id and reuse it on every host. */
  def create(source: DataSource, limits: Limits): StoreId = {
    val store = StoreId(UUID.randomUUID())
    statement(source, store, """INSERT INTO spoonbill_state_store
      (store_id, lease_for, render_for, commit_within, retry_for, max_instances, max_unclaimed, max_views,
       max_operations, max_nodes, max_bytes, max_renewals, max_releases, namespace_kind)
      VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""") { query =>
      query.setLong(2, limits.leaseFor.value)
      query.setLong(3, limits.renderFor.value)
      query.setLong(4, limits.commitWithin.value)
      query.setLong(5, limits.retryFor.value)
      query.setInt(6, limits.instances)
      query.setInt(7, limits.unclaimed)
      query.setInt(8, limits.views)
      query.setInt(9, limits.operations)
      query.setInt(10, limits.nodesPerPage)
      query.setInt(11, limits.bytesPerPage)
      query.setInt(12, limits.renewals)
      query.setInt(13, limits.releases)
      query.setString(14, limits.namespace.toString)
      require(execute(query.executeUpdate()) == 1)
      store
    }
  }

  // Resolve the versioned signatures in the same statement as the limits.
  // An old schema fails before registration, even for an empty namespace.
  private val openSql = """SELECT *,
    'spoonbill_state_render_v1(uuid,text,bigint,uuid,bigint,bigint,boolean)'::regprocedure,
    'spoonbill_state_source_v1(uuid,text,bigint,uuid,bigint)'::regprocedure,
    'spoonbill_state_retire_v1(uuid,uuid,bigint)'::regprocedure,
    'spoonbill_state_admit_v3(uuid,text,uuid,uuid,bigint,uuid,text,bigint,bigint,bigint,bigint,text,bytea,bigint,bigint)'::regprocedure
    FROM spoonbill_state_store WHERE store_id = ?"""

  /** Open an existing namespace with its stored limits. The caller owns the data source. */
  def open(source: DataSource, store: StoreId): PostgresStateRepository =
    statement(source, store, openSql) { query =>
      results(query) { rows =>
        if (!rows.next()) throw new Missing(store)
        val limits = Limits(
          Millis(rows.getLong("lease_for")), Millis(rows.getLong("render_for")),
          Millis(rows.getLong("commit_within")), Millis(rows.getLong("retry_for")),
          rows.getInt("max_instances"), rows.getInt("max_unclaimed"), rows.getInt("max_views"),
          rows.getInt("max_operations"), rows.getInt("max_nodes"), rows.getInt("max_bytes"),
          rows.getInt("max_renewals"), rows.getInt("max_releases"), Namespace.valueOf(rows.getString("namespace_kind"))
        )
        new PostgresStateRepository(source, store, limits)
      }
    }

  // Keep the entire node address, including the empty address and signed short components.
  private def address(node: Id): String = node.toList.mkString("_")

  private val admissionSql = "SELECT spoonbill_state_admit_v3(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"

  private def bind(query: PreparedStatement, command: Command): Unit = {
    import Command.*
    List(3, 4, 6).foreach(query.setNull(_, Types.OTHER))
    List(5, 8, 9, 10, 11, 14, 15).foreach(query.setNull(_, Types.BIGINT))
    query.setNull(7, Types.VARCHAR)
    query.setNull(12, Types.VARCHAR)
    query.setNull(13, Types.BINARY)

    def lease(value: Lease): Unit = {
      query.setObject(3, value.instance.value)
      query.setObject(4, value.store.value)
      query.setLong(5, value.epoch)
    }
    def page(value: PageRef): Unit = {
      query.setObject(6, value.store.value)
      query.setString(7, value.key.value)
      query.setLong(8, value.generation)
    }
    def render(value: RenderToken): Unit = {
      lease(value.lease)
      page(value.page)
      query.setLong(9, value.reservation.value)
    }
    def owner(value: Owner): Unit = {
      lease(value.lease)
      page(value.page)
      query.setLong(10, value.acquisition)
    }
    def retention(value: Retention): Unit = query.setLong(14, value match {
      case Retention.Discard           => 0L
      case Retention.KeepFor(duration) => duration.value
    })

    val action = command match {
      case Register(instance) =>
        query.setObject(3, instance.value)
        "Register"
      case Renew(value) =>
        lease(value)
        "Renew"
      // Old schemas do not check leases on Reserve or Publish. Use new
      // commands so an old receiver cannot silently accept an unfenced edit.
      case Reserve(instance, key) =>
        lease(instance)
        query.setString(7, key.value)
        "ReserveFor"
      case Publish(token, bytes, freshFor) =>
        render(token)
        query.setBytes(13, bytes.toArray)
        query.setLong(14, freshFor.value)
        "PublishFor"
      case Abort(token) =>
        render(token)
        "Abort"
      case Claim(instance, ref, policy) =>
        lease(instance)
        page(ref)
        retention(policy)
        "Claim"
      case Recover(instance, ref, policy, scope) =>
        lease(instance)
        page(ref)
        retention(policy)
        scope match {
          case RecoveryScope.AllNodes => "Recover"
          case RecoveryScope.RootOnly => "RecoverRoot"
        }
      case AcquireGuarded(instance, ref, expected, policy, provisional) =>
        lease(instance)
        page(ref)
        retention(policy)
        expected match {
          case GuardedSource.Initial            => () // Keep the SQL NULL for a fresh page.
          case GuardedSource.Recovery(revision) => query.setLong(11, revision)
        }
        if (provisional) "AcquireProvisional" else "AcquireGuarded"
      case Confirm(value) =>
        owner(value)
        "Confirm"
      case Write(value, revision, node, bytes) =>
        owner(value)
        query.setLong(11, revision)
        query.setString(12, address(node))
        query.setBytes(13, bytes.toArray)
        "Write"
      case Delete(value, revision, node) =>
        owner(value)
        query.setLong(11, revision)
        query.setString(12, address(node))
        "Delete"
      case Release(value, policy) =>
        owner(value)
        retention(policy)
        "Release"
      case Expire(candidate) => candidate match {
        case ExpiryCandidate.Rendering(token, deadline) =>
          render(token)
          query.setLong(15, deadline)
          "ExpireRendering"
        case ExpiryCandidate.Fresh(ref, deadline) =>
          page(ref)
          query.setLong(15, deadline)
          "ExpireFresh"
        case ExpiryCandidate.Owned(value, revision, deadline) =>
          owner(value)
          query.setLong(11, revision)
          query.setLong(15, deadline)
          "ExpireOwned"
        case ExpiryCandidate.Retained(ref, revision, deadline) =>
          page(ref)
          query.setLong(11, revision)
          query.setLong(15, deadline)
          "ExpireRetained"
      }
    }
    query.setString(2, action)
  }
}

/** Synchronous repository for dedicated workers. PostgreSQL owns the
  * clock, decisions and receipts. Use client for effectful page traffic.
  */
final class PostgresStateRepository private (
  source: DataSource,
  val store: StoreId,
  val limits: Limits
) extends GuardedRepository with LeaseRetirement { self =>
  import PostgresStateRepository.*

  override def storeId: Option[StoreId] = Some(store)

  /** One autocommitted decision. An uncertain reply can be retried with the exact same lease. */
  def retire(lease: Lease): Unit = {
    require(lease != null && lease.store == store, "The retiring lease must belong to this store")
    statement(source, store, "SELECT spoonbill_state_retire_v1(?, ?, ?)") { query =>
      query.setObject(2, lease.instance.value)
      query.setLong(3, lease.epoch)
      results(query)(rows => require(rows.next()))
    }
  }

  /** Supply a dedicated JDBC pool and a separate asynchronous service executor.
    * Both must reject excess work explicitly and stay available through drain.
    */
  def client[F[_]](blockingContext: ExecutionContext, serviceContext: ExecutionContext)(
    using F: Effect[F]
  ): StateRepository[F] = new Client[F](blockingContext, serviceContext, _ => ())

  private final class Client[F[_]](
    blockingContext: ExecutionContext, serviceContext: ExecutionContext, invalidate: Throwable => Unit
  )(using F: Effect[F]) extends StateRepository[F] {
    require(blockingContext != null && serviceContext != null && (blockingContext ne serviceContext))
    require((blockingContext ne ExecutionContext.global) && (blockingContext ne ExecutionContext.parasitic))
    require(serviceContext ne ExecutionContext.parasitic)

    // Future and Cats Effect 2 can run a codec inline on the completing thread.
    // Dispatch the completion itself, including failures. If shutdown rejects it,
    // preserve the actual database outcome without falling back to the JDBC pool.
    private val replies = new ExecutionContext {
      def execute(task: Runnable): Unit =
        try serviceContext.execute(task)
        catch {
          case _: InterruptedException =>
            Thread.currentThread().interrupt()
            ExecutionContext.global.execute(task)
          case NonFatal(_) => ExecutionContext.global.execute(task)
        }
      def reportFailure(error: Throwable): Unit = serviceContext.reportFailure(error)
    }

    // Mark only a refusal at the submission boundary. If the task already
    // started, its actual outcome wins. A refused task can never run later.
    private val submissions = new ExecutionContext {
      def execute(task: Runnable): Unit = {
        val claimed = new AtomicBoolean()
        try blockingContext.execute(() => if (claimed.compareAndSet(false, true)) task.run())
        catch {
          case error: RejectedExecutionException =>
            if (claimed.compareAndSet(false, true)) throw new StateRepository.DispatchRejected(error)
        }
      }
      def reportFailure(error: Throwable): Unit = blockingContext.reportFailure(error)
    }

    override def supervised(stop: Throwable => Unit): StateRepository[F] =
      new Client[F](blockingContext, serviceContext, stop)

    private def call[A](body: => A): F[A] = F.promise { resume =>
      Future(blocking {
        try body
        catch {
          // A cancelled fiber may never observe the reply.
          case error: Failure if error.invalidatesLease =>
            invalidate(error)
            throw error
        }
      })(submissions).onComplete(result => resume(result.toEither))(replies)
    }

    def limits: Limits = self.limits
    override def storeId: Option[StoreId] = self.storeId
    def admit(command: Command): F[Either[Rejection, OperationId]] = call(self.admit(command))
    def commit(operation: OperationId): F[Result] = call(self.commit(operation))
    def cancel(operation: OperationId): F[Result] = call(self.cancel(operation))
    def resolve(operation: OperationId): F[Result] = call(self.resolve(operation))
    def read(owner: Owner, cachedRevision: Option[Long]): F[ReadResult] = call(self.read(owner, cachedRevision))
    def expiredCandidates(limit: Int): F[List[ExpiryCandidate]] = call(self.expiredCandidates(limit))
  }

  def admit(command: Command): Either[Rejection, OperationId] = {
    require(command != null && command.valid)
    command.payloadRejection(limits) match {
      case Some(reason) => Left(reason)
      case None => statement(source, store, admissionSql) { query =>
        bind(query, command)
        results(query) { rows =>
          require(rows.next())
          val id = rows.getLong(1)
          // The adapter normally rejects forbidden payloads first. A stricter
          // receiver signals a policy mismatch with zero and capacity with NULL.
          if (rows.wasNull()) Left(Rejection.Capacity)
          else if (id == 0) Left(Rejection.Stale)
          else Right(OperationId(store, id))
        }
      }
    }
  }

  def commit(operation: OperationId): Result = settle(operation, "commit")
  def cancel(operation: OperationId): Result = settle(operation, "cancel")
  def resolve(operation: OperationId): Result = settle(operation, "resolve")

  private def instance(rows: ResultSet): InstanceId = InstanceId(rows.getObject("instance_id", classOf[UUID]))
  private def page(rows: ResultSet): PageRef =
    PageRef(store, ViewKey.parse(rows.getString("view_key")).get, rows.getLong("generation"))
  private def lease(rows: ResultSet): Lease = Lease(store, instance(rows), rows.getLong("epoch"))
  private def owner(rows: ResultSet, acquisition: Long): Owner =
    Owner(page(rows), lease(rows), acquisition)
  private def revision(rows: ResultSet): Long = {
    val value = rows.getLong("revision")
    require(value > 0)
    value
  }

  private def settle(id: OperationId, mode: String): Result =
    if (id.store != store) Result.Unknown
    else statement(source, store, "SELECT * FROM spoonbill_state_settle(?, ?, ?)") { query =>
      query.setLong(2, id.value)
      query.setString(3, mode)
      results(query) { rows =>
        if (!rows.next()) Result.Unknown
        else {
          val result = rows.getString("outcome") match {
            case "Registered" => Result.Registered(Lease(store, instance(rows), id.value))
            case "Renewed"    => Result.Renewed
            case "Reserved"   => Result.Reserved(RenderToken(page(rows), id, lease(rows)))
            case "Published"  => Result.Published(page(rows))
            case "Claimed"    => Result.Claimed(owner(rows, id.value), revision(rows))
            case "Confirmed"  => Result.Confirmed
            case "Changed"    => Result.Changed(revision(rows))
            case "Released"   => Result.Released
            case "Pending"    => Result.Pending
            case reason       => Result.Rejected(Rejection.valueOf(reason))
          }
          require(!rows.next())
          result
        }
      }
    }

  private def bindOwner(query: PreparedStatement, owner: Owner): Unit = {
    query.setString(2, owner.page.key.value)
    query.setLong(3, owner.page.generation)
    query.setObject(4, owner.lease.instance.value)
    query.setLong(5, owner.lease.epoch)
    query.setLong(6, owner.acquisition)
  }

  def renderRejection(token: RenderToken, published: Boolean): Option[Rejection] =
    if (token.lease.store != store) Some(Rejection.Lost)
    else statement(source, store, "SELECT spoonbill_state_render_v1(?, ?, ?, ?, ?, ?, ?)") { query =>
      query.setString(2, token.page.key.value)
      query.setLong(3, token.page.generation)
      query.setObject(4, token.lease.instance.value)
      query.setLong(5, token.lease.epoch)
      query.setLong(6, token.reservation.value)
      query.setBoolean(7, published)
      results(query) { rows =>
        require(rows.next())
        rows.getString(1) match {
          case "Ready" => None
          case reason  => Some(Rejection.valueOf(reason))
        }
      }
    }

  def observe(lease: Lease, page: PageRef): Option[GuardedSource] =
    if (lease == null || page == null || lease.store != store || page.store != store) None
    else statement(source, store, "SELECT spoonbill_state_source_v1(?, ?, ?, ?, ?)") { query =>
      query.setString(2, page.key.value)
      query.setLong(3, page.generation)
      query.setObject(4, lease.instance.value)
      query.setLong(5, lease.epoch)
      results(query) { rows =>
        require(rows.next())
        val value = rows.getLong(1)
        if (rows.wasNull()) None
        else if (value == 0) Some(GuardedSource.Initial)
        else {
          require(value > 0 && value < Long.MaxValue)
          Some(GuardedSource.Recovery(value))
        }
      }
    }

  def read(owner: Owner, cachedRevision: Option[Long]): ReadResult =
    if (owner.page.store != store || owner.lease.store != store) ReadResult.Lost
    else withConnection(source, store) { connection =>
      val current = statement(connection, store, "SELECT spoonbill_state_current(?, ?, ?, ?, ?, ?)") { query =>
        bindOwner(query, owner)
        results(query) { rows =>
          require(rows.next())
          val value = rows.getLong(1)
          Option.when(!rows.wasNull())(value)
        }
      }
      current match {
        case None                                         => ReadResult.Lost
        case Some(value) if cachedRevision.contains(value) => ReadResult.Unchanged(value)
        case Some(_)                                      => snapshot(connection, owner, cachedRevision)
      }
    }

  // Recheck the full owner and lease in the same committed snapshot as the
  // nodes. A concurrent edit can advance the revision between the two calls.
  private def snapshot(connection: Connection, owner: Owner, cachedRevision: Option[Long]): ReadResult =
    statement(connection, store, """SELECT p.revision, n.node_id, n.payload FROM spoonbill_state_live p
      LEFT JOIN spoonbill_state_node n ON n.store_id = p.store_id AND n.view_key = p.view_key
      WHERE p.store_id = ? AND p.view_key = ? AND p.generation = ?
        AND p.instance_id = ? AND p.epoch = ? AND p.acquisition = ?""") { query =>
      bindOwner(query, owner)
      results(query) { rows =>
        if (!rows.next()) ReadResult.Lost
        else {
          val current = revision(rows)
          if (cachedRevision.contains(current)) ReadResult.Unchanged(current)
          else if (rows.getString("node_id") == null) {
            require(rows.getBytes("payload") == null && !rows.next())
            ReadResult.Snapshot(current, Map.empty)
          } else {
            // The database indexes only the page. Never collapse duplicate node rows into one snapshot.
            @tailrec def collect(nodes: Nodes): Nodes = {
              val text = rows.getString("node_id")
              val node = if (text.isEmpty) Id() else Id(text)
              require(address(node) == text && !nodes.contains(node) && revision(rows) == current)
              val next = nodes.updated(node, rows.getBytes("payload").toVector)
              if (rows.next()) collect(next) else next
            }
            ReadResult.Snapshot(current, collect(Map.empty))
          }
        }
      }
    }

  def expiredCandidates(limit: Int): List[ExpiryCandidate] = {
    require(limit > 0)
    withConnection(source, store) { connection =>
      statement(connection, store, "SELECT observed_ms FROM spoonbill_state_tick(?)") { query =>
        results(query)(rows => require(rows.next()))
      }
      statement(connection, store, "SELECT * FROM spoonbill_state_due(?, ?)") { query =>
        query.setInt(2, limit)
        results(query) { rows =>
          val due = List.newBuilder[ExpiryCandidate]
          while (rows.next()) {
            val deadline = rows.getLong("deadline")
            require(deadline > 0)
            due += (rows.getString("phase") match {
              case "Rendering" =>
                val token = RenderToken(page(rows), OperationId(store, rows.getLong("reservation")), lease(rows))
                ExpiryCandidate.Rendering(token, deadline)
              case "Fresh" => ExpiryCandidate.Fresh(page(rows), deadline)
              case "Owned" =>
                ExpiryCandidate.Owned(owner(rows, rows.getLong("acquisition")), revision(rows), deadline)
              case "Retained" => ExpiryCandidate.Retained(page(rows), revision(rows), deadline)
            })
          }
          due.result()
        }
      }
    }
  }
}
