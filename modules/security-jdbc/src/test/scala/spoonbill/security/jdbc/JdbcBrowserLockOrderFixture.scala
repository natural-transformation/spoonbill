package spoonbill.security.jdbc

import java.security.SecureRandom
import java.sql.{Connection, PreparedStatement, SQLException, Timestamp}
import java.time.Instant
import java.util.{Base64, Properties, UUID}
import java.util.concurrent.{ConcurrentLinkedQueue, CountDownLatch, LinkedBlockingQueue, TimeUnit}
import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger, AtomicReference}
import javax.sql.DataSource
import org.scalatest.matchers.should.Matchers.*
import scala.concurrent.{Await, ExecutionContext, Future}
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*
import scala.util.Using
import spoonbill.core.auth.{BrowserOwnership, HostPrincipal}
import spoonbill.Qsid
import spoonbill.auth.*
import spoonbill.effect.Effect
import spoonbill.core.security.Identifiers.ConnectionId
import spoonbill.security.CredentialVault
import spoonbill.server.{BrowserBindingSecret, BrowserSessionToken}

private[jdbc] object JdbcBrowserLockOrderFixture {
  final case class WriterPause(pid: AtomicInteger, entered: CountDownLatch, release: CountDownLatch)
  val start   = Instant.parse("2026-10-11T00:00:00Z")
  val binding = BrowserBindingSecret.fromString("b" * 43).toOption.get
  val qsid    = Qsid.of("lock-device", "lock-view")
}

