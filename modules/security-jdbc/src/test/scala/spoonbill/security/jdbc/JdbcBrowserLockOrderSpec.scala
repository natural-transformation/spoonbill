package spoonbill.security.jdbc

import java.io.PrintWriter
import java.lang.reflect.{InvocationHandler, InvocationTargetException, Method, Proxy}
import java.security.SecureRandom
import java.sql.{Connection, PreparedStatement, SQLException, SQLFeatureNotSupportedException, Timestamp}
import java.time.Instant
import java.util.{Base64, Properties, UUID}
import java.util.concurrent.{ConcurrentLinkedQueue, CountDownLatch, TimeUnit}
import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger, AtomicReference}
import java.util.logging.Logger
import javax.sql.DataSource
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.concurrent.{Await, ExecutionContext, Future}
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*
import scala.util.Using
import spoonbill.Qsid
import spoonbill.action.InvocationBinding
import spoonbill.auth.*
import spoonbill.effect.Effect
import spoonbill.security.Identifiers.{ConnectionId, InvocationId}
import spoonbill.security.transaction.*
import spoonbill.server.BrowserSessionToken

/**
 * Verifies the PostgreSQL lock order (`realm -> ceremony -> host -> slot -> view [-> material]`)
 * using both per-transaction statement execution traces and live two-connection lock contention
 * observed via `pg_stat_activity` and `pg_locks`.
 */
class JdbcBrowserLockOrderSpec extends AnyFlatSpec with Matchers {
  private given Effect[Future]                       = Effect.futureEffect
  private given ExecutionContext                     = ExecutionContext.global
  private def await[A](value: Future[A]): A          = Await.result(value, 20.seconds)
  private def accepted[E, A](value: Either[E, A]): A = value.fold(err => fail(s"Unexpected rejection: $err"), identity)

  private val start   = Instant.parse("2026-10-11T00:00:00Z")
  private val binding = "b" * 43
  private val qsid    = Qsid("lock-device", "lock-view")

  private final case class TxRecord(committed: Boolean, statements: Vector[String])
  private final case class LockProbe(table: String, sql: String, bind: PreparedStatement => Unit)

  private val stageRank = Map("realm-exclusive" -> 0, "realm-shared" -> 0, "ceremony" -> 1, "host" -> 2, "slot" -> 3, "view" -> 4, "material" -> 5)
  private val tableStages = Vector(
    "spoonbill_auth_ceremony" -> "ceremony", "spoonbill_auth_test_host" -> "host",
    "spoonbill_browser_slot" -> "slot", "spoonbill_browser_view" -> "view", "spoonbill_auth_material" -> "material"
  )
  private def classifyLock(sql: String): Option[String] =
    if (sql.contains("pg_advisory_xact_lock_shared")) Some("realm-shared")
    else if (sql.contains("pg_advisory_xact_lock")) Some("realm-exclusive")
    else if (sql.contains("FOR UPDATE")) tableStages.collectFirst { case (table, stage) if sql.contains(table) => stage }
    else None

  private def firstAcquisitions(tx: TxRecord): Vector[String] =
    tx.statements.flatMap(classifyLock).foldLeft(Vector.empty[String]) { (acc, s) => if (acc.contains(s)) acc else acc :+ s }

  private def assertMonotonicLocks(tx: TxRecord, expected: Vector[String]): Unit = {
    val stages = firstAcquisitions(tx); stages shouldBe expected
    val ranks  = stages.map(stageRank); ranks shouldBe ranks.sorted
  }

  private class Fixture extends AutoCloseable {
    private val url = sys.env.getOrElse("SPOONBILL_JDBC_TEST_URL", cancel("Use the owned disposable PostgreSQL test database"))
    private val driver      = new org.postgresql.Driver()
    private val schema      = "lock_order_" + UUID.randomUUID().toString.replace("-", "")
    private val schemaReady = new AtomicBoolean()
    val realm               = "lock-" + UUID.randomUUID().toString
    val realmKey            = s"spoonbill-auth:${realm.length}:${realm}session"
    val clock               = new AtomicReference(start)
    val hostResolutions     = new AtomicInteger()
    val hostHolds           = new AtomicInteger()
    val txRecords           = new ConcurrentLinkedQueue[TxRecord]()
    val recording           = new AtomicBoolean()
    private val providers   = new ConcurrentLinkedQueue[JdbcBrowserPersistence[Future, String]]()

