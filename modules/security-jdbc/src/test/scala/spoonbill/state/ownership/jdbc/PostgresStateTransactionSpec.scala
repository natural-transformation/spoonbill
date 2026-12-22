package spoonbill.state.ownership.jdbc

import avocet.Id
import java.sql.{Connection, PreparedStatement, SQLException}
import java.util.{ArrayDeque, UUID}
import java.util.concurrent.{CopyOnWriteArrayList, Executors, RejectedExecutionException}
import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger}
import javax.sql.DataSource
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.concurrent.{Await, ExecutionContext, Future, Promise}
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*
import scala.util.Using
import spoonbill.Qsid
import spoonbill.state.{StateDeserializer, StateSerializer}
import spoonbill.state.ownership.{RemoteStateManager, StateRepository}
import spoonbill.state.ownership.StorageProtocol.*
import spoonbill.state.ownership.StorageProtocol.Command.*
import spoonbill.state.ownership.StorageProtocol.Result.*
import spoonbill.state.ownership.StorageProtocol.Retention.*
import StateDatabase.proxy

class PostgresStateTransactionSpec extends AnyFlatSpec with Matchers {
  private val limits = Limits(Millis(10), Millis(5), Millis(30), Millis(60), 2, 2, 2, 16, 5, 64)
  private val pageKey = Qsid.of("device", "page").viewKey
  private val initial = Vector[Byte](1)

  private def open(db: StateDatabase, policy: Limits = limits): PostgresStateRepository =
    PostgresStateRepository.open(db.source, PostgresStateRepository.create(db.source, policy))

  extension (repo: PostgresStateRepository) {
    private def queue(command: Command): OperationId = repo.admit(command).fold(e => fail(e.toString), identity)
    private def send(command: Command): Result = repo.commit(repo.queue(command))
    private def register(instance: InstanceId = InstanceId(UUID.randomUUID())): Lease =
      repo.send(Register(instance)).asInstanceOf[Registered].lease
    private def claim(): Claimed = {
      val lease = repo.register()
      val token = repo.send(Reserve(lease, pageKey)).asInstanceOf[Reserved].render
      repo.send(Publish(token, initial, Millis(5))) shouldBe Published(token.page)
      repo.send(Claim(lease, token.page, Discard)).asInstanceOf[Claimed]
    }
  }

  private def withStoreLock[A](db: StateDatabase, store: StoreId)(body: Connection => A): A =
    Using.resource(db.source.getConnection) { lock =>
      lock.setAutoCommit(false)
      try {
        val sql = "SELECT 1 FROM spoonbill_state_store WHERE store_id = ? FOR UPDATE"
        Using.resource(lock.prepareStatement(sql)) { q =>
          q.setObject(1, store.value)
          Using.resource(q.executeQuery())(_.next()) shouldBe true
        }
        body(lock)
      } finally lock.rollback()
    }

  // Put the request behind a real lock, then advance the SQL clock while
  // PostgreSQL confirms it is waiting. No client-side delay establishes order.
  private def blocked[A](db: StateDatabase, store: StoreId, until: Long)(start: => Future[A]): A = {
    val result = withStoreLock(db, store) { lock =>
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
    }
    Await.result(result, 10.seconds)
  }

  "The PostgreSQL clock" should "enforce lease and receipt deadlines after waiting for the store lock" in {
    Using.resource(new StateDatabase()) { db =>
      val repo = open(db)
      val claim = repo.claim()
      val edit = repo.queue(Write(claim.owner, claim.revision, Id.TopLevel, Vector[Byte](2)))
      val pending = repo.queue(Reserve(claim.owner.lease, Qsid.of("device", "other").viewKey))
      val executor = Executors.newSingleThreadExecutor()
      try {
        val client = repo.client[Future](ExecutionContext.fromExecutor(executor), ExecutionContext.global)
        blocked(db, repo.store, 10)(client.commit(edit)) shouldBe Rejected(Rejection.Lost)
        blocked(db, repo.store, 30)(client.commit(pending)) shouldBe Rejected(Rejection.Expired)
        Await.result(client.resolve(edit), 5.seconds) shouldBe Rejected(Rejection.Lost)
      } finally executor.shutdownNow()
    }
  }

