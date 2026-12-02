package spoonbill.security.jdbc

import java.io.PrintWriter
import java.lang.reflect.{InvocationTargetException, Method, Proxy}
import java.security.{MessageDigest, SecureRandom}
import java.sql.{Connection, DriverManager, SQLException, SQLFeatureNotSupportedException}
import java.time.Instant
import java.util.{Properties, UUID}
import java.util.concurrent.{CompletableFuture, TimeUnit}
import java.util.concurrent.atomic.{AtomicBoolean, AtomicReference}
import java.util.logging.Logger
import javax.sql.DataSource
import org.scalatest.flatspec.AsyncFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.concurrent.{ExecutionContext, Future, Promise, blocking}
import scala.util.Using
import spoonbill.performance.PerformanceProbe
import spoonbill.security.transaction.OperationError

/** Opt in with a disposable PostgreSQL JDBC URL. No in-memory SQL substitute is
  * used: row locking, restart recovery and transaction rollback are exercised on
  * real independent JDBC connections. Tests create namespaced fixtures only.
  */
class JdbcBrowserSessionsSpec extends AsyncFlatSpec with Matchers {
  private val initialTime = Instant.parse("2026-10-05T12:00:00Z")
  private def accepted[E, A](result: Either[E, A]): A = result.fold(error => fail(error.toString), identity)
  private def digestBytes(): Array[Byte] = {
    val random = new Array[Byte](32)
    new SecureRandom().nextBytes(random)
    MessageDigest.getInstance("SHA-256").digest(random)
  }

  private def digest(): JdbcBindingDigest = accepted(JdbcBindingDigest.read(digestBytes()))
  private def tokenDigest(): JdbcTokenDigest = accepted(JdbcTokenDigest.read(digestBytes()))

  private class Fixture {
    private val url = sys.env.getOrElse("SPOONBILL_JDBC_TEST_URL", cancel("Set SPOONBILL_JDBC_TEST_URL to a disposable PostgreSQL database"))
    val dataSource: DataSource = new DataSource {
      private def properties: Properties = {
        val result = new Properties()
        sys.env.get("SPOONBILL_JDBC_TEST_USER").foreach(result.setProperty("user", _))
        sys.env.get("SPOONBILL_JDBC_TEST_PASSWORD").foreach(result.setProperty("password", _))
        result
      }
      def getConnection: Connection = DriverManager.getConnection(url, properties)
      def getConnection(user: String, password: String): Connection = DriverManager.getConnection(url, user, password)
      def getLogWriter: PrintWriter = throw new SQLFeatureNotSupportedException()
      def setLogWriter(writer: PrintWriter): Unit = throw new SQLFeatureNotSupportedException()
      def getLoginTimeout: Int = 0
      def setLoginTimeout(seconds: Int): Unit = throw new SQLFeatureNotSupportedException()
      def getParentLogger: Logger = Logger.getLogger("spoonbill.jdbc.test")
      def isWrapperFor(kind: Class[?]): Boolean = false
      def unwrap[T](kind: Class[T]): T = throw new SQLException("Not a wrapper")
    }
    val realm = "test-" + UUID.randomUUID().toString
    val clock = new AtomicReference(initialTime)
    val hooks: HostSessionHooks = new HostSessionHooks {
      def isCurrent(connection: Connection, sessionId: UUID, now: Instant): Boolean =
        Using.resource(connection.prepareStatement("SELECT valid FROM spoonbill_jdbc_test_host WHERE session_id = ? FOR UPDATE")) { query =>
          query.setObject(1, sessionId)
          Using.resource(query.executeQuery())(rows => rows.next() && rows.getBoolean(1))
        }
      def acknowledge(connection: Connection, completionId: UUID, sessionId: UUID, now: Instant): Unit =
        Using.resource(connection.prepareStatement("UPDATE spoonbill_jdbc_test_host SET acknowledged = TRUE WHERE session_id = ? AND completion_id = ?")) { query =>
          query.setObject(1, sessionId); query.setObject(2, completionId)
          if (query.executeUpdate() != 1) throw new IllegalStateException("Missing host fixture")
        }
    }
    def store: JdbcBrowserSessions = new JdbcBrowserSessions(realm, "session", () => clock.get(), hooks)
    Using.resource(dataSource.getConnection) { connection =>
      store.initialize(connection)
      Using.resource(connection.createStatement())(_.executeUpdate("""CREATE TABLE IF NOT EXISTS spoonbill_jdbc_test_host (
        session_id UUID PRIMARY KEY, completion_id UUID NOT NULL, valid BOOLEAN NOT NULL,
        acknowledged BOOLEAN NOT NULL DEFAULT FALSE)"""))
    }