    val sqlRealmShared = "SELECT pg_advisory_xact_lock_shared(hashtextextended(?,0))"
    val sqlCeremony    = "SELECT 1 FROM spoonbill_auth_ceremony WHERE realm=? AND namespace='session' AND id=? FOR UPDATE"
    val sqlHost        = "SELECT 1 FROM spoonbill_auth_test_host WHERE realm=? AND id=? FOR UPDATE"
    val sqlSlot        = "SELECT 1 FROM spoonbill_browser_slot WHERE realm=? AND cookie_namespace='session' FOR UPDATE"
    val sqlView        = "SELECT 1 FROM spoonbill_browser_view WHERE realm=? AND cookie_namespace='session' AND view_id=? FOR UPDATE"
    val sqlMaterial    = "SELECT 1 FROM spoonbill_auth_material WHERE realm=? AND namespace='session' AND attempt=? FOR UPDATE"

    def rawConnection(): Connection = {
      val props = new Properties()
      sys.env.get("SPOONBILL_JDBC_TEST_USER").foreach(props.setProperty("user", _))
      sys.env.get("SPOONBILL_JDBC_TEST_PASSWORD").foreach(props.setProperty("password", _))
      props.setProperty("options", "-c statement_timeout=15000 -c lock_timeout=12000")
      val conn = Option(driver.connect(url, props)).getOrElse(throw new SQLException("Unsupported PostgreSQL test URL"))
      if (schemaReady.compareAndSet(false, true)) Using.resource(conn.createStatement())(_.executeUpdate(s"CREATE SCHEMA $schema"))
      conn.setSchema(schema); conn
    }

    private def execLockQuery(conn: Connection, sql: String)(bind: PreparedStatement => Unit): Boolean =
      Using.resource(conn.prepareStatement(sql)) { q =>
        bind(q)
        try { Using.resource(q.executeQuery())(_.next()); true }
        catch { case e: SQLException if e.getSQLState == "55P03" => false }
      }

    private def proxy[T](iface: Class[T])(fn: (Method, Array[Object]) => Object): T = Proxy.newProxyInstance(
      getClass.getClassLoader, Array(iface),
      new InvocationHandler { def invoke(p: Object, m: Method, a: Array[Object]): Object = fn(m, Option(a).getOrElse(Array.empty[Object])) }
    ).asInstanceOf[T]
    private def invokeUnwrapping(target: Object, m: Method, argv: Array[Object]): Object =
      try m.invoke(target, argv*) catch { case e: InvocationTargetException => throw e.getCause }

    private def wrapStatement(stmt: PreparedStatement, sql: String, buf: AtomicReference[Option[Vector[String]]]): PreparedStatement =
      proxy(classOf[PreparedStatement]) { (m, argv) =>
        m.getName match {
          case "executeQuery" | "executeUpdate" | "execute" | "executeBatch" if recording.get() =>
            buf.updateAndGet(_.map(_ :+ sql.replaceAll("\\s+", " ").trim))
          case _ => ()
        }
        invokeUnwrapping(stmt, m, argv)
      }

