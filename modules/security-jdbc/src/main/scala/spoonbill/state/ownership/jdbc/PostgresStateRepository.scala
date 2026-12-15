package spoonbill.state.ownership.jdbc

import avocet.Id
import java.sql.{Connection, PreparedStatement, ResultSet, Types}
import java.util.UUID
import javax.sql.DataSource
import scala.annotation.tailrec
import scala.concurrent.ExecutionContext
import scala.util.Using
import scala.util.control.NonFatal
import spoonbill.core.security.ViewKey
import spoonbill.effect.Effect
import spoonbill.security.jdbc.JdbcTransactions
import spoonbill.state.ownership.StateRepository
import spoonbill.state.ownership.StorageProtocol.*

private[spoonbill] object PostgresStateRepository {
  /** Resolve the original operation id on a fresh connection. For a lost
    * provisioning reply, open this store id before attempting a new creation.
    */
  final class Failure(val store: StoreId, val unresolved: Boolean)
      extends RuntimeException(if (unresolved) "Unresolved state transaction" else "State transaction failed")

  /** The caller owns the connection, fresh schema and search path. */
  def initialize(connection: Connection): Unit = {
    val resource = "/spoonbill/state/postgresql/ownership.sql"
    val sql =
      Using.resource(scala.io.Source.fromInputStream(getClass.getResourceAsStream(resource), "UTF-8"))(_.mkString)
    Using.resource(connection.createStatement())(_.execute(sql))
    ()
  }

  // One autocommitted call lets PostgreSQL finish even if the submitting JVM
  // pauses after execution. Never commit a borrowed transaction to enable this.
  private def statement[A](source: DataSource, store: StoreId, sql: String)(body: PreparedStatement => A): A = {
    val connection = try source.getConnection catch { case NonFatal(_) => throw new Failure(store, false) }
    // ALLOW-VAR: local disposition of this one borrowed connection.
    var settled = false
    try {
      if (!connection.getAutoCommit) throw new Failure(store, false)
      connection.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED)
      val answer = Using.resource(connection.prepareStatement(sql)) { query =>
        query.setObject(1, store.value)
        body(query)
      }
      settled = true
      answer
    } catch {
      case error: Failure => throw error
      // An execution or decoding failure cannot prove rollback. Discard the
      // connection and let the caller check the receipt on a new one.
      case NonFatal(_) => throw new Failure(store, true)
    } finally JdbcTransactions.dispose(connection, settled)
  }

  def create(source: DataSource, limits: Limits): StoreId = {
    val store = StoreId(UUID.randomUUID())
    statement(source, store, """INSERT INTO spoonbill_state_store
      (store_id, lease_for, render_for, commit_within, retry_for, max_instances, max_unclaimed, max_views,
       max_operations, max_nodes, max_bytes) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""") { query =>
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
      require(query.executeUpdate() == 1)
      store
    }
  }

  def open(source: DataSource, store: StoreId): PostgresStateRepository =
    statement(source, store, "SELECT * FROM spoonbill_state_store WHERE store_id = ?") { query =>
      Using.resource(query.executeQuery()) { rows =>
        require(rows.next())
        val limits = Limits(
          Millis(rows.getLong("lease_for")), Millis(rows.getLong("render_for")),
          Millis(rows.getLong("commit_within")), Millis(rows.getLong("retry_for")),
          rows.getInt("max_instances"), rows.getInt("max_unclaimed"), rows.getInt("max_views"),
          rows.getInt("max_operations"), rows.getInt("max_nodes"), rows.getInt("max_bytes")
        )
        new PostgresStateRepository(source, store, limits)
      }
    }

  // Keep the entire node address, including the empty address and signed short components.
  private def address(node: Id): String = node.toList.mkString("_")

  private val admissionSql = "SELECT spoonbill_state_admit(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"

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
      case Reserve(key) =>
        query.setString(7, key.value)
        "Reserve"
      case Publish(token, bytes, freshFor) =>
        render(token)
        query.setBytes(13, bytes.toArray)
        query.setLong(14, freshFor.value)
        "Publish"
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