    def prepared(binding: JdbcBindingDigest, generation: Long): PreparedBrowserSession =
      PreparedBrowserSession(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), binding, tokenDigest(), generation,
        initialTime.plusSeconds(600), initialTime.plusSeconds(60))

    def insertHost(connection: Connection, prepared: PreparedBrowserSession): Unit =
      Using.resource(connection.prepareStatement("INSERT INTO spoonbill_jdbc_test_host (session_id, completion_id, valid) VALUES (?, ?, TRUE)")) { query =>
        query.setObject(1, prepared.hostSessionId); query.setObject(2, prepared.hostCompletionId); query.executeUpdate(); ()
      }

    def insertSlot(binding: JdbcBindingDigest): Long =
      Using.resource(dataSource.getConnection) { connection =>
        Using.resource(connection.prepareStatement(
          "INSERT INTO spoonbill_browser_slot(realm,namespace,binding_hash,generation) VALUES (?,'session',?,0)"
        )) { query =>
          query.setString(1, realm); query.setBytes(2, binding.bytes); query.executeUpdate() shouldBe 1
        }
        0L
      }

    def transaction[A](body: Connection => A, source: DataSource = dataSource): Either[OperationError, A] =
      JdbcTransactions.run[OperationError, A](source, OperationError.StorageFailure, OperationError.StorageFailure) { connection =>
        try Right(body(connection))
        catch { case error: JdbcAuthException => Left(error.error) }
      }

    def activate(token: JdbcTokenDigest, binding: JdbcBindingDigest): Either[OperationError, ActiveBrowserSession] =
      transaction(store.activateIn(_, token, binding))

    def logout(binding: JdbcBindingDigest): Either[OperationError, Long] = transaction(store.logoutIn(_, binding))

    def authorize[P](binding: JdbcBindingDigest, token: Option[JdbcTokenDigest], host: HostSessionAuthorization[P],
      generation: Option[Long] = None): Either[OperationError, JdbcBrowserAuthorization[P]] =
      transaction(store.authorizeObservedIn(_, binding, token, host, generation, None, allowPending = false)._1)

    def persistNew(prepared: PreparedBrowserSession): PreparedReceipt =
      Using.resource(dataSource.getConnection) { connection =>
        connection.setAutoCommit(false)
        try {
          insertHost(connection, prepared)
          val result = store.prepareNew(connection, prepared)
          connection.commit()
          result
        } catch { case error: Throwable => connection.rollback(); throw error }
      }

    def browserCounts: Vector[Long] = Using.resource(dataSource.getConnection) { connection =>
      Vector("spoonbill_browser_session", "spoonbill_browser_completion").map { table =>
        Using.resource(connection.prepareStatement(s"SELECT count(*) FROM $table WHERE realm=? AND namespace='session'")) { query =>
          query.setString(1, realm)
          Using.resource(query.executeQuery()) { rows => rows.next(); rows.getLong(1) }
        }
      }
    }