private[jdbc] class JdbcBrowserLockOrderFixture(using ec: ExecutionContext) extends AutoCloseable {
  import JdbcBrowserLockOrderFixture.*

  private given Effect[Future]                   = Effect.futureEffect
  private def await[A](v: Future[A]): A          = Await.result(v, 20.seconds)
  private def accepted[E, A](v: Either[E, A]): A = v.fold(e => fail(s"Unexpected rejection: $e"), identity)

  private val url =
    sys.env.getOrElse("SPOONBILL_JDBC_TEST_URL", cancel("Use owned disposable PostgreSQL test database"))
  private val driver      = new org.postgresql.Driver()
  private val rng         = new SecureRandom()
  private val schema      = "lock_order_" + UUID.randomUUID().toString.replace("-", "")
  private val schemaReady = new AtomicBoolean()

  val realm             = "lock-" + UUID.randomUUID().toString
  val realmKey          = s"spoonbill-auth:${realm.length}:${realm}session"
  val clock             = new AtomicReference(start)
  val hostResolutions   = new AtomicInteger()
  val hostHolds         = new AtomicInteger()
  val txRecords         = new ConcurrentLinkedQueue[TxRecord]()
  val recording         = new AtomicBoolean()
  val activeTxPids      = new LinkedBlockingQueue[Int]()
  private val barrier   = new AtomicReference(Option.empty[LockBarrier])
  private val providers = new ConcurrentLinkedQueue[JdbcBrowserPersistence[Future, String]]()

  val sqlRealmShared = "SELECT pg_advisory_xact_lock_shared(hashtextextended(?,0))"
  val sqlCeremony    = "SELECT 1 FROM spoonbill_auth_ceremony WHERE realm=? AND namespace='session' AND id=? FOR UPDATE"
  val sqlHost        = "SELECT 1 FROM spoonbill_auth_test_host WHERE realm=? AND id=? FOR UPDATE"
  val sqlSlot        = "SELECT 1 FROM spoonbill_browser_slot WHERE realm=? AND cookie_namespace='session' FOR UPDATE"
  val sqlView =
    "SELECT 1 FROM spoonbill_browser_view WHERE realm=? AND cookie_namespace='session' AND view_id=? FOR UPDATE"
  val sqlMaterial =
    "SELECT 1 FROM spoonbill_auth_material WHERE realm=? AND namespace='session' AND attempt=? FOR UPDATE"

  def rawConnection(): Connection = {
    val props = new Properties()
    sys.env.get("SPOONBILL_JDBC_TEST_USER").foreach(props.setProperty("user", _))
    sys.env.get("SPOONBILL_JDBC_TEST_PASSWORD").foreach(props.setProperty("password", _))
    props.setProperty("options", "-c statement_timeout=15000 -c lock_timeout=12000")
    val conn = Option(driver.connect(url, props)).getOrElse(throw new SQLException("Unsupported PostgreSQL test URL"))
    if (schemaReady.compareAndSet(false, true))
      Using.resource(conn.createStatement())(_.executeUpdate(s"CREATE SCHEMA $schema"))
    conn.setSchema(schema)
    conn
  }

  val source: DataSource = JdbcLockTrace.dataSource {
    val raw = rawConnection()
    JdbcLockTrace.traceConnection(raw, JdbcLockTrace.backendPid(raw), recording, activeTxPids, txRecords, barrier)
  }

  private val vault = {
    val key = new Array[Byte](32)
    rng.nextBytes(key)
    CredentialVault.aesGcm(key)
  }

  private def readHostRow(conn: Connection, sessionId: UUID): Option[(HostPrincipal[String], Instant)] = {
    val sql =
      "SELECT subject,version,expires_at,enabled FROM spoonbill_auth_test_host WHERE realm=? AND id=? FOR UPDATE"
    Using.resource(conn.prepareStatement(sql)) { q =>
      q.setString(1, realm)
      q.setObject(2, sessionId)
      Using.resource(q.executeQuery()) { rows =>
        if (!rows.next() || !rows.getBoolean(4)) None
        else {
          val exp = rows.getTimestamp(3).toInstant
          Some(HostPrincipal(rows.getString(1), rows.getString(1), rows.getLong(2), rows.getLong(2), exp) -> exp)
        }
      }
    }
  }

  private val host: JdbcHeldHostSessions[String] = new JdbcHeldHostSessions[String] {
    def resolve(conn: Connection, sid: UUID, time: Instant): Option[HostPrincipal[String]] = {
      hostResolutions.incrementAndGet()
      readHostRow(conn, sid).collect { case (p, exp) if time.isBefore(exp) => p }
    }
    def acknowledge(conn: Connection, cid: UUID, sid: UUID, time: Instant): Unit = ()
    def lockResolution(conn: Connection, sid: UUID): Option[JdbcHeldResolution[String]] = {
      hostHolds.incrementAndGet()
      readHostRow(conn, sid).map { case (stamp, exp) =>
        new JdbcHeldResolution[String] {
          val principal: HostPrincipal[String] = stamp
          val validUntilExclusive: Instant     = exp
        }
      }
    }
  }

  def exclusiveProvider(): JdbcBrowserPersistence[Future, String] = {
    val p = new JdbcBrowserPersistence[Future, String](
      source, ec, realm, "session", () => clock.get(), host, vault, BrowserOwnership.ExclusiveScope
    )
    providers.add(p)
    p
  }

  def sharedConcurrentProvider(cap: Int = 4): JdbcBrowserPersistence[Future, String] = {
    val p = JdbcBrowserPersistence.sharedViewsWithConcurrentChecks[Future, String](
      source, ec, realm, "session", () => clock.get(), host, vault, JdbcConcurrentChecks(source, cap)
    )
    providers.add(p)
    p
  }

  val provider: JdbcBrowserPersistence[Future, String] = exclusiveProvider()
  Using.resource(rawConnection()) { conn =>
    provider.initialize(conn)
    Using.resource(conn.createStatement()) { st =>
      st.executeUpdate(
        """CREATE TABLE IF NOT EXISTS spoonbill_auth_test_host (
          |realm TEXT NOT NULL, id UUID NOT NULL, completion UUID NOT NULL, subject TEXT NOT NULL,
          |version BIGINT NOT NULL, expires_at TIMESTAMP WITH TIME ZONE NOT NULL, enabled BOOLEAN NOT NULL,
          |PRIMARY KEY(realm, id))""".stripMargin
      )
    }
  }

  def observeDomainTxs[A](op: => A): Vector[TxRecord] = observeDomainResult(op)._2

  def observeDomainResult[A](op: => A): (A, Vector[TxRecord]) = {
    txRecords.clear()
    recording.set(true)
    try {
      val result = op
      result -> txRecords.asScala.toVector.filter(_.events.nonEmpty)
    } finally recording.set(false)
  }

  def insertHostSession(conn: Connection, sid: UUID, cid: UUID, exp: Instant): Unit = {
    val sql =
      "INSERT INTO spoonbill_auth_test_host(realm,id,completion,subject,version,expires_at,enabled) " +
        "VALUES (?,?,?,'subject',1,?,TRUE)"
    Using.resource(conn.prepareStatement(sql)) { q =>
      q.setString(1, realm)
      q.setObject(2, sid)
      q.setObject(3, cid)
      q.setTimestamp(4, Timestamp.from(exp))
      q.executeUpdate()
    }
  }

  def randomToken: BrowserSessionToken = {
    val bytes = new Array[Byte](32)
    rng.nextBytes(bytes)
    val encoded = Base64.getUrlEncoder.withoutPadding().encodeToString(bytes)
    BrowserSessionToken.fromString(encoded).getOrElse(fail("Invalid generated token"))
  }

  def prepare(
    p: JdbcBrowserPersistence[Future, String],
    c: BrowserCeremony,
    pause: Option[WriterPause] = None,
    sessionId: UUID = UUID.randomUUID()
  ) = p.prepare(c) { tx =>
    val cid = UUID.randomUUID()
    val exp = clock.get().plusSeconds(600)
    insertHostSession(tx.connection, sessionId, cid, exp)
    pause.foreach { w =>
      w.pid.set(JdbcLockTrace.backendPid(tx.connection))
      w.entered.countDown()
      if (!w.release.await(15, TimeUnit.SECONDS)) throw new IllegalStateException("Writer pause timed out")
    }
    new HostSessionPrepared(sessionId, cid, exp, randomToken)
  }

  def beginLogin(p: JdbcBrowserPersistence[Future, String]): (BrowserView[String], BrowserCeremony) = {
    val anon = accepted(await(p.capture(binding, None, activate = false)))
    val v0   = accepted(await(p.claim(anon, qsid, ConnectionId.fromUuid(UUID.randomUUID()), existingOnly = false)))
    v0 -> accepted(await(p.begin(v0, "login")))
  }

  def signIn(
    p: JdbcBrowserPersistence[Future, String]
  ): (BrowserView[String], BrowserSessionToken, CommittedAuthentication) = {
    val (_, c)  = beginLogin(p)
    val receipt = accepted(await(prepare(p, c)))
    val token   = await(p.deliver(receipt.completionId, binding)).getOrElse(fail("Missing delivered session token"))
    val active  = accepted(await(p.capture(binding, Some(token), activate = true)))
    val view    = accepted(await(p.claim(active, qsid, ConnectionId.fromUuid(UUID.randomUUID()), existingOnly = true)))
    (view, token, receipt)
  }

  def awaitTxPid(clue: String): Int =
    Option(activeTxPids.poll(5, TimeUnit.SECONDS)).getOrElse(fail(clue))

  final class HeldTx {
    private val conn     = rawConnection()
    private val released = new AtomicBoolean()
    conn.setAutoCommit(false)
    val pid: Int = JdbcLockTrace.backendPid(conn)
    // Delay deadlock detection on the test blocker so PostgreSQL picks the provider as victim (40P01).
    def deferDeadlockDetection(): Unit =
      Using.resource(conn.createStatement())(_.execute("SET LOCAL deadlock_timeout = '60s'"))
    def lock(sql: String)(bind: PreparedStatement => Unit): Unit =
      JdbcLockTrace.execLockQuery(conn, sql)(bind) shouldBe LockProbeResult.Locked
    def tryLockNoWait(sql: String)(bind: PreparedStatement => Unit): Boolean =
      JdbcLockTrace.execLockQuery(conn, s"$sql NOWAIT")(bind) match {
        case LockProbeResult.Locked  => true
        case LockProbeResult.Busy    => false
        case LockProbeResult.Missing => fail(s"Row probe matched no row for $sql")
      }
    def release(): Unit            = if (released.compareAndSet(false, true)) try conn.rollback() finally conn.close()
    def holding[A](body: => A): A = try body finally release()
  }

  def canLockNowait(sql: String)(bind: PreparedStatement => Unit): Boolean = {
    val conn = rawConnection()
    conn.setAutoCommit(false)
    try JdbcLockTrace.execLockQuery(conn, s"$sql NOWAIT")(bind) match {
      case LockProbeResult.Locked  => true
      case LockProbeResult.Busy    => false
      case LockProbeResult.Missing => fail(s"Row probe matched no row for $sql")
    } finally try conn.rollback() finally conn.close()
  }

  def awaitBlocked(
    queryFragment: String,
    holderPid: Option[Int] = None,
    lockType: Option[String] = None,
    waiterPid: Option[Int] = None
  ): Unit = JdbcLockTrace.awaitBlocked(rawConnection(), queryFragment, holderPid, lockType, waiterPid)

  def assertEdgeContentionAndDeadlockRetry(
    p: JdbcBrowserPersistence[Future, String],
    view: BrowserView[String],
    first: LockProbe,
    second: LockProbe,
    checkHoldsBeforeSecondLock: Boolean = false
  ): Unit = {
    val forwardHolder = new HeldTx
    forwardHolder.holding {
      forwardHolder.lock(first.sql)(first.bind)
      val checking = p.authorize(view)
      awaitBlocked(first.table, Some(forwardHolder.pid))
      forwardHolder.tryLockNoWait(second.sql)(second.bind) shouldBe true
      forwardHolder.release()
      accepted(await(checking))
    }
    val reverseHolder = new HeldTx
    val beforeHolds   = hostHolds.get()
    reverseHolder.holding {
      reverseHolder.deferDeadlockDetection()
      reverseHolder.lock(second.sql)(second.bind)
      // PostgreSQL checks a lock wait for deadlock only once, deadlock_timeout after it starts. The provider pauses
      // before the second row until the test waits on the first, so the provider's one check sees the whole cycle.
      val gate = new LockBarrier(second.stage)
      barrier.set(Some(gate))
      try {
        val checking    = p.authorize(view)
        val providerPid = gate.awaitReached()
        if (checkHoldsBeforeSecondLock) hostHolds.get() shouldBe beforeHolds + 1
        val locking = Future(reverseHolder.lock(first.sql)(first.bind))
        awaitBlocked(first.table, Some(providerPid), waiterPid = Some(reverseHolder.pid))
        gate.release()
        await(locking)
        reverseHolder.release()
        accepted(await(checking))
      } finally barrier.getAndSet(None).foreach(_.release())
    }
    hostHolds.get() shouldBe beforeHolds + 2
  }

  def close(): Unit = {
    providers.asScala.foreach(p => await(p.close()))
    if (schemaReady.get())
      Using.resource(rawConnection()) { conn =>
        conn.setSchema("public")
        Using.resource(conn.createStatement())(_.executeUpdate(s"DROP SCHEMA IF EXISTS $schema CASCADE"))
      }
  }
}
