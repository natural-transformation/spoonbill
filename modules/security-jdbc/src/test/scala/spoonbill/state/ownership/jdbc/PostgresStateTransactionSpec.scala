package spoonbill.state.ownership.jdbc

import avocet.Id
import java.lang.reflect.{InvocationTargetException, Proxy}
import java.sql.{Connection, PreparedStatement, SQLException}
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import javax.sql.DataSource
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.concurrent.{Await, ExecutionContext, Future}
import scala.concurrent.duration.*
import scala.util.Using
import spoonbill.Qsid
import spoonbill.state.ownership.StorageProtocol.*
import spoonbill.state.ownership.StorageProtocol.Command.*
import spoonbill.state.ownership.StorageProtocol.Result.*
import spoonbill.state.ownership.StorageProtocol.Retention.*

class PostgresStateTransactionSpec extends AnyFlatSpec with Matchers {
  private val limits = Limits(Millis(10), Millis(5), Millis(30), Millis(60), 2, 2, 2, 16, 5, 64)
  private val pageKey = Qsid.of("device", "page").viewKey
  private val initial = Vector[Byte](1)

  private def open(db: StateDatabase, policy: Limits = limits): PostgresStateRepository =
    PostgresStateRepository.open(db.source, PostgresStateRepository.create(db.source, policy))

  extension (repo: PostgresStateRepository) {
    private def queue(command: Command): OperationId = repo.admit(command).fold(e => fail(e.toString), identity)
    private def send(command: Command): Result = repo.commit(repo.queue(command))
    private def claim(): Claimed = {
      val lease = repo.send(Register(InstanceId(UUID.randomUUID()))).asInstanceOf[Registered].lease
      val token = repo.send(Reserve(pageKey)).asInstanceOf[Reserved].render
      repo.send(Publish(token, initial, Millis(5))) shouldBe Published(token.page)
      repo.send(Claim(lease, token.page, Discard)).asInstanceOf[Claimed]
    }
  }

  // Put the request behind a real lock, then advance the SQL clock while
  // PostgreSQL confirms it is waiting. No client-side delay establishes order.
  private def blocked[A](db: StateDatabase, store: StoreId, until: Long)(start: => Future[A]): A = {
    val result = Using.resource(db.source.getConnection) { lock =>
      lock.setAutoCommit(false)
      try {
        val sql = "SELECT 1 FROM spoonbill_state_store WHERE store_id = ? FOR UPDATE"
        Using.resource(lock.prepareStatement(sql)) { q =>
          q.setObject(1, store.value)
          Using.resource(q.executeQuery())(_.next()) shouldBe true
        }
        val waiting = start
        val bound = 8.seconds.fromNow
        Using.resource(lock.createStatement()) { query =>
          def isBlocked: Boolean = Using.resource(query.executeQuery(
            "SELECT EXISTS(SELECT FROM pg_locks WHERE NOT granted AND pg_backend_pid() = ANY(pg_blocking_pids(pid)))"
          )) { rows => rows.next() && rows.getBoolean(1) }
          Iterator.continually(isBlocked).takeWhile(_ => bound.hasTimeLeft() && !waiting.isCompleted)
            .find(identity) shouldBe Some(true)
        }
        db.at(until)
        waiting
      } finally lock.rollback()
    }
    Await.result(result, 10.seconds)
  }

  "The PostgreSQL clock" should "enforce lease and receipt deadlines after waiting for the store lock" in {
    Using.resource(new StateDatabase()) { db =>
      val repo = open(db)
      val claim = repo.claim()
      val edit = repo.queue(Write(claim.owner, claim.revision, Id.TopLevel, Vector[Byte](2)))
      val pending = repo.queue(Reserve(Qsid.of("device", "other").viewKey))
      val executor = Executors.newSingleThreadExecutor()
      try {
        val client = repo.client[Future](ExecutionContext.fromExecutor(executor))
        blocked(db, repo.store, 10)(client.commit(edit)) shouldBe Rejected(Rejection.Lost)
        blocked(db, repo.store, 30)(client.commit(pending)) shouldBe Rejected(Rejection.Expired)
        Await.result(client.resolve(edit), 5.seconds) shouldBe Rejected(Rejection.Lost)
      } finally executor.shutdownNow()
    }
  }