    def hostFlag(sessionId: UUID, column: String): Option[Boolean] = {
      require(Set("valid", "acknowledged").contains(column))
      Using.resource(dataSource.getConnection) { connection =>
        Using.resource(connection.prepareStatement(s"SELECT $column FROM spoonbill_jdbc_test_host WHERE session_id = ?")) { query =>
          query.setObject(1, sessionId)
          Using.resource(query.executeQuery())(rows => if (rows.next()) Some(rows.getBoolean(1)) else None)
        }
      }
    }
  }

  private def concurrent[A](operations: Vector[() => A]): Future[Vector[A]] = {
    val start = Promise[Unit]()
    val running = operations.map(operation => start.future.map(_ => blocking(operation()))(ExecutionContext.global))
    start.success(())
    Future.sequence(running)
  }

  private def beforeStatements(source: DataSource)(before: (Connection, String) => Unit): DataSource = {
    def invoke(target: AnyRef, method: Method, arguments: Array[Object]): Object =
      try method.invoke(target, arguments*)
      catch { case error: InvocationTargetException => throw error.getCause }
    def proxy[A](kind: Class[A])(run: (Method, Array[Object]) => Object): A =
      Proxy.newProxyInstance(getClass.getClassLoader, Array(kind),
        (_, method, arguments) => run(method, Option(arguments).getOrElse(Array.empty[Object]))).asInstanceOf[A]
    proxy(classOf[DataSource]) { (method, arguments) =>
      val result = invoke(source, method, arguments)
      if (method.getName == "getConnection") {
        val connection = result.asInstanceOf[Connection]
        proxy(classOf[Connection]) { (method, arguments) =>
          if (method.getName == "prepareStatement") before(connection, arguments(0).asInstanceOf[String])
          invoke(connection, method, arguments)
        }
      } else result
    }
  }

  private def bounded[A](promise: Promise[A]): Future[A] = {
    CompletableFuture.delayedExecutor(10, TimeUnit.SECONDS).execute(() => {
      promise.tryFailure(new IllegalStateException("Synthetic preparation coordination deadline")); ()
    })
    promise.future
  }

  private def backendId(connection: Connection): Int = Using.resource(connection.createStatement()) { query =>
    Using.resource(query.executeQuery("SELECT pg_backend_pid()")) { rows => rows.next(); rows.getInt(1) }
  }

  private def awaitBlocked(db: Fixture, waiting: Int, blocker: Int): Future[Unit] = Future(blocking {
    Using.resource(db.dataSource.getConnection) { connection =>
      val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
      @scala.annotation.tailrec def poll(): Unit = {
        val blocked = Using.resource(connection.prepareStatement("SELECT ?=ANY(pg_blocking_pids(?))")) { query =>
          query.setInt(1, blocker); query.setInt(2, waiting)
          Using.resource(query.executeQuery()) { rows => rows.next(); rows.getBoolean(1) }
        }
        if (blocked) ()
        else if (System.nanoTime() >= deadline) fail("Preparation did not wait on the expected transaction")
        else { Thread.`yield`(); poll() }
      }
      poll()
    }
  })(ExecutionContext.global)

  private def prepareNewObserved(db: Fixture, prepared: PreparedBrowserSession, pid: Promise[Int]): Future[PreparedReceipt] =
    Future(blocking {
      Using.resource(db.dataSource.getConnection) { connection =>
        connection.setAutoCommit(false)
        try {
          db.insertHost(connection, prepared)
          pid.trySuccess(backendId(connection))
          val receipt = db.store.prepareNew(connection, prepared)
          connection.commit()
          receipt
        } catch { case error: Throwable => connection.rollback(); throw error }
      }
    })(ExecutionContext.global)

  "Joined browser session transactions" should "fence anonymous authorization by generation without accepting missing or invalid credentials" in {
    val db = new Fixture
    val binding = digest()
    val generation = db.insertSlot(binding)
    val authorization = new HostSessionAuthorization[UUID] {
      def authorize(connection: Connection, sessionId: UUID, now: Instant): Option[UUID] =
        if (db.hooks.isCurrent(connection, sessionId, now)) Some(sessionId) else None
    }
    db.authorize(binding, None, authorization, Some(generation)) shouldBe
      Right(JdbcBrowserAuthorization.Anonymous(generation))
    db.authorize(binding, Some(tokenDigest()), authorization, Some(generation)) shouldBe Left(OperationError.NotPrepared)
    val prepared = db.prepared(binding, generation)
    db.persistNew(prepared)
    db.authorize(binding, Some(prepared.tokenHash), authorization) shouldBe Left(OperationError.HostDenied)
    accepted(db.activate(prepared.tokenHash, binding))
    db.authorize(binding, None, authorization) shouldBe Left(OperationError.HostDenied)
    val next = accepted(db.logout(binding))
    db.authorize(binding, None, authorization, Some(generation)) shouldBe Left(OperationError.HostDenied)
    db.authorize(binding, None, authorization, Some(next)) shouldBe Right(JdbcBrowserAuthorization.Anonymous(next))
    db.authorize(binding, Some(prepared.tokenHash), authorization, Some(next)) shouldBe Left(OperationError.HostDenied)
  }

  it should "reject a different binding before host authorization for pending and active sessions" in {
    val db = new Fixture
    val binding = digest()
    val other = digest()
    val prepared = db.prepared(binding, db.insertSlot(binding))
    db.persistNew(prepared)
    db.insertSlot(other)

    val host = new HostSessionAuthorization[UUID] {
      def authorize(connection: Connection, sessionId: UUID, now: Instant): Option[UUID] =
        fail("A binding mismatch must be refused before resolving the host")
    }
    val fence = JdbcViewFence("view", UUID.randomUUID(), 1L)
    def assertDenied(): org.scalatest.Assertion = {
      db.activate(prepared.tokenHash, other) shouldBe Left(OperationError.HostDenied)
      db.authorize(other, Some(prepared.tokenHash), host) shouldBe Left(OperationError.HostDenied)
      db.transaction { connection =>
        db.store.authorizeHeldIn[UUID](connection, other, prepared.tokenHash, 0L, fence,
          _ => fail("A binding mismatch must be refused before locking the host"),
          () => fail("A binding mismatch must be refused before sampling the clock"))
      } shouldBe Left(OperationError.HostDenied)
    }
    assertDenied()
    accepted(db.activate(prepared.tokenHash, binding)).hostSessionId shouldBe prepared.hostSessionId
    assertDenied()
  }

  it should "reject a changed typed host identity instead of adopting it after slot locking" in {
    val db = new Fixture
    val binding = digest()
    val prepared = db.prepared(binding, db.insertSlot(binding))
    db.persistNew(prepared)
    accepted(db.activate(prepared.tokenHash, binding))
    val first = new AtomicBoolean(true)
    val authorization = new HostSessionAuthorization[(UUID, Long)] {
      def authorize(connection: Connection, sessionId: UUID, now: Instant): Option[(UUID, Long)] = {
        db.hooks.isCurrent(connection, sessionId, now) shouldBe true
        Some(sessionId -> (if (first.getAndSet(false)) 1L else 2L))
      }
    }
    db.authorize(binding, Some(prepared.tokenHash), authorization) shouldBe Left(OperationError.HostDenied)
  }

  it should "resample expiry after resolving the typed principal under host locks" in {
    val db = new Fixture
    val binding = digest()
    val prepared = db.prepared(binding, db.insertSlot(binding))
    db.persistNew(prepared)
    accepted(db.activate(prepared.tokenHash, binding))
    val authorization = new HostSessionAuthorization[UUID] {
      def authorize(connection: Connection, sessionId: UUID, now: Instant): Option[UUID] = {
        db.hooks.isCurrent(connection, sessionId, now) shouldBe true
        db.clock.set(prepared.sessionExpiresAt)
        Some(sessionId)
      }
    }
    db.authorize(binding, Some(prepared.tokenHash), authorization) shouldBe Left(OperationError.Expired)
  }

  it should "leave typed authorization and protected writes under the caller's transaction ownership" in {
    val db = new Fixture
    val binding = digest()
    val prepared = db.prepared(binding, db.insertSlot(binding))
    db.persistNew(prepared)
    val active = accepted(db.activate(prepared.tokenHash, binding))
    val authorization = new HostSessionAuthorization[UUID] {
      def authorize(connection: Connection, sessionId: UUID, now: Instant): Option[UUID] =
        if (db.hooks.isCurrent(connection, sessionId, now)) Some(sessionId) else None
    }
    Using.resource(db.dataSource.getConnection) { connection =>
      intercept[JdbcAuthException](db.store.authorizeObservedIn(connection, binding, Some(prepared.tokenHash), authorization, None, None, false)._1).error shouldBe
        OperationError.TransactionRequired
      connection.setAutoCommit(false)
      try {
        db.store.authorizeObservedIn(connection, binding, Some(prepared.tokenHash), authorization, Some(active.generation), None, false)._1 shouldBe
          JdbcBrowserAuthorization.Authenticated(active, prepared.hostSessionId)
        Using.resource(connection.prepareStatement("UPDATE spoonbill_jdbc_test_host SET valid=FALSE WHERE session_id=?")) { query =>
          query.setObject(1, prepared.hostSessionId); query.executeUpdate()
        }
        intercept[JdbcAuthException](db.store.authorizeObservedIn(connection, binding, Some(prepared.tokenHash), authorization, None, None, false)._1).error shouldBe
          OperationError.HostDenied
      } finally connection.rollback()
    }
    db.hostFlag(prepared.hostSessionId, "valid") shouldBe Some(true)
    db.authorize(binding, Some(prepared.tokenHash), authorization) shouldBe
      Right(JdbcBrowserAuthorization.Authenticated(active, prepared.hostSessionId))
  }

  it should "hold typed host authority before waiting on the slot and reject expiry during that wait" in {
    val db = new Fixture
    val binding = digest()
    val prepared = db.prepared(binding, db.insertSlot(binding))
    db.persistNew(prepared)
    accepted(db.activate(prepared.tokenHash, binding))
    val blocker = db.dataSource.getConnection
    blocker.setAutoCommit(false)
    Using.resource(blocker.prepareStatement("""SELECT generation FROM spoonbill_browser_slot
      WHERE realm=? AND namespace='session' AND binding_hash=? FOR UPDATE""")) { query =>
      query.setString(1, db.realm); query.setBytes(2, binding.bytes)
      Using.resource(query.executeQuery())(_.next() shouldBe true)
    }
    val observed = Promise[Int]()
    val authorization = new HostSessionAuthorization[UUID] {
      def authorize(connection: Connection, sessionId: UUID, now: Instant): Option[UUID] = {
        val accepted = db.hooks.isCurrent(connection, sessionId, now)
        observed.trySuccess(backendId(connection))
        Option.when(accepted)(sessionId)
      }
    }
    val pending = Future(blocking(db.authorize(binding, Some(prepared.tokenHash), authorization)))(ExecutionContext.global)
    (for {
      pid <- bounded(observed)
      _ <- awaitBlocked(db, pid, backendId(blocker))
      _ = db.clock.set(prepared.sessionExpiresAt)
      _ = blocker.rollback()
      result <- pending
    } yield result shouldBe Left(OperationError.Expired)).transform { result =>
      blocker.rollback(); blocker.close(); result
    }
  }

  it should "prepare new browser records in two statements while retaining caller transaction ownership" in {
    val db = new Fixture
    val binding = digest()
    val prepared = db.prepared(binding, db.insertSlot(binding))
      .copy(completionExpiresAt = initialTime.plusSeconds(60).plusNanos(789))
    val probe = new PerformanceProbe(db.dataSource)
    Using.resource(probe.dataSource.getConnection) { connection =>
      connection.setAutoCommit(false)
      try {
        db.insertHost(connection, prepared)
        val (_, measured) = probe.measure(db.store.prepareNew(connection, prepared))
        // Lock the slot, then append the session and completion together.
        measured.counts.sqlExecutions shouldBe 2L
        measured.counts.commits shouldBe 0L
        measured.counts.rollbacks shouldBe 0L
        measured.counts.autoCommitChanges shouldBe 0L
        measured.counts.connections shouldBe 0L
        connection.isClosed shouldBe false
        connection.getAutoCommit shouldBe false
      } finally connection.rollback()
    }
    db.hostFlag(prepared.hostSessionId, "valid") shouldBe None
    db.browserCounts shouldBe Vector(0L, 0L)
  }

  it should "reject an exact strict duplicate instead of recovering its receipt and roll back new host work" in {
    val db = new Fixture
    val binding = digest()
    val prepared = db.prepared(binding, db.insertSlot(binding))
    db.persistNew(prepared)
    val newHostWork = db.prepared(binding, prepared.expectedSlotGeneration)
    Using.resource(db.dataSource.getConnection) { connection =>
      connection.setAutoCommit(false)
      try {
        db.insertHost(connection, newHostWork)
        intercept[JdbcAuthException](db.store.prepareNew(connection, prepared)).error shouldBe OperationError.CapacityOrConflict
      } finally connection.rollback()
    }
    db.hostFlag(newHostWork.hostSessionId, "valid") shouldBe None
    db.browserCounts shouldBe Vector(1L, 1L)
  }

  it should "roll back a conflicting strict completion from another slot without an orphan session" in {
    val db = new Fixture
    val firstBinding = digest()
    val secondBinding = digest()
    val first = db.prepared(firstBinding, db.insertSlot(firstBinding))
    val conflicting = db.prepared(secondBinding, db.insertSlot(secondBinding)).copy(completionId = first.completionId)
    db.persistNew(first)
    intercept[JdbcAuthException](db.persistNew(conflicting)).error shouldBe OperationError.CapacityOrConflict
    db.hostFlag(conflicting.hostSessionId, "valid") shouldBe None
    db.browserCounts shouldBe Vector(1L, 1L)
  }

  it should "commit at most one strict preparation across racing exact duplicates" in {
    val db = new Fixture
    val binding = digest()
    val prepared = db.prepared(binding, db.insertSlot(binding))
    Using.resource(db.dataSource.getConnection)(db.insertHost(_, prepared))
    concurrent(Vector.fill(2)(() => Using.resource(db.dataSource.getConnection) { connection =>
      connection.setAutoCommit(false)
      try {
        val receipt = db.store.prepareNew(connection, prepared)
        connection.commit()
        Right(receipt)
      } catch { case error: JdbcAuthException => connection.rollback(); Left(error.error) }
    })).map { results =>
      results.count(_.isRight) shouldBe 1
      results.count(_ == Left(OperationError.CapacityOrConflict)) shouldBe 1
      db.browserCounts shouldBe Vector(1L, 1L)
    }
  }

  it should "reject missing slots stale generations and expired strict preparation before insertion" in {
    val db = new Fixture
    val binding = digest()
    val captured = db.insertSlot(binding)
    val stale = db.prepared(binding, captured)
    val current = accepted(db.logout(binding))
    val rejected = Vector(
      stale -> OperationError.HostDenied,
      db.prepared(binding, -1L) -> OperationError.HostDenied,
      db.prepared(digest(), 0L) -> OperationError.NotPrepared,
      db.prepared(binding, current).copy(completionExpiresAt = initialTime) -> OperationError.Expired,
      db.prepared(binding, current).copy(sessionExpiresAt = initialTime) -> OperationError.Expired,
      db.prepared(binding, current).copy(completionExpiresAt = initialTime.plusSeconds(601)) -> OperationError.Expired)
    rejected.foreach { case (prepared, expected) =>
      intercept[JdbcAuthException](db.persistNew(prepared)).error shouldBe expected
      db.hostFlag(prepared.hostSessionId, "valid") shouldBe None
    }
    Using.resource(db.dataSource.getConnection) { connection =>
      intercept[JdbcAuthException](db.store.prepareNew(connection, stale)).error shouldBe OperationError.TransactionRequired
    }
    db.browserCounts shouldBe Vector(0L, 0L)
  }

  it should "resample expiry after strict preparation waits for the browser slot" in {
    val db = new Fixture
    val binding = digest()
    val prepared = db.prepared(binding, db.insertSlot(binding))
    val blocker = db.dataSource.getConnection
    blocker.setAutoCommit(false)
    Using.resource(blocker.prepareStatement("""SELECT generation FROM spoonbill_browser_slot
      WHERE realm=? AND namespace='session' AND binding_hash=? FOR UPDATE""")) { query =>
      query.setString(1, db.realm); query.setBytes(2, binding.bytes)
      Using.resource(query.executeQuery())(_.next())
    }
    val waiting = Promise[Int]()
    val preparation = prepareNewObserved(db, prepared, waiting)
    (for {
      pid <- bounded(waiting)
      _ <- awaitBlocked(db, pid, backendId(blocker))
      _ = db.clock.set(prepared.completionExpiresAt)
      _ = blocker.rollback()
      error <- preparation.failed
    } yield {
      error match {
        case denied: JdbcAuthException => denied.error shouldBe OperationError.Expired
        case _ => fail("Expected an expired preparation")
      }
      db.hostFlag(prepared.hostSessionId, "valid") shouldBe None
      db.browserCounts shouldBe Vector(0L, 0L)
    }).transform { result => blocker.rollback(); blocker.close(); result }
  }

  it should "roll back strict insertion if a unique-key wait ends after expiry when its competitor rolls back" in {
    val db = new Fixture
    val firstBinding = digest()
    val secondBinding = digest()
    val first = db.prepared(firstBinding, db.insertSlot(firstBinding))
    val second = db.prepared(secondBinding, db.insertSlot(secondBinding)).copy(completionId = first.completionId)
    val blocker = db.dataSource.getConnection
    blocker.setAutoCommit(false)
    db.insertHost(blocker, first)
    db.store.prepareNew(blocker, first)
    val waiting = Promise[Int]()
    val preparation = prepareNewObserved(db, second, waiting)
    (for {
      pid <- bounded(waiting)
      _ <- awaitBlocked(db, pid, backendId(blocker))
      _ = db.clock.set(second.completionExpiresAt)
      _ = blocker.rollback()
      error <- preparation.failed
    } yield {
      error match {
        case denied: JdbcAuthException => denied.error shouldBe OperationError.Expired
        case _ => fail("Expected an expired preparation")
      }
      db.hostFlag(first.hostSessionId, "valid") shouldBe None
      db.hostFlag(second.hostSessionId, "valid") shouldBe None
      db.browserCounts shouldBe Vector(0L, 0L)
    }).transform { result => blocker.rollback(); blocker.close(); result }
  }

  it should "choose one activation across independent connections and reject a delayed competing cookie" in {
    val db = new Fixture
    val binding = digest()
    val generation = db.insertSlot(binding)
    val prepared = Vector.fill(8)(db.prepared(binding, generation))
    prepared.foreach(db.persistNew)
    concurrent(prepared.map(value => () => db.activate(value.tokenHash, binding))).map { results =>
      results.count(_.isRight) shouldBe 1
      results.count(_ == Left(OperationError.HostDenied)) shouldBe 7
      val winner = prepared.zip(results).collectFirst { case (value, Right(_)) => value }.getOrElse(fail("No activation won"))
      prepared.filterNot(_ == winner).foreach { loser =>
        db.activate(loser.tokenHash, binding) shouldBe Left(OperationError.HostDenied)
      }
      db.activate(winner.tokenHash, binding).isRight shouldBe true
    }
  }

  it should "linearize logout against activation and keep every pending completion stale" in {
    val db = new Fixture
    val binding = digest()
    val prepared = db.prepared(binding, db.insertSlot(binding))
    db.persistNew(prepared)
    concurrent(Vector(
      () => db.activate(prepared.tokenHash, binding).map(_ => ()),
      () => db.logout(binding).map(_ => ())
    )).map { results =>
      results(1) shouldBe Right(())
      db.activate(prepared.tokenHash, binding) shouldBe Left(OperationError.HostDenied)
    }
  }

  it should "reject a zero-row logout generation fence before dependent writes and roll back the transaction" in {
    val db = new Fixture
    val binding = digest()
    val prepared = db.prepared(binding, db.insertSlot(binding))
    db.persistNew(prepared)
    val active = accepted(db.activate(prepared.tokenHash, binding))
    var changedGeneration = false
    var dependentWrite = false
    val source = beforeStatements(db.dataSource) { (connection, sql) =>
      val normalized = sql.replaceAll("\\s+", " ").trim
      if (normalized.startsWith("UPDATE spoonbill_browser_slot SET generation")) {
        // Fault injection after the slot read: real contenders cannot change
        // this locked row, so a race alone cannot exercise the SQL fence miss.
        Using.resource(connection.prepareStatement("""UPDATE spoonbill_browser_slot SET generation = ?
          WHERE realm = ? AND namespace = ? AND binding_hash = ?""")) { query =>
          query.setLong(1, active.generation + 7L); query.setString(2, db.realm)
          query.setString(3, "session"); query.setBytes(4, binding.bytes)
          query.executeUpdate() shouldBe 1
        }
        changedGeneration = true
      }
      if (normalized.startsWith("UPDATE spoonbill_browser_view")) dependentWrite = true
    }
    val probe = new PerformanceProbe(source)
    val (result, measured) = probe.measure(db.transaction(db.store.logoutIn(_, binding), probe.dataSource))
    changedGeneration shouldBe true
    result shouldBe Left(OperationError.HostDenied)
    dependentWrite shouldBe false
    measured.counts.commits shouldBe 0L
    measured.counts.rollbacks shouldBe 1L
    measured.activeConnectionsAfter shouldBe 0L
    db.activate(prepared.tokenHash, binding) shouldBe Right(active)
  }

  it should "roll back framework activation when host acknowledgment fails and allow safe recovery" in {
    val db = new Fixture
    val binding = digest()
    val prepared = db.prepared(binding, db.insertSlot(binding))
    db.persistNew(prepared)
    val failingHooks = new HostSessionHooks {
      def isCurrent(connection: Connection, id: UUID, now: Instant): Boolean = db.hooks.isCurrent(connection, id, now)
      def acknowledge(connection: Connection, completion: UUID, session: UUID, now: Instant): Unit = {
        db.hooks.acknowledge(connection, completion, session, now)
        throw new IllegalStateException("Simulated host acknowledgment failure")
      }
    }
    val failing = new JdbcBrowserSessions(db.realm, "session", () => db.clock.get(), failingHooks)
    db.transaction(failing.activateIn(_, prepared.tokenHash, binding)) shouldBe Left(OperationError.StorageFailure)
    db.hostFlag(prepared.hostSessionId, "acknowledged") shouldBe Some(false)
    db.activate(prepared.tokenHash, binding).isRight shouldBe true
  }

  it should "resample trusted time after host locking before activating an expired completion" in {
    val db = new Fixture
    val binding = digest()
    val prepared = db.prepared(binding, db.insertSlot(binding))
    db.persistNew(prepared)
    val first = new AtomicBoolean(true)
    val delayed = new HostSessionHooks {
      def isCurrent(connection: Connection, session: UUID, now: Instant): Boolean = {
        val valid = db.hooks.isCurrent(connection, session, now)
        if (first.getAndSet(false)) db.clock.set(prepared.completionExpiresAt)
        valid
      }
      def acknowledge(connection: Connection, completion: UUID, session: UUID, now: Instant): Unit =
        db.hooks.acknowledge(connection, completion, session, now)
    }
    val store = new JdbcBrowserSessions(db.realm, "session", () => db.clock.get(), delayed)
    db.transaction(store.activateIn(_, prepared.tokenHash, binding)) shouldBe Left(OperationError.Expired)
    db.hostFlag(prepared.hostSessionId, "acknowledged") shouldBe Some(false)
    db.transaction(db.store.slot(_, binding).map(_.generation)) shouldBe Right(Some(prepared.expectedSlotGeneration))
  }

}