  it should "fence reservation and publication when a render's lease expires behind the store lock" in {
    Using.resource(new StateDatabase()) { db =>
      val repo = open(db)
      val peer = PostgresStateRepository.open(StateDatabase.source(db.schema), repo.store)
      val executor = Executors.newSingleThreadExecutor()
      try {
        val client = repo.client[Future](ExecutionContext.fromExecutor(executor), ExecutionContext.global)
        val first = repo.register()
        val reserve = repo.queue(Reserve(first, pageKey))
        blocked(db, repo.store, 10)(client.commit(reserve)) shouldBe Rejected(Rejection.Lost)
        val second = peer.register(first.instance)
        peer.commit(reserve) shouldBe Rejected(Rejection.Lost)

        db.at(18) // The reservation lasts until 23 and the second lease until 20.
        val token = peer.send(Reserve(second, pageKey)).asInstanceOf[Reserved].render
        val publish = peer.queue(Publish(token, initial, Millis(5)))
        blocked(db, repo.store, 20)(client.commit(publish)) shouldBe Rejected(Rejection.Lost)
        val third = peer.register(first.instance)
        peer.commit(publish) shouldBe Rejected(Rejection.Lost)
        peer.send(Abort(token)) shouldBe Released
        peer.send(Reserve(third, pageKey)) shouldBe a[Reserved]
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
      intercept[PostgresStateRepository.Failure](next.read(claim.owner, None)).invalidatesLease shouldBe true
      db.at(10)
      next.read(claim.owner, None) shouldBe ReadResult.Lost
    }
  }

  it should "use the database wall clock outside the controlled fixture" in {
    Using.resource(new StateDatabase(controlled = false)) { db =>
      val repo = open(db, limits.copy(leaseFor = Millis(60000), commitWithin = Millis(60000)))
      val op = repo.queue(Reserve(repo.register(), pageKey))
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

  "Lease retirement" should "fence pending work and preserve fresh pages and a restarted instance after reply loss" in {
    Using.resource(new StateDatabase()) { db =>
      val repo = open(db, limits.copy(instances = 1))
      val claim = repo.claim()
      val lease = claim.owner.lease
      val other = open(db)
      val foreign = other.register(lease.instance) // Same epoch number in another store.
      intercept[IllegalArgumentException](repo.retire(foreign))
      repo.retire(lease.copy(instance = InstanceId(UUID.randomUUID())))
      repo.retire(lease.copy(epoch = lease.epoch + 1))
      repo.read(claim.owner, None) shouldBe ReadResult.Snapshot(1, Map(Id.TopLevel -> initial))

      def reserve(name: String) = repo.send(Reserve(lease, Qsid.of("device", name).viewKey)).asInstanceOf[Reserved].render
      val fresh = reserve("published")
      repo.send(Publish(fresh, initial, Millis(5))) shouldBe Published(fresh.page)
      val rendering = reserve("pending")
      val publish = repo.queue(Publish(rendering, initial, Millis(5)))
      val edit = repo.queue(Write(claim.owner, claim.revision, Id.TopLevel, Vector[Byte](9)))
      val renewal = repo.queue(Renew(lease))
      val fault = new Fault(db, after = true)
      val sender = PostgresStateRepository.open(fault.source, repo.store)
      fault.armed.set(true)
      intercept[PostgresStateRepository.Failure](sender.retire(lease)).unresolved shouldBe true

      val next = repo.register(lease.instance)
      val successor = repo.send(Claim(next, fresh.page, Discard)).asInstanceOf[Claimed]
      repo.send(Reserve(next, pageKey)) shouldBe a[Reserved]
      repo.send(Reserve(next, rendering.page.key)) shouldBe a[Reserved]
      sender.retire(lease)
      repo.commit(OperationId(repo.store, lease.epoch)) shouldBe Registered(lease)
      for (id <- List(publish, edit, renewal)) repo.commit(id) shouldBe Rejected(Rejection.Lost)
      repo.read(claim.owner, None) shouldBe ReadResult.Lost
      repo.read(successor.owner, None) shouldBe ReadResult.Snapshot(1, Map(Id.TopLevel -> initial))
      other.send(Renew(foreign)) shouldBe Renewed
    }
  }

  it should "keep the last confirmed edit for exactly one retention interval and discard provisional state" in {
    Using.resource(new StateDatabase()) { db =>
      val repo = open(db, limits.copy(namespace = Namespace.Guarded))
      val lease = repo.register()
      def acquire(name: String): Claimed = {
        val token = repo.send(Reserve(lease, Qsid.of("device", name).viewKey)).asInstanceOf[Reserved].render
        repo.send(Publish(token, initial, Millis(5))) shouldBe Published(token.page)
        repo.send(AcquireGuarded(lease, token.page, GuardedSource.Initial, KeepFor(Millis(5)), provisional = true))
          .asInstanceOf[Claimed]
      }
      val confirmed = acquire("confirmed")
      val provisional = acquire("provisional")
      repo.send(Confirm(confirmed.owner)) shouldBe Confirmed
      val edit = repo.queue(Write(confirmed.owner, confirmed.revision, Id.TopLevel, Vector[Byte](8)))
      repo.commit(edit) shouldBe Changed(2)
      db.at(2)
      repo.retire(lease)
      db.at(4)
      repo.retire(lease)
      val peer = repo.register()
      repo.commit(edit) shouldBe Changed(2)
      repo.observe(peer, confirmed.owner.page) shouldBe Some(GuardedSource.Recovery(2))
      repo.send(Reserve(peer, provisional.owner.page.key)) shouldBe a[Reserved]
      db.at(7)
      repo.expiredCandidates(2) shouldBe List(ExpiryCandidate.Retained(confirmed.owner.page, 2, 7))
    }
  }

  it should "settle a late stop from the original expiry after waiting for the store lock" in {
    Using.resource(new StateDatabase()) { db =>
      val repo = open(db)
      val lease = repo.register()
      def own(name: String, keep: Long): PageRef = {
        val token = repo.send(Reserve(lease, Qsid.of("device", name).viewKey)).asInstanceOf[Reserved].render
        repo.send(Publish(token, initial, Millis(5))) shouldBe Published(token.page)
        repo.send(Claim(lease, token.page, KeepFor(Millis(keep)))) shouldBe a[Claimed]
        token.page
      }
      val expired = own("expired", 2)
      val retained = own("retained", 5)
      // The lease expires at 10 while retirement waits for the store lock.
      Using.resource(Executors.newSingleThreadExecutor()) { worker =>
        blocked(db, repo.store, 12)(Future(repo.retire(lease))(ExecutionContext.fromExecutor(worker)))
      }
      repo.send(Reserve(repo.register(), expired.key)) shouldBe a[Reserved]
      db.at(15)
      repo.expiredCandidates(2) shouldBe List(ExpiryCandidate.Retained(retained, 1, 15))
    }
  }

  "A render check" should "sample setup, freshness and lease deadlines after waiting for the store lock" in {
    Using.resource(new StateDatabase()) { db =>
      val repo = open(db)
      val lease = repo.register()
      val token = repo.send(Reserve(lease, pageKey)).asInstanceOf[Reserved].render
      val executor = Executors.newSingleThreadExecutor()
      try {
        given ExecutionContext = ExecutionContext.fromExecutor(executor)
        blocked(db, repo.store, 5)(Future(repo.renderRejection(token, published = false))) shouldBe
          Some(Rejection.Expired)
        repo.send(Abort(token)) shouldBe Released
        val fresh = repo.send(Reserve(lease, pageKey)).asInstanceOf[Reserved].render
        repo.send(Publish(fresh, initial, Millis(2))) shouldBe Published(fresh.page)
        blocked(db, repo.store, 7)(Future(repo.renderRejection(fresh, published = true))) shouldBe
          Some(Rejection.Expired)
        val other = repo.send(Reserve(lease, Qsid.of("device", "other").viewKey)).asInstanceOf[Reserved].render
        repo.send(Publish(other, initial, Millis(5))) shouldBe Published(other.page)
        blocked(db, repo.store, 10)(Future(repo.renderRejection(other, published = true))) shouldBe
          Some(Rejection.Lost)
        repo.renderRejection(token, published = false) shouldBe Some(Rejection.Lost)
      } finally executor.shutdownNow()
    }
  }

  it should "invalidate the lease on a clock regression, and refuse a receiver missing the render protocol" in {
    Using.resource(new StateDatabase()) { db =>
      val repo = open(db)
      val token = repo.send(Reserve(repo.register(), pageKey)).asInstanceOf[Reserved].render
      def refused(state: String)(call: => Any): Unit = {
        val failure = intercept[PostgresStateRepository.Failure](call)
        failure.unresolved shouldBe false
        failure.invalidatesLease shouldBe true
        failure.getCause.asInstanceOf[SQLException].getSQLState shouldBe state
      }
      db.at(2)
      repo.renderRejection(token, published = false) shouldBe None
      db.at(1)
      refused("P0001")(repo.renderRejection(token, published = false))
      db.at(2)
      // Simulate the prior schema, including an already-open client.
      Using.resource(db.source.getConnection) { connection =>
        Using.resource(connection.createStatement())(_.executeUpdate("DROP FUNCTION spoonbill_state_render_v1"))
      }
      refused("42883")(PostgresStateRepository.open(db.source, repo.store))
      refused("42883")(repo.renderRejection(token, published = false))
    }
  }

  "Guarded state" should "check freshness and confirmation authority after waiting for the store lock" in {
    Using.resource(new StateDatabase()) { db =>
      val repo = open(db, limits.copy(namespace = Namespace.Guarded))
      val lease = repo.register()
      val keep = KeepFor(Millis(5))
      def publish(name: String, freshFor: Long): PageRef = {
        val token = repo.send(Reserve(lease, Qsid.of("device", name).viewKey)).asInstanceOf[Reserved].render
        repo.send(Publish(token, initial, Millis(freshFor))) shouldBe Published(token.page)
        token.page
      }
      val fresh = publish("short", 4)
      val page = publish("long", 20)
      val executor = Executors.newSingleThreadExecutor()
      try {
        given ExecutionContext = ExecutionContext.fromExecutor(executor)
        repo.observe(lease, fresh) shouldBe Some(GuardedSource.Initial)
        blocked(db, repo.store, 4)(Future(repo.observe(lease, fresh))) shouldBe None
        val source = repo.observe(lease, page).get
        val claim = repo.send(AcquireGuarded(lease, page, source, keep, provisional = true)).asInstanceOf[Claimed]
        val confirm = repo.queue(Confirm(claim.owner))
        blocked(db, repo.store, 10)(Future(repo.commit(confirm))) shouldBe Rejected(Rejection.Lost)
        repo.send(Expire(ExpiryCandidate.Owned(claim.owner, claim.revision, 10))) shouldBe Released
        val next = repo.register()
        repo.send(Reserve(next, page.key)) shouldBe a[Reserved]
        repo.commit(confirm) shouldBe Rejected(Rejection.Lost)
      } finally executor.shutdownNow()
    }
  }

  it should "confirm the last guarded revision and refuse another recovery without wrapping" in {
    Using.resource(new StateDatabase()) { db =>
      val repo = open(db, limits.copy(namespace = Namespace.Guarded))
      val lease = repo.register()
      val keep = KeepFor(Millis(5))
      val token = repo.send(Reserve(lease, pageKey)).asInstanceOf[Reserved].render
      val page = token.page
      repo.send(Publish(token, initial, Millis(5))) shouldBe Published(page)
      val first = repo.send(AcquireGuarded(lease, page, GuardedSource.Initial, keep, false)).asInstanceOf[Claimed]
      repo.send(Release(first.owner, keep)) shouldBe Released

      // Move only this retained row to the last revision that can advance.
      Using.resource(db.source.getConnection) { connection =>
        val sql = """UPDATE spoonbill_state_page SET revision = ?
                     WHERE store_id = ? AND view_key = ? AND generation = ? AND phase = 'Retained'"""
        Using.resource(connection.prepareStatement(sql)) { query =>
          query.setLong(1, Long.MaxValue - 1)
          query.setObject(2, repo.store.value)
          query.setString(3, page.key.value)
          query.setLong(4, page.generation)
          query.executeUpdate() shouldBe 1
        }
      }

      def recover(revision: Long): Result =
        repo.send(AcquireGuarded(lease, page, GuardedSource.Recovery(revision), keep, provisional = true))
      repo.observe(lease, page) shouldBe Some(GuardedSource.Recovery(Long.MaxValue - 1))
      val last = recover(Long.MaxValue - 1).asInstanceOf[Claimed]
      last.revision shouldBe Long.MaxValue
      repo.send(Confirm(last.owner)) shouldBe Confirmed
      repo.read(last.owner, None) shouldBe ReadResult.Snapshot(Long.MaxValue, Map(Id.TopLevel -> initial))
      repo.send(Release(last.owner, keep)) shouldBe Released
      repo.observe(lease, page) shouldBe None
      recover(Long.MaxValue) shouldBe Rejected(Rejection.Capacity)
      db.at(5)
      repo.expiredCandidates(1) shouldBe List(ExpiryCandidate.Retained(page, Long.MaxValue, 5L))
    }
  }

  it should "replay a lost confirmation without changing the new provisional owner" in {
    Using.resource(new StateDatabase()) { db =>
      val repo = open(db, limits.copy(namespace = Namespace.Guarded))
      val fault = new Fault(db, after = true)
      val sender = PostgresStateRepository.open(fault.source, repo.store)
      val lease = repo.register()
      val keep = KeepFor(Millis(5))
      val token = repo.send(Reserve(lease, pageKey)).asInstanceOf[Reserved].render
      repo.send(Publish(token, initial, Millis(5))) shouldBe Published(token.page)
      def acquire(): Claimed = {
        val observed = repo.observe(lease, token.page).get
        repo.send(AcquireGuarded(lease, token.page, observed, keep, provisional = true)).asInstanceOf[Claimed]
      }
      val first = acquire()
      val confirm = repo.queue(Confirm(first.owner))
      fault.armed.set(true)
      intercept[PostgresStateRepository.Failure](sender.commit(confirm)).unresolved shouldBe true
      repo.resolve(confirm) shouldBe Confirmed
      repo.send(Release(first.owner, keep)) shouldBe Released
      val second = acquire()
      second.revision shouldBe first.revision + 1
      sender.commit(confirm) shouldBe Confirmed
      repo.send(Release(second.owner, keep)) shouldBe Released
      repo.send(Reserve(lease, pageKey)) shouldBe a[Reserved]
    }
  }

  it should "reject projected application state before sending it to PostgreSQL" in {
    Using.resource(new StateDatabase()) { db =>
      val repo = open(db, limits.copy(namespace = Namespace.Projected))
      val lease = repo.register()
      val token = repo.send(Reserve(lease, pageKey)).asInstanceOf[Reserved].render
      val fault = new Fault(db, after = false)
      val client = PostgresStateRepository.open(fault.source, repo.store)
      fault.armed.set(true)
      client.admit(Publish(token, initial, Millis(5))) shouldBe Left(Rejection.Stale)
      repo.send(Publish(token, Vector.empty, Millis(5))) shouldBe Published(token.page)
      val claim = repo.send(AcquireGuarded(lease, token.page, GuardedSource.Initial, Discard, true)).asInstanceOf[Claimed]
      client.admit(Write(claim.owner, claim.revision, Id.TopLevel, initial)) shouldBe Left(Rejection.Stale)
      client.admit(Delete(claim.owner, claim.revision, Id.TopLevel)) shouldBe Left(Rejection.Stale)
      fault.armed.get() shouldBe true
    }
  }

  it should "refuse projected payloads at the receiver before allocating a receipt" in {
    Using.resource(new StateDatabase()) { db =>
      val repo = open(db, limits.copy(namespace = Namespace.Projected))
      // Exercise the receiver independently of the client's policy check.
      val sql = """SELECT spoonbill_state_admit_v3(?, ?, NULL, NULL, NULL, NULL, NULL, NULL,
                    NULL, NULL, NULL, NULL, ?, NULL, NULL)"""
      Using.resource(db.source.getConnection) { connection =>
        Using.resource(connection.prepareStatement(sql)) { query =>
          query.setObject(1, repo.store.value)
          val invalid = List("PublishFor" -> Some(initial), "PublishFor" -> None, "Write" -> None, "Delete" -> None)
          for ((action, payload) <- invalid) {
            query.setString(2, action)
            payload match {
              case Some(bytes) => query.setBytes(3, bytes.toArray)
              case None        => query.setNull(3, java.sql.Types.BINARY)
            }
            Using.resource(query.executeQuery()) { rows =>
              rows.next() shouldBe true
              rows.getLong(1) shouldBe 0L
              rows.wasNull() shouldBe false
            }
          }
        }
      }
      repo.register().epoch shouldBe 1L
    }
  }

  it should "distinguish a receiver policy refusal from exhausted capacity" in {
    Using.resource(new StateDatabase()) { db =>
      val repo = open(db, limits.copy(namespace = Namespace.Guarded))
      val token = repo.send(Reserve(repo.register(), pageKey)).asInstanceOf[Reserved].render
      // Simulate a stricter receiver after the adapter has read the policy.
      // A real store keeps its policy fixed for the lifetime of its id.
      Using.resource(db.source.getConnection) { connection =>
        val sql = "UPDATE spoonbill_state_store SET namespace_kind = 'Projected' WHERE store_id = ?"
        Using.resource(connection.prepareStatement(sql)) { query =>
          query.setObject(1, repo.store.value)
          query.executeUpdate() shouldBe 1
        }
      }
      repo.admit(Publish(token, initial, Millis(5))) shouldBe Left(Rejection.Stale)
      repo.queue(Publish(token, Vector.empty, Millis(5))).value shouldBe token.reservation.value + 1
    }
  }

  // Interleave another client's work after the short clock/owner check.
  // The actual transfer must finish while that other client holds the lock.
  private def transfer[A](db: StateDatabase, store: StoreId)(between: => Unit)(
    call: PostgresStateRepository => A
  ): A = {
    val queries = new AtomicInteger()
    val source = proxy(classOf[DataSource], db.source) {
      case ("getConnection", acquire) => proxy(classOf[Connection], acquire().asInstanceOf[Connection]) {
        case ("prepareStatement", prepare) =>
          proxy(classOf[PreparedStatement], prepare().asInstanceOf[PreparedStatement]) {
            case ("executeQuery", execute) if queries.incrementAndGet() == 2 =>
              between
              withStoreLock(db, store)(_ => execute())
          }
      }
    }
    val reader = PostgresStateRepository.open(source, store)
    queries.set(0)
    val result = call(reader)
    queries.get() shouldBe 2
    result
  }

  "A snapshot transfer" should "return the revision and nodes of the same intervening edit" in {
    Using.resource(new StateDatabase()) { db =>
      val repo = open(db)
      val claim = repo.claim()
      val child = Id("1_2")
      val edit = Vector[Byte](2)
      val snapshot = transfer(db, repo.store) {
        repo.send(Write(claim.owner, claim.revision, child, edit)) shouldBe Changed(claim.revision + 1)
      }(_.read(claim.owner, None))
      snapshot shouldBe ReadResult.Snapshot(claim.revision + 1, Map(Id.TopLevel -> initial, child -> edit))
    }
  }

  it should "refuse the old acquisition after recovery within the same epoch" in {
    Using.resource(new StateDatabase()) { db =>
      val repo = open(db)
      val claim = repo.claim()
      val snapshot = transfer(db, repo.store) {
        repo.send(Release(claim.owner, KeepFor(Millis(5)))) shouldBe Released
        repo.send(Recover(claim.owner.lease, claim.owner.page, Discard)) shouldBe a[Claimed]
      }(_.read(claim.owner, None))
      snapshot shouldBe ReadResult.Lost
    }
  }

  it should "observe lease expiry recorded by a concurrent sweep before transferring any nodes" in {
    Using.resource(new StateDatabase()) { db =>
      val repo = open(db)
      val claim = repo.claim()
      val snapshot = transfer(db, repo.store) {
        db.at(10)
        transfer(db, repo.store)(())(_.expiredCandidates(1)) shouldBe
          List(ExpiryCandidate.Owned(claim.owner, claim.revision, 10))
      }(_.read(claim.owner, None))
      snapshot shouldBe ReadResult.Lost
    }
  }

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

  "The JDBC client" should "hand both lost replies and successful results to the service executor" in {
    Using.resource(new StateDatabase()) { db =>
      val peer = open(db)
      val operation = peer.queue(Reserve(peer.register(), pageKey))
      val fault = new Fault(db, after = true)
      val work = new ArrayDeque[Runnable]()
      val replies = new ArrayDeque[Runnable]()
      val client = PostgresStateRepository.open(fault.source, peer.store).client[Future](
        ExecutionContext.fromExecutor(work.addLast(_)), ExecutionContext.fromExecutor(replies.addLast(_))
      )

      // Run the JDBC worker again while delivery of the lost commit reply is stalled.
      fault.armed.set(true)
      val commit = client.commit(operation)
      work.remove().run()
      val lookup = client.resolve(operation)
      work.remove().run()
      commit.isCompleted shouldBe false
      lookup.isCompleted shouldBe false
      replies.remove().run()
      intercept[PostgresStateRepository.Failure](Await.result(commit, 5.seconds)).unresolved shouldBe true
      replies.remove().run()
      Await.result(lookup, 5.seconds) shouldBe a[Reserved]
    }
  }

  for (error <- List(new RejectedExecutionException(), new InterruptedException())) {
    it should s"preserve the outcome off the worker when delivery throws ${error.getClass.getSimpleName}" in {
      Using.resource(new StateDatabase()) { db =>
        val repo = open(db)
        val operation = repo.queue(Reserve(repo.register(), pageKey))
        val work = new ArrayDeque[Runnable]()
        val rejected = ExecutionContext.fromExecutor(_ => throw error)
        val client = repo.client[Future](ExecutionContext.fromExecutor(work.addLast(_)), rejected)
        val answer = client.commit(operation).map(value => (value, Thread.currentThread()))(ExecutionContext.parasitic)
        val worker = new Thread(work.remove())
        worker.start()
        val (value, deliveredBy) = Await.result(answer, 5.seconds)
        value shouldBe a[Reserved]
        deliveredBy should not be worker
      }
    }
  }

  for (lostReply <- List(false, true)) {
    val outcome = if (lostReply) "remain uncertain when only the retry is refused"
      else "give the next writer its turn when the first dispatch is refused"
    "A commit on a full JDBC executor" should outcome in {
      given StateSerializer[Byte] = value => Array(value)
      def await[A](future: Future[A]): A = Await.result(future, 10.seconds)

      Using.resource(new StateDatabase()) { db =>
        val peer = open(db)
        val claim = peer.claim()
        val fault = new Fault(db, after = true)
        val writer = PostgresStateRepository.open(fault.source, peer.store)
        val worker = ExecutionContext.fromExecutorService(Executors.newSingleThreadExecutor())
        try {
          val full = ExecutionContext.fromExecutor(_ => throw new RejectedExecutionException("JDBC queue full"))
          val saturated = writer.client[Future](full, ExecutionContext.global)
          val client = writer.client[Future](worker, ExecutionContext.global)
          val release = Promise[Unit]()
          val attempts = new CopyOnWriteArrayList[OperationId]()
          val repository = new StateRepository[Future] {
            export client.{admit, cancel, expiredCandidates, limits, read, resolve}
            def commit(id: OperationId): Future[Result] = release.future.flatMap { _ =>
              attempts.add(id)
              if (lostReply && attempts.size() == 1) {
                fault.armed.set(true)
                client.commit(id)
              } else if (id == attempts.get(0)) saturated.commit(id)
              else client.commit(id)
            }(ExecutionContext.parasitic)
          }
          val cell = new RemoteStateManager[Future](repository, claim, maxQueued = 1, supervision = None)
          val child = Id("1")
          val edit = cell.manager.write[Byte](Id.TopLevel, 2)
          val queued = cell.attachedManager.write[Byte](child, 3)
          release.success(())
          val expected = if (lostReply) {
            val id = intercept[RemoteStateManager.Uncertain](await(edit)).operation
            attempts.asScala.toList shouldBe List(id, id)
            intercept[RemoteStateManager.Uncertain](await(queued)).operation shouldBe id
            cell.uncertain shouldBe Some(id)
            await(cell.reconcile(id)) shouldBe Changed(claim.revision + 1)
            Map(Id.TopLevel -> Vector[Byte](2))
          } else {
            intercept[StateRepository.Rejected](await(edit)).reason shouldBe Rejection.Capacity
            await(queued)
            attempts.size() shouldBe 2
            peer.resolve(attempts.get(0)) shouldBe Pending
            Map(Id.TopLevel -> initial, child -> Vector[Byte](3))
          }
          cell.uncertain shouldBe None
          peer.read(claim.owner, None) shouldBe ReadResult.Snapshot(claim.revision + 1, expected)
        } finally worker.shutdownNow()
      }
    }
  }

  it should "keep a rejected task from committing later even if the executor retained it" in {
    Using.resource(new StateDatabase()) { db =>
      val repo = open(db)
      val id = repo.queue(Reserve(repo.register(), pageKey))
      val retained = new ArrayDeque[Runnable]()
      val worker = ExecutionContext.fromExecutor { task =>
        retained.addLast(task)
        throw new RejectedExecutionException("full")
      }
      val client = repo.client[Future](worker, ExecutionContext.global)
      intercept[StateRepository.DispatchRejected](Await.result(client.commit(id), 10.seconds))
      retained.remove().run()
      repo.resolve(id) shouldBe Pending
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

    val failureMode = if (after) "a lost commit reply" else "a lock timeout at each of read, admission and commit"
    "A remote manager" should s"apply one edit after $failureMode" in {
      given StateSerializer[Byte] = value => Array(value)
      Using.resource(new StateDatabase()) { db =>
        val peer = open(db)
        val claim = peer.claim()
        val fault = new Fault(db, after = true)
        val timed = proxy(classOf[DataSource], db.source) {
          case ("getConnection", acquire) =>
            val connection = acquire().asInstanceOf[Connection]
            Using.resource(connection.createStatement())(_.execute("SET lock_timeout = '100ms'"))
            connection
        }
        val writer = PostgresStateRepository.open(if (after) fault.source else timed, peer.store)
        val worker = Executors.newSingleThreadExecutor()
        try {
          val context = ExecutionContext.fromExecutor(worker)
          val client = peer.client[Future](context, ExecutionContext.global)
          val calls = new CopyOnWriteArrayList[String]()
          val failures = new CopyOnWriteArrayList[PostgresStateRepository.Failure]()
          val commits = new CopyOnWriteArrayList[OperationId]()
          val repository = new StateRepository[Future] {
            export client.{cancel, expiredCandidates, limits, resolve}
            // Hold the real store lock through each first call. Roll back
            // before delivering its failure, so the retry has a free store.
            private def attempt[A](stage: String)(blocked: => A, direct: => Future[A]): Future[A] = {
              val first = !calls.contains(stage)
              calls.add(stage)
              if (!first || (after && stage != "commit")) direct
              else Future {
                if (after) {
                  fault.armed.set(true)
                  blocked
                } else withStoreLock(db, peer.store)(_ => blocked)
              }(context).andThen {
                case scala.util.Failure(error: PostgresStateRepository.Failure) => failures.add(error)
              }(ExecutionContext.parasitic)
            }
            def read(owner: Owner, cached: Option[Long]): Future[ReadResult] =
              attempt("read")(writer.read(owner, cached), client.read(owner, cached))
            def admit(command: Command): Future[Either[Rejection, OperationId]] =
              attempt("admit")(writer.admit(command), client.admit(command))
            def commit(id: OperationId): Future[Result] = {
              commits.add(id)
              attempt("commit")(writer.commit(id), client.commit(id))
            }
          }
          val remote = new RemoteStateManager[Future](repository, claim, maxQueued = 1, supervision = None)
          Await.result(remote.manager.write[Byte](Id.TopLevel, 2), 10.seconds)
          val expected = if (after) List("read", "admit", "commit", "commit")
            else List("read", "read", "admit", "admit", "commit", "commit")
          calls.asScala.toList shouldBe expected
          failures.size() shouldBe (if (after) 1 else 3)
          failures.asScala.foreach { error =>
            error.unresolved shouldBe after
            if (!after) error.getCause.asInstanceOf[SQLException].getSQLState shouldBe "55P03"
          }
          commits.get(1) shouldBe commits.get(0)
          remote.uncertain shouldBe None
          peer.resolve(commits.get(0)) shouldBe Changed(claim.revision + 1)
          peer.read(claim.owner, None) shouldBe
            ReadResult.Snapshot(claim.revision + 1, Map(Id.TopLevel -> Vector[Byte](2)))
        } finally worker.shutdownNow()
      }
    }

    "A remote manager" should s"reconcile two lost JDBC replies and validate peer changes (submitted=$after)" in {
      given StateSerializer[Byte] = value => Array(value)
      given StateDeserializer[Byte] = _.headOption
      def await[A](future: Future[A]): A = Await.result(future, 10.seconds)

      Using.resource(new StateDatabase()) { db =>
        val peer = open(db)
        val claim = peer.claim()
        val fault = new Fault(db, after)
        val worker = Executors.newSingleThreadExecutor()
        try {
          val client = PostgresStateRepository.open(fault.source, peer.store)
            .client[Future](ExecutionContext.fromExecutor(worker), ExecutionContext.global)
          val repository = new StateRepository[Future] {
            export client.{admit, cancel, expiredCandidates, limits, read, resolve}
            private val attempts = new AtomicInteger()
            def commit(id: OperationId): Future[Result] = {
              // Drop both replies for this edit, allowing later edits through.
              if (attempts.incrementAndGet() <= 2) fault.armed.set(true)
              client.commit(id)
            }
          }
          val remote = new RemoteStateManager[Future](repository, claim, maxQueued = 1, supervision = None)
          val root = Id.TopLevel
          await(remote.manager.read[Byte](root)) shouldBe Some(1.toByte)
          val failure = intercept[RemoteStateManager.Uncertain](await(remote.manager.write[Byte](root, 2)))
          failure.getCause.asInstanceOf[PostgresStateRepository.Failure].unresolved shouldBe true
          val id = failure.operation
          remote.uncertain shouldBe Some(id)
          intercept[RemoteStateManager.Uncertain](await(remote.attachedManager.snapshot)).operation shouldBe id
          val changed = Changed(claim.revision + 1)
          peer.resolve(id) shouldBe (if (after) changed else Pending)
          val outcome = if (after) changed else Rejected(Rejection.Cancelled)
          await(remote.reconcile(id)) shouldBe outcome
          peer.commit(id) shouldBe outcome
          remote.uncertain shouldBe None
          await(remote.attachedManager.read[Byte](root)) shouldBe Some(if (after) 2.toByte else 1.toByte)

          val revision = if (after) claim.revision + 1 else claim.revision
          peer.send(Write(claim.owner, revision, root, Vector[Byte](3))) shouldBe Changed(revision + 1)
          await(remote.manager.read[Byte](root)) shouldBe Some(3.toByte)
          await(remote.attachedManager.write[Byte](root, 4))
          peer.send(Release(claim.owner, KeepFor(Millis(5)))) shouldBe Released
          val next = peer.send(Recover(claim.owner.lease, claim.owner.page, Discard)).asInstanceOf[Claimed]
          intercept[StateRepository.Rejected](await(remote.manager.delete(root))).reason shouldBe Rejection.Lost
          peer.read(next.owner, None) shouldBe ReadResult.Snapshot(next.revision, Map(root -> Vector[Byte](4)))
        } finally worker.shutdownNow()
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
      val op = repo.queue(Reserve(repo.register(), pageKey))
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

  "Admission capacity" should "count only receipts from its own store in a shared schema" in {
    Using.resource(new StateDatabase()) { db =>
      val policy = limits.copy(operations = 2)
      val busy = open(db, policy)
      val quiet = open(db, policy)
      val request = Register(InstanceId(UUID.randomUUID()))
      List.fill(2)(busy.queue(request).value) shouldBe List(1L, 2L)
      db.at(policy.commitWithin.value + policy.retryFor.value)

      // The busy store has forgotten its first two receipts. The quiet store's
      // lower operation id must not make the busy store appear full.
      quiet.queue(request).value shouldBe 1L
      List.fill(2)(busy.queue(request).value) shouldBe List(3L, 4L)
      busy.admit(request) shouldBe Left(Rejection.Capacity)
      quiet.queue(request).value shouldBe 2L
    }
  }

  for (protocol <- List("admission", "observation", "retirement")) {
    it should s"reject an old $protocol protocol at open and on an existing client" in {
      Using.resource(new StateDatabase()) { db =>
        val repo = open(db, limits.copy(namespace = Namespace.Guarded))
        val lease = repo.register()
        val page = repo.send(Reserve(lease, pageKey)).asInstanceOf[Reserved].render.page
        val alter = protocol match {
          case "admission"   => "ALTER FUNCTION spoonbill_state_admit_v3 RENAME TO spoonbill_state_admit_v2"
          case "observation" => "DROP FUNCTION spoonbill_state_source_v1"
          case "retirement"  => "DROP FUNCTION spoonbill_state_retire_v1"
        }
        Using.resource(db.source.getConnection) { connection =>
          Using.resource(connection.createStatement())(_.executeUpdate(alter))
        }
        def incompatible(call: => Any): Unit = {
          val error = intercept[PostgresStateRepository.Failure](call)
          error.unresolved shouldBe false
          error.invalidatesLease shouldBe true
          error.getCause.asInstanceOf[SQLException].getSQLState shouldBe "42883"
        }
        incompatible(PostgresStateRepository.open(db.source, repo.store))
        protocol match {
          case "admission"   => incompatible(repo.admit(Renew(lease)))
          case "observation" => incompatible(repo.observe(lease, page))
          case "retirement"  => incompatible(repo.retire(lease))
        }
      }
    }
  }

  it should "roll back a failed admission and reclaim receipt capacity after waiting for the store lock" in {
    Using.resource(new StateDatabase()) { db =>
      val policy = limits.copy(leaseFor = Millis(100), operations = 7, renewals = 1, releases = 2)
      val repo = open(db, policy)
      val owner = repo.claim().owner // Fills all four ordinary places.
      val renew = Renew(owner.lease)
      Using.resource(db.source.getConnection) { connection =>
        Using.resource(connection.createStatement()) { query =>
          query.executeUpdate(
            "ALTER TABLE spoonbill_state_operation ADD CONSTRAINT refuse_renewal CHECK (action <> 'Renew')"
          )
          intercept[PostgresStateRepository.Failure](repo.admit(renew))
          query.executeUpdate("ALTER TABLE spoonbill_state_operation DROP CONSTRAINT refuse_renewal")
        }
      }
      val first = repo.queue(renew)
      first.value shouldBe owner.acquisition + 1
      repo.commit(first) shouldBe Renewed
      val release = Release(owner, Discard)
      repo.cancel(repo.queue(release)) shouldBe Rejected(Rejection.Cancelled)
      val last = repo.queue(release)
      repo.commit(last) shouldBe Released
      val end = policy.commitWithin.value + policy.retryFor.value
      db.at(end - 1)
      repo.admit(renew) shouldBe Left(Rejection.Capacity)
      val executor = Executors.newSingleThreadExecutor()
      try {
        val client = repo.client[Future](ExecutionContext.fromExecutor(executor), ExecutionContext.global)
        val next = blocked(db, repo.store, end)(client.admit(renew)).toOption.get
        next.value shouldBe last.value + 1
        repo.commit(next) shouldBe Renewed
        repo.resolve(first) shouldBe Unknown
        repo.resolve(last) shouldBe Unknown
      } finally executor.shutdownNow()
    }
  }

  it should "grant the last release budget to only one of two concurrent claims on different pages" in {
    Using.resource(new StateDatabase()) { db =>
      val policy = limits.copy(leaseFor = Millis(100), renewals = 1, releases = 2)
      val repo = open(db, policy)
      val peer = PostgresStateRepository.open(StateDatabase.source(db.schema), repo.store)
      val lease = repo.register()
      val claims = List(repo -> pageKey, peer -> Qsid.of("device", "other").viewKey).map { case (client, key) =>
        val token = client.send(Reserve(lease, key)).asInstanceOf[Reserved].render
        client.send(Publish(token, initial, Millis(100))) shouldBe Published(token.page)
        val command = Claim(lease, token.page, Discard)
        (client, command, client.queue(command))
      }
      val workers = Executors.newFixedThreadPool(2)
      try {
        given ExecutionContext = ExecutionContext.fromExecutor(workers)
        val start = new java.util.concurrent.CyclicBarrier(2)
        val pending = Future.traverse(claims) { case (client, command, id) =>
          Future {
            start.await(5, java.util.concurrent.TimeUnit.SECONDS)
            (command, client.commit(id))
          }
        }
        val results = Await.result(pending, 10.seconds)
        val winner = results.collectFirst { case (_, Claimed(owner, _)) => owner }.get
        val refused = results.collectFirst { case (command, Rejected(Rejection.Capacity)) => command }.get
        repo.send(Release(winner, Discard)) shouldBe Released
        peer.send(refused) shouldBe Rejected(Rejection.Capacity) // The release receipt is still retained.
        db.at(policy.commitWithin.value + policy.retryFor.value)
        peer.send(refused) shouldBe a[Claimed]
      } finally workers.shutdownNow()
    }
  }

  "An expiry sweep" should "exclude due pages of another store in the same schema" in {
    Using.resource(new StateDatabase()) { db =>
      val repo = open(db)
      val other = open(db)
      val token = other.send(Reserve(other.register(), pageKey)).asInstanceOf[Reserved].render
      db.at(5)
      other.expiredCandidates(1) shouldBe List(ExpiryCandidate.Rendering(token, 5))
      repo.expiredCandidates(1) shouldBe empty
    }
  }

  "Stored receipts" should "drop command bytes on settlement and expiry while keeping the outcomes" in {
    Using.resource(new StateDatabase()) { db =>
      val repo = open(db)
      val claim = repo.claim()
      val edit = Vector[Byte](2, 3)
      def write(): OperationId = repo.queue(Write(claim.owner, claim.revision, Id.TopLevel, edit))
      def payload(id: OperationId): Option[Vector[Byte]] = Using.resource(db.source.getConnection) { connection =>
        val sql = "SELECT payload FROM spoonbill_state_operation WHERE store_id = ? AND operation_id = ?"
        Using.resource(connection.prepareStatement(sql)) { query =>
          query.setObject(1, id.store.value)
          query.setLong(2, id.value)
          Using.resource(query.executeQuery()) { rows =>
            rows.next() shouldBe true
            Option(rows.getBytes(1)).map(_.toVector)
          }
        }
      }

      val applied = write()
      val delayed = write()
      payload(applied) shouldBe Some(edit)
      repo.commit(applied) shouldBe Changed(claim.revision + 1)
      payload(applied) shouldBe None
      payload(delayed) shouldBe Some(edit)
      db.at(limits.commitWithin.value)
      repo.resolve(delayed) shouldBe Rejected(Rejection.Expired)
      payload(delayed) shouldBe None
      repo.resolve(applied) shouldBe Changed(claim.revision + 1)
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