    val source: DataSource = new DataSource {
      def getConnection: Connection = {
        val raw = rawConnection()
        val buf = new AtomicReference(Option.empty[Vector[String]])
        proxy(classOf[Connection]) { (m, argv) =>
          m.getName match {
            case "setAutoCommit" if argv.headOption.contains(java.lang.Boolean.FALSE) => buf.set(Some(Vector.empty))
            case "commit"   => buf.getAndSet(None).foreach(s => if (s.nonEmpty) txRecords.add(TxRecord(committed = true, s)))
            case "rollback" => buf.getAndSet(None).foreach(s => if (s.nonEmpty) txRecords.add(TxRecord(committed = false, s)))
            case _          => ()
          }
          val res = invokeUnwrapping(raw, m, argv)
          if (m.getName == "prepareStatement" && argv.nonEmpty) wrapStatement(res.asInstanceOf[PreparedStatement], argv(0).toString, buf)
          else res
        }
      }
      def getConnection(u: String, p: String): Connection = throw new SQLFeatureNotSupportedException()
      def getLogWriter: PrintWriter = throw new SQLFeatureNotSupportedException(); def setLogWriter(w: PrintWriter): Unit = throw new SQLFeatureNotSupportedException()
      def getLoginTimeout: Int = 0; def setLoginTimeout(s: Int): Unit = throw new SQLFeatureNotSupportedException()
      def getParentLogger: Logger = Logger.getLogger("spoonbill.jdbc.lockorder.test")
      def isWrapperFor(k: Class[?]): Boolean = false; def unwrap[T](k: Class[T]): T = throw new SQLException("Not a wrapper")
    }

    private val vault = { val key = new Array[Byte](32); new SecureRandom().nextBytes(key); JdbcCredentialVault.aesGcm(key) }

    private def readHostRow(conn: Connection, sessionId: UUID): Option[(HostPrincipal[String], Instant)] =
      Using.resource(conn.prepareStatement("SELECT subject,version,expires_at,enabled FROM spoonbill_auth_test_host WHERE realm=? AND id=? FOR UPDATE")) { q =>
        q.setString(1, realm); q.setObject(2, sessionId)
        Using.resource(q.executeQuery()) { rows =>
          if (!rows.next() || !rows.getBoolean(4)) None
          else { val exp = rows.getTimestamp(3).toInstant; Some(HostPrincipal(rows.getString(1), rows.getString(1), rows.getLong(2), rows.getLong(2), exp) -> exp) }
        }
      }

    private val host: JdbcHeldHostSessions[String] = new JdbcHeldHostSessions[String] {
      def resolve(conn: Connection, sid: UUID, time: Instant): Option[HostPrincipal[String]] =
        { hostResolutions.incrementAndGet(); readHostRow(conn, sid).collect { case (p, exp) if time.isBefore(exp) => p } }
      def acknowledge(conn: Connection, cid: UUID, sid: UUID, time: Instant): Unit = ()
      def lockResolution(conn: Connection, sid: UUID): Option[JdbcHeldResolution[String]] = {
        hostHolds.incrementAndGet()
        readHostRow(conn, sid).map { (stamp, exp) =>
          new JdbcHeldResolution[String] { val principal: HostPrincipal[String] = stamp; val validUntilExclusive: Instant = exp }
        }
      }
    }

    def exclusiveProvider(): JdbcBrowserPersistence[Future, String] =
      { val p = new JdbcBrowserPersistence[Future, String](source, ExecutionContext.global, realm, "session", () => clock.get(), host, vault, BrowserOwnership.ExclusiveScope); providers.add(p); p }
    def sharedConcurrentProvider(cap: Int = 4): JdbcBrowserPersistence[Future, String] =
      { val p = JdbcBrowserPersistence.sharedViewsWithConcurrentChecks[Future, String](source, ExecutionContext.global, realm, "session", () => clock.get(), host, vault, JdbcConcurrentChecks(source, cap)); providers.add(p); p }

    val provider: JdbcBrowserPersistence[Future, String] = exclusiveProvider()
    Using.resource(rawConnection()) { conn =>
      provider.initialize(conn)
      Using.resource(conn.createStatement())(
        _.executeUpdate("""CREATE TABLE IF NOT EXISTS spoonbill_auth_test_host (
          realm TEXT NOT NULL, id UUID NOT NULL, completion UUID NOT NULL, subject TEXT NOT NULL,
          version BIGINT NOT NULL, expires_at TIMESTAMP WITH TIME ZONE NOT NULL, enabled BOOLEAN NOT NULL, PRIMARY KEY(realm, id))""")
      )
    }