/** One synchronous transaction per call. PostgreSQL owns the clock, decisions and receipts. */
private[spoonbill] final class PostgresStateRepository private (
  source: DataSource,
  val store: StoreId,
  val limits: Limits
) extends StateRepository[[A] =>> A] { self =>
  import PostgresStateRepository.*

  def client[F[_]](blockingContext: ExecutionContext)(using F: Effect[F]): StateRepository[F] = new StateRepository[F] {
    def limits: Limits = self.limits
    def admit(command: Command): F[Either[Rejection, OperationId]] = F.blocking(self.admit(command))(blockingContext)
    def commit(operation: OperationId): F[Result] = F.blocking(self.commit(operation))(blockingContext)
    def cancel(operation: OperationId): F[Result] = F.blocking(self.cancel(operation))(blockingContext)
    def resolve(operation: OperationId): F[Result] = F.blocking(self.resolve(operation))(blockingContext)
    def read(owner: Owner, cachedRevision: Option[Long]): F[ReadResult] =
      F.blocking(self.read(owner, cachedRevision))(blockingContext)
    def expiredCandidates(limit: Int): F[List[ExpiryCandidate]] =
      F.blocking(self.expiredCandidates(limit))(blockingContext)
  }

  def admit(command: Command): Either[Rejection, OperationId] = {
    require(command != null && command.valid)
    val size = command match {
      case Command.Publish(_, bytes, _)  => bytes.size
      case Command.Write(_, _, _, bytes) => bytes.size
      case _                             => 0
    }
    if (size > limits.bytesPerPage) Left(Rejection.Capacity)
    else statement(source, store, admissionSql) { query =>
      bind(query, command)
      Using.resource(query.executeQuery()) { rows =>
        require(rows.next())
        val id = rows.getLong(1)
        if (rows.wasNull()) Left(Rejection.Capacity) else Right(OperationId(store, id))
      }
    }
  }

  def commit(operation: OperationId): Result = settle(operation, "commit")
  def cancel(operation: OperationId): Result = settle(operation, "cancel")
  def resolve(operation: OperationId): Result = settle(operation, "resolve")

  private def instance(rows: ResultSet): InstanceId = InstanceId(rows.getObject("instance_id", classOf[UUID]))
  private def page(rows: ResultSet): PageRef =
    PageRef(store, ViewKey.parse(rows.getString("view_key")).get, rows.getLong("generation"))
  private def owner(rows: ResultSet, acquisition: Long): Owner =
    Owner(page(rows), Lease(store, instance(rows), rows.getLong("epoch")), acquisition)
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
      Using.resource(query.executeQuery()) { rows =>
        if (!rows.next()) Result.Unknown
        else {
          val result = rows.getString("outcome") match {
            case "Registered" => Result.Registered(Lease(store, instance(rows), id.value))
            case "Renewed"    => Result.Renewed
            case "Reserved"   => Result.Reserved(RenderToken(page(rows), id))
            case "Published"  => Result.Published(page(rows))
            case "Claimed"    => Result.Claimed(owner(rows, id.value), revision(rows))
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

  def read(owner: Owner, cachedRevision: Option[Long]): ReadResult =
    if (owner.page.store != store || owner.lease.store != store) ReadResult.Lost
    else statement(source, store, "SELECT * FROM spoonbill_state_read(?, ?, ?, ?, ?, ?, ?)") { query =>
      query.setString(2, owner.page.key.value)
      query.setLong(3, owner.page.generation)
      query.setObject(4, owner.lease.instance.value)
      query.setLong(5, owner.lease.epoch)
      query.setLong(6, owner.acquisition)
      cachedRevision match {
        case Some(value) => query.setLong(7, value)
        case None        => query.setNull(7, Types.BIGINT)
      }
      Using.resource(query.executeQuery()) { rows =>
        if (!rows.next()) ReadResult.Lost
        else {
          val current = revision(rows)
          if (rows.getString("node_id") == null) {
            require(rows.getBytes("payload") == null && !rows.next())
            if (cachedRevision.contains(current)) ReadResult.Unchanged(current)
            else ReadResult.Snapshot(current, Map.empty)
          } else {
            require(!cachedRevision.contains(current))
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
    statement(source, store, "SELECT * FROM spoonbill_state_due(?, ?)") { query =>
      query.setInt(2, limit)
      Using.resource(query.executeQuery()) { rows =>
        val due = List.newBuilder[ExpiryCandidate]
        while (rows.next()) {
          val deadline = rows.getLong("deadline")
          require(deadline > 0)
          due += (rows.getString("phase") match {
            case "Rendering" =>
              val token = RenderToken(page(rows), OperationId(store, rows.getLong("reservation")))
              ExpiryCandidate.Rendering(token, deadline)
            case "Fresh"    => ExpiryCandidate.Fresh(page(rows), deadline)
            case "Owned"    => ExpiryCandidate.Owned(owner(rows, rows.getLong("acquisition")), revision(rows), deadline)
            case "Retained" => ExpiryCandidate.Retained(page(rows), revision(rows), deadline)
          })
        }
        due.result()
      }
    }
  }
}