  it should "reject a backwards sample across clients and resume at the stored floor" in {
    Using.resource(new StateDatabase()) { db =>
      val repo = open(db)
      val claim = repo.claim()
      db.at(10)
      repo.read(claim.owner, None) shouldBe ReadResult.Lost
      db.at(9)
      val next = PostgresStateRepository.open(db.source, repo.store)
      intercept[PostgresStateRepository.Failure](next.read(claim.owner, None))
      db.at(10)
      next.read(claim.owner, None) shouldBe ReadResult.Lost
    }
  }

  it should "use the database wall clock outside the controlled fixture" in {
    Using.resource(new StateDatabase(controlled = false)) { db =>
      val repo = open(db, limits.copy(commitWithin = Millis(60000)))
      val op = repo.queue(Reserve(pageKey))
      Using.resource(db.source.getConnection) { connection =>
        Using.resource(connection.prepareStatement(
          """SELECT observed_ms > 0 AND observed_ms <= floor(extract(epoch FROM clock_timestamp()) * 1000)
            FROM spoonbill_state_store WHERE store_id = ?"""
        )) { query =>
          query.setObject(1, repo.store.value)
          Using.resource(query.executeQuery())(rows => rows.next() && rows.getBoolean(1)) shouldBe true
        }
      }
      repo.commit(op) shouldBe a[Reserved]
    }
  }

  private def proxy[A <: AnyRef](kind: Class[A], target: A)(
    change: PartialFunction[(String, () => AnyRef), AnyRef]
  ): A = kind.cast(Proxy.newProxyInstance(kind.getClassLoader, Array(kind), (_, method, args) => {
    def invoke(): AnyRef =
      try method.invoke(target, Option(args).getOrElse(Array.empty[AnyRef])*)
      catch { case error: InvocationTargetException => throw error.getCause }
    change.applyOrElse((method.getName, () => invoke()), (_: (String, () => AnyRef)) => invoke())
  }))

  // Drop the reply either side of the real JDBC call. A network failure
  // alone cannot tell the caller which of these outcomes to expect.
  private final class Fault(db: StateDatabase, after: Boolean) {
    val armed = new AtomicBoolean()
    val source: DataSource = proxy(classOf[DataSource], db.source) {
      case ("getConnection", open) => proxy(classOf[Connection], open().asInstanceOf[Connection]) {
        case ("prepareStatement", prepare) =>
          proxy(classOf[PreparedStatement], prepare().asInstanceOf[PreparedStatement]) {
            case ("executeQuery" | "executeUpdate", execute) if armed.getAndSet(false) =>
              if (after) execute()
              throw new SQLException("Simulated lost reply")
          }
      }
    }
  }

  for (after <- List(false, true)) {
    "An ambiguous commit" should s"settle the original id once after reconnect (submitted=$after)" in {
      Using.resource(new StateDatabase()) { db =>
        val repo = open(db)
        val claim = repo.claim()
        val edit = Vector[Byte](2, 3)
        val op = repo.queue(Write(claim.owner, claim.revision, Id.TopLevel, edit))
        val fault = new Fault(db, after)
        val writer = PostgresStateRepository.open(fault.source, repo.store)
        fault.armed.set(true)
        intercept[PostgresStateRepository.Failure](writer.commit(op)).unresolved shouldBe true
        val changed = Changed(claim.revision + 1)
        repo.resolve(op) shouldBe (if (after) changed else Pending)
        repo.commit(op) shouldBe changed
        repo.cancel(op) shouldBe changed
        repo.read(claim.owner, None) shouldBe ReadResult.Snapshot(claim.revision + 1, Map(Id.TopLevel -> edit))
      }
    }
  }