    def observeDomainTxs[A](op: => A): Vector[TxRecord] = {
      txRecords.clear(); recording.set(true)
      val all = try { op; txRecords.asScala.toVector } finally recording.set(false)
      val (domain, nonDomain) = all.partition(tx => firstAcquisitions(tx).nonEmpty)
      nonDomain.foreach(tx => tx.statements.forall(_.contains("spoonbill_auth_clock")) shouldBe true)
      domain
    }
    def insertHostSession(conn: Connection, sid: UUID, cid: UUID, exp: Instant): Unit =
      Using.resource(conn.prepareStatement("INSERT INTO spoonbill_auth_test_host(realm,id,completion,subject,version,expires_at,enabled) VALUES (?,?,?,'subject',1,?,TRUE)")) { q =>
        q.setString(1, realm); q.setObject(2, sid); q.setObject(3, cid); q.setTimestamp(4, Timestamp.from(exp)); q.executeUpdate(); ()
      }
    def randomToken: BrowserSessionToken = {
      val bytes = new Array[Byte](32); new SecureRandom().nextBytes(bytes)
      BrowserSessionToken.fromString(Base64.getUrlEncoder.withoutPadding().encodeToString(bytes)).toOption.get
    }
    def prepare(p: JdbcBrowserPersistence[Future, String], c: BrowserCeremony, pause: Option[(CountDownLatch, CountDownLatch)] = None) =
      p.prepare(c) { tx =>
        val sid = UUID.randomUUID(); val cid = UUID.randomUUID(); val exp = clock.get().plusSeconds(600)
        insertHostSession(tx.connection, sid, cid, exp)
        pause.foreach { case (entered, release) =>
          entered.countDown()
          if (!release.await(15, TimeUnit.SECONDS)) throw new IllegalStateException("Writer pause timed out")
        }
        new HostSessionPrepared(sid, cid, exp, randomToken)
      }
    def beginLogin(p: JdbcBrowserPersistence[Future, String]): (BrowserView[String], BrowserCeremony) = {
      val anon = accepted(await(p.capture(binding, None, activate = false)))
      val v0   = accepted(await(p.claim(anon, qsid, ConnectionId.fromUuid(UUID.randomUUID()), existingOnly = false)))
      v0 -> accepted(await(p.begin(v0, "login")))
    }
    def signIn(p: JdbcBrowserPersistence[Future, String]): (BrowserView[String], BrowserSessionToken, CommittedAuthentication) = {
      val (_, c) = beginLogin(p); val receipt = accepted(await(prepare(p, c))); val tok = await(p.deliver(receipt.completionId, binding)).get
      val active = accepted(await(p.capture(binding, Some(tok.value), activate = true)))
      (accepted(await(p.claim(active, qsid, ConnectionId.fromUuid(UUID.randomUUID()), existingOnly = true))), tok, receipt)
    }

    final class HeldTx {
      private val conn = rawConnection(); private val released = new AtomicBoolean(); conn.setAutoCommit(false)
      val pid: Int = Using.resource(conn.createStatement())(st => Using.resource(st.executeQuery("SELECT pg_backend_pid()"))(rs => { rs.next(); rs.getInt(1) }))
      // Delay deadlock detection on the test blocker so PostgreSQL consistently chooses the provider as victim (40P01).
      def deferDeadlockDetection(): Unit = Using.resource(conn.createStatement())(_.execute("SET LOCAL deadlock_timeout = '60s'"))
      def lock(sql: String)(bind: PreparedStatement => Unit): Unit = execLockQuery(conn, sql)(bind) shouldBe true
      def tryLockNoWait(sql: String)(bind: PreparedStatement => Unit): Boolean = execLockQuery(conn, s"$sql NOWAIT")(bind)
      def release(): Unit = if (released.compareAndSet(false, true)) try conn.rollback() finally conn.close()
      def holding[A](body: => A): A = try body finally release()
    }

    def canLockNowait(sql: String)(bind: PreparedStatement => Unit): Boolean = {
      val conn = rawConnection(); conn.setAutoCommit(false)
      try execLockQuery(conn, s"$sql NOWAIT")(bind) finally try conn.rollback() finally conn.close()
    }

    def awaitBlocked(queryFragment: String, holderPid: Option[Int] = None, lockType: Option[String] = None): Unit =
      Using.resource(rawConnection()) { observer =>
        val deadline   = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        val pidClause  = holderPid.fold("cardinality(pg_blocking_pids(a.pid)) > 0")(_ => "? = ANY(pg_blocking_pids(a.pid))")
        val typeClause = lockType.fold("")(_ => " AND l.locktype = ?")
        val sql = s"""SELECT EXISTS(SELECT 1 FROM pg_stat_activity a JOIN pg_locks l ON l.pid = a.pid AND NOT l.granted$typeClause
          |  WHERE a.wait_event_type = 'Lock' AND a.pid <> pg_backend_pid() AND a.query LIKE ? AND $pidClause)""".stripMargin
        def waiting: Boolean = Using.resource(observer.prepareStatement(sql)) { q =>
          var i = 1; lockType.foreach { v => q.setString(i, v); i += 1 }; q.setString(i, s"%$queryFragment%"); i += 1
          holderPid.foreach(p => q.setInt(i, p)); Using.resource(q.executeQuery()) { rs => rs.next() && rs.getBoolean(1) }
        }
        while (!waiting && System.nanoTime() < deadline) Thread.sleep(10)
        withClue(s"expected backend blocked on $queryFragment (holder=$holderPid): ") { waiting shouldBe true }
      }

    def assertEdgeContentionAndDeadlockRetry(
      p: JdbcBrowserPersistence[Future, String], view: BrowserView[String],
      first: LockProbe, second: LockProbe, checkHoldsBeforeSecondLock: Boolean = false
    ): Unit = {
      val forwardHolder = new HeldTx
      forwardHolder.holding {
        forwardHolder.lock(first.sql)(first.bind)
        val checking = p.authorize(view)
        awaitBlocked(first.table, Some(forwardHolder.pid))
        forwardHolder.tryLockNoWait(second.sql)(second.bind) shouldBe true
        forwardHolder.release(); accepted(await(checking))
      }
      val reverseHolder = new HeldTx; val beforeHolds = hostHolds.get()
      reverseHolder.holding {
        reverseHolder.deferDeadlockDetection(); reverseHolder.lock(second.sql)(second.bind)
        val checking = p.authorize(view)
        awaitBlocked(second.table, Some(reverseHolder.pid))
        if (checkHoldsBeforeSecondLock) hostHolds.get() shouldBe beforeHolds + 1
        reverseHolder.lock(first.sql)(first.bind); reverseHolder.release(); accepted(await(checking))
      }
      hostHolds.get() shouldBe beforeHolds + 2
    }

    def close(): Unit = {
      providers.asScala.foreach(p => await(p.close()))
      if (schemaReady.get()) Using.resource(rawConnection()) { conn =>
        conn.setSchema("public"); Using.resource(conn.createStatement())(_.executeUpdate(s"DROP SCHEMA IF EXISTS $schema CASCADE"))
      }
    }
  }