  "A failed receipt update" should "roll back the node and revision with it" in {
    Using.resource(new StateDatabase()) { db =>
      val repo = open(db)
      val claim = repo.claim()
      val op = repo.queue(Write(claim.owner, claim.revision, Id.TopLevel, Vector[Byte](2)))
      Using.resource(db.source.getConnection) { connection =>
        Using.resource(connection.createStatement()) { query =>
          query.executeUpdate(
            "ALTER TABLE spoonbill_state_operation ADD CONSTRAINT refuse_change CHECK (outcome <> 'Changed')"
          )
          intercept[PostgresStateRepository.Failure](repo.commit(op))
          query.executeUpdate("ALTER TABLE spoonbill_state_operation DROP CONSTRAINT refuse_change")
        }
      }
      repo.resolve(op) shouldBe Pending
      repo.read(claim.owner, None) shouldBe ReadResult.Snapshot(claim.revision, Map(Id.TopLevel -> initial))
      repo.commit(op) shouldBe Changed(claim.revision + 1)
    }
  }

  "A pooled connection with an open transaction" should "be refused without committing the earlier work" in {
    Using.resource(new StateDatabase()) { db =>
      val repo = open(db)
      val op = repo.queue(Reserve(pageKey))
      val borrowed = proxy(classOf[DataSource], db.source) {
        case ("getConnection", acquire) =>
          val connection = acquire().asInstanceOf[Connection]
          connection.setAutoCommit(false)
          Using.resource(connection.createStatement())(_.executeUpdate("UPDATE test_state_clock SET millis = 30"))
          connection
      }
      intercept[PostgresStateRepository.Failure](PostgresStateRepository.open(borrowed, repo.store))
        .unresolved shouldBe false
      repo.resolve(op) shouldBe Pending
    }
  }

  "Two independent clients" should "allow only one edit of the same revision" in {
    Using.resource(new StateDatabase()) { db =>
      val repo = open(db)
      val claim = repo.claim()
      val other = PostgresStateRepository.open(StateDatabase.source(db.schema), repo.store)
      val edits = List(repo -> Vector[Byte](2), other -> Vector[Byte](3)).map { case (client, bytes) =>
        (client, client.queue(Write(claim.owner, claim.revision, Id.TopLevel, bytes)), bytes)
      }
      val workers = Executors.newFixedThreadPool(2)
      try {
        given ExecutionContext = ExecutionContext.fromExecutor(workers)
        val start = new java.util.concurrent.CyclicBarrier(2)
        val pending = Future.traverse(edits) { case (client, id, bytes) =>
          Future {
            start.await(5, java.util.concurrent.TimeUnit.SECONDS)
            (id, bytes, client.commit(id))
          }
        }
        val results = Await.result(pending, 10.seconds)
        results.map(_._3) should contain theSameElementsAs List(Changed(2L), Rejected(Rejection.Stale))
        results.foreach { case (id, _, outcome) => other.commit(id) shouldBe outcome }
        val winner = results.collectFirst { case (_, bytes, Changed(2L)) => bytes }.get
        repo.read(claim.owner, None) shouldBe ReadResult.Snapshot(2L, Map(Id.TopLevel -> winner))
      } finally workers.shutdownNow()
    }
  }

  "Store provisioning" should "identify the store even after losing its creation reply" in {
    Using.resource(new StateDatabase()) { db =>
      val fault = new Fault(db, after = true)
      fault.armed.set(true)
      val error = intercept[PostgresStateRepository.Failure](PostgresStateRepository.create(fault.source, limits))
      error.unresolved shouldBe true
      PostgresStateRepository.open(db.source, error.store).limits shouldBe limits
    }
  }

  "Page nodes" should "preserve addresses and isolate matching page keys in the same schema" in {
    Using.resource(new StateDatabase()) { db =>
      val repo = open(db)
      val other = open(db)
      val a = repo.claim()
      val b = other.claim()
      val deep = Id(List.tabulate(1800)(_.toShort)*)
      val addresses = List(Id(), Id("1_-1"), deep)
      val values = addresses.zipWithIndex.map { case (node, i) => node -> Vector(i.toByte) }
      values.zipWithIndex.foreach { case ((node, bytes), i) =>
        repo.send(Write(a.owner, a.revision + i, node, bytes)) shouldBe Changed(a.revision + i + 1)
      }
      other.read(a.owner, None) shouldBe ReadResult.Lost
      other.send(Release(b.owner, Discard)) shouldBe Released
      repo.read(a.owner, None) shouldBe
        ReadResult.Snapshot(a.revision + values.size, values.toMap + (Id.TopLevel -> initial))
    }
  }
}