  "Per-transaction lock observations" should "preserve monotonic lock order across prepare, deliver, recover, authorize, and replacement" in Using
    .resource(new Fixture) { db =>
      val p      = db.sharedConcurrentProvider()
      val (v, c) = db.beginLogin(p)
      val prepTxs = db.observeDomainTxs(accepted(await(db.prepare(p, c))))
      prepTxs.size shouldBe 2
      assertMonotonicLocks(prepTxs.head, Vector("realm-exclusive", "ceremony", "slot", "view"))
      assertMonotonicLocks(prepTxs.last, Vector("realm-exclusive", "ceremony", "host", "slot", "view"))
      val recTxs = db.observeDomainTxs(accepted(await(p.recover(v, c.id))))
      recTxs.size shouldBe 1
      assertMonotonicLocks(recTxs.head, Vector("realm-exclusive", "ceremony", "host", "slot", "view"))
      val receipt = accepted(await(p.recover(v, c.id))) match {
        case BrowserRecovery.Committed(r) => r
        case other                        => fail(s"Expected committed: $other")
      }
      val delTxs = db.observeDomainTxs(await(p.deliver(receipt.completionId, binding)).get)
      delTxs.size shouldBe 1
      assertMonotonicLocks(delTxs.head, Vector("realm-exclusive", "ceremony", "host", "slot", "material"))
      val token  = await(p.deliver(receipt.completionId, binding)).get
      val active = accepted(await(p.capture(binding, Some(token.value), activate = true)))
      val v1     = accepted(await(p.claim(active, qsid, ConnectionId.fromUuid(UUID.randomUUID()), existingOnly = true)))
      p.isEnrolled shouldBe true
      val sharedAuthTxs = db.observeDomainTxs(accepted(await(p.authorize(v1))))
      sharedAuthTxs.size shouldBe 1
      sharedAuthTxs.head.statements.flatMap(classifyLock) shouldBe Vector("realm-shared", "host", "slot", "view")
      val legacyActive  = accepted(await(db.provider.capture(binding, Some(token.value), activate = false)))
      val legacyView    = accepted(await(db.provider.claim(legacyActive, Qsid("lock-device", "lock-view-legacy"), ConnectionId.fromUuid(UUID.randomUUID()), existingOnly = false)))
      val legacyAuthTxs = db.observeDomainTxs(accepted(await(db.provider.authorize(legacyView))))
      legacyAuthTxs.size shouldBe 1
      assertMonotonicLocks(legacyAuthTxs.head, Vector("realm-exclusive", "host", "slot", "view"))
      val replCeremony = accepted(await(p.beginReplacement(v1, "rotate")))
      val replCall     = BrowserReplacementInvocation.capture(v1, new InvocationBinding(InvocationId.fromUuid(UUID.randomUUID()), v1.connectionId))
      val replPrepTxs = db.observeDomainTxs(accepted(await(p.prepareReplacement(replCeremony, replCall) { tx =>
        Using.resource(tx.connection.prepareStatement("UPDATE spoonbill_auth_test_host SET enabled=FALSE WHERE realm=? AND id=?")) { q =>
          q.setString(1, db.realm); q.setObject(2, v1.identity.sessionId.get); q.executeUpdate() shouldBe 1
        }
        val sid = UUID.randomUUID(); val cid = UUID.randomUUID(); val exp = db.clock.get().plusSeconds(600)
        db.insertHostSession(tx.connection, sid, cid, exp)
        new HostSessionPrepared(sid, cid, exp, db.randomToken)
      })))
      replPrepTxs.size shouldBe 2
      replPrepTxs.foreach { tx => val r = firstAcquisitions(tx).map(stageRank); r shouldBe r.sorted }
      assertMonotonicLocks(replPrepTxs.last, Vector("realm-exclusive", "ceremony", "host", "slot", "view"))
      val replRecTxs = db.observeDomainTxs(accepted(await(p.recoverReplacement(new BrowserReplacementRequest(binding, Some(token.value), Some(replCeremony.id))))))
      replRecTxs.size shouldBe 1
      assertMonotonicLocks(replRecTxs.head, Vector("realm-exclusive", "ceremony", "host", "slot"))
    }

  "Two-connection lock boundaries" should "block writers behind a shared realm lock without admitting checks later, and run checks beside it" in Using
    .resource(new Fixture) { db =>
      val p = db.sharedConcurrentProvider(); val (view, tok, _) = db.signIn(p); p.isEnrolled shouldBe true
      val held = new db.HeldTx
      held.holding {
        held.lock(db.sqlRealmShared)(_.setString(1, db.realmKey)); accepted(await(p.authorize(view)))
        val beforeHosts = db.hostResolutions.get(); val beforeHolds = db.hostHolds.get()
        val loggingOut  = p.logout(binding, Some(tok.value))
        db.awaitBlocked("pg_advisory_xact_lock(", Some(held.pid), Some("advisory"))
        (db.hostResolutions.get(), db.hostHolds.get()) shouldBe (beforeHosts, beforeHolds)
        held.release(); accepted(await(loggingOut))
      }
    }

  it should "enforce ceremony -> host order and hold peer recovery behind an active prepare writer" in Using.resource(new Fixture) { db =>
    val writer = db.sharedConcurrentProvider(); val peer = db.sharedConcurrentProvider()
    val (v, first) = db.beginLogin(writer); val receipt = accepted(await(db.prepare(writer, first))); val held = new db.HeldTx
    held.holding {
      held.lock(db.sqlCeremony) { q => q.setString(1, db.realm); q.setObject(2, first.id.value) }
      val beforeHosts = db.hostResolutions.get(); val delivering = writer.deliver(receipt.completionId, binding)
      db.awaitBlocked("spoonbill_auth_ceremony", Some(held.pid)); db.hostResolutions.get() shouldBe beforeHosts
      held.release(); await(delivering).isDefined shouldBe true
    }
    val peerAnon = accepted(await(peer.capture(binding, None, activate = false)))
    val peerView = accepted(await(peer.claim(peerAnon, Qsid("lock-device", "peer-view"), ConnectionId.fromUuid(UUID.randomUUID()), existingOnly = false)))
    val second = accepted(await(writer.begin(v, "login")))
    val entered = new CountDownLatch(1); val release = new CountDownLatch(1); val writing = db.prepare(writer, second, Some(entered -> release))
    try {
      entered.await(10, TimeUnit.SECONDS) shouldBe true
      val recovering = peer.recover(peerView, second.id); db.awaitBlocked("pg_advisory_xact_lock("); release.countDown()
      val written = accepted(await(writing))
      accepted(await(recovering)) match {
        case BrowserRecovery.Committed(r) => r.completionId shouldBe written.completionId
        case other                        => fail(s"Expected committed: $other")
      }
    } finally release.countDown()
  }

  it should "enforce host -> slot order under forward contention and retry once on reverse-order deadlock" in Using.resource(new Fixture) { db =>
    val p = db.sharedConcurrentProvider(); val (view, _, _) = db.signIn(p); val sessionId = view.identity.sessionId.get
    db.assertEdgeContentionAndDeadlockRetry(
      p, view,
      LockProbe("spoonbill_auth_test_host", db.sqlHost, q => { q.setString(1, db.realm); q.setObject(2, sessionId) }),
      LockProbe("spoonbill_browser_slot", db.sqlSlot, _.setString(1, db.realm)),
      checkHoldsBeforeSecondLock = true
    )
  }

  it should "enforce slot -> view order under forward contention and retry once on reverse-order deadlock" in Using.resource(new Fixture) { db =>
    val p = db.sharedConcurrentProvider(); val (view, _, _) = db.signIn(p); val viewKey = BrowserView.key(qsid)
    db.assertEdgeContentionAndDeadlockRetry(
      p, view,
      LockProbe("spoonbill_browser_slot", db.sqlSlot, _.setString(1, db.realm)),
      LockProbe("spoonbill_browser_view", db.sqlView, q => { q.setString(1, db.realm); q.setString(2, viewKey) })
    )
  }

  it should "hold the slot lock before waiting on material during deliver" in Using.resource(new Fixture) { db =>
    val (_, ceremony) = db.beginLogin(db.provider); val receipt = accepted(await(db.prepare(db.provider, ceremony)))
    val held = new db.HeldTx
    held.holding {
      held.lock(db.sqlMaterial) { q => q.setString(1, db.realm); q.setObject(2, receipt.completionId) }
      val delivering = db.provider.deliver(receipt.completionId, binding)
      db.awaitBlocked("spoonbill_auth_material", Some(held.pid))
      db.canLockNowait(db.sqlSlot)(_.setString(1, db.realm)) shouldBe false
      held.release(); await(delivering).isDefined shouldBe true
    }
  }
}
