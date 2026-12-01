package spoonbill.security.jdbc

import java.io.PrintWriter
import java.lang.reflect.{InvocationTargetException, Method, Proxy}
import java.sql.{Connection, PreparedStatement, SQLException, SQLFeatureNotSupportedException}
import java.util.{Locale, UUID}
import java.util.concurrent.{ConcurrentHashMap, ConcurrentLinkedQueue, CountDownLatch, LinkedBlockingQueue, TimeUnit}
import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger, AtomicReference}
import java.util.logging.Logger
import javax.sql.DataSource
import org.scalatest.matchers.should.Matchers.*
import scala.jdk.CollectionConverters.*
import scala.util.Using

private[jdbc] enum LockStage(val rank: Int) {
  case RealmExclusive extends LockStage(0)
  case RealmShared    extends LockStage(0)
  case Ceremony       extends LockStage(1)
  case Host           extends LockStage(2)
  case Slot           extends LockStage(3)
  case View           extends LockStage(4)
  case Material       extends LockStage(5)
}

private[jdbc] enum LockKind {
  case Advisory, SelectForUpdate, Insert, ConflictInsert, Update, Delete
}

private[jdbc] enum LockProbeResult {
  case Locked, Busy, Missing
}

private[jdbc] final case class LockEvent(stage: LockStage, kind: LockKind, rowKey: Option[String])

private[jdbc] final case class TxRecord(committed: Boolean, backendPid: Int, events: Vector[LockEvent])

private[jdbc] final case class LockProbe(table: String, sql: String, bind: PreparedStatement => Unit) {
  // The stage that the trace gives statements on this table, so a LockBarrier can name the row lock.
  def stage: LockStage = JdbcLockTrace.stageOf(table)
}

/**
 * A one-use pause in traced statements. The first statement that locks a row of
 * `stage` FOR UPDATE publishes its backend PID and waits, before it runs, until
 * the test releases the barrier. Later statements pass at once, so a retry of
 * the same check never stops here.
 */
private[jdbc] final class LockBarrier(stage: LockStage) {
  private val fired    = new AtomicBoolean()
  private val pid      = new AtomicInteger()
  private val reached  = new CountDownLatch(1)
  private val released = new CountDownLatch(1)

  private def locksStage(event: LockEvent): Boolean = event.stage == stage && event.kind == LockKind.SelectForUpdate
  def pass(backendPid: Int, event: Option[LockEvent]): Unit =
    if (event.exists(locksStage) && fired.compareAndSet(false, true)) {
      pid.set(backendPid)
      reached.countDown()
      // Bounded only so that a test which never releases cannot leave this thread behind.
      if (!released.await(15, TimeUnit.SECONDS)) throw new IllegalStateException("Lock barrier timed out")
    }
  // The paused backend's PID. Fails the test when no provider statement reaches the barrier.
  def awaitReached(): Int =
    if (reached.await(10, TimeUnit.SECONDS)) pid.get()
    else fail(s"No provider statement reached the $stage lock barrier")
  def release(): Unit = released.countDown()
}

private[jdbc] object JdbcLockTrace {
  private final case class TraceState(held: Set[(LockStage, String)], maxRank: Int)

  private val tableInfo = Map(
    "spoonbill_auth_ceremony"  -> (LockStage.Ceremony, "id"),
    "spoonbill_auth_test_host" -> (LockStage.Host, "id"),
    "spoonbill_browser_slot"   -> (LockStage.Slot, "binding_hash"),
    "spoonbill_browser_view"   -> (LockStage.View, "view_id"),
    "spoonbill_auth_material"  -> (LockStage.Material, "attempt")
  )
  def stageOf(table: String): LockStage = tableInfo(table)._1

  private val orderedTable = tableInfo.keys.mkString("""\b(?:""", "|", """)\b""").r
  private val advisory = """select pg_advisory_xact_lock(_shared)?\(hashtextextended\(\?, *0\)\)""".r
  private val advisoryCall = """\bpg_(?:try_)?advisory_\w+"? *(?:\(|/\*|--)""".r
  private val writeVerb = """\b(insert|update|delete|merge|truncate|copy|lock)\b""".r
  private val complexPredicate = """[()]|\b(?:or|case|returning)\b""".r
  private val forClause = """\bfor\b""".r
  private val target = """(insert into|update|delete from) (?!only\b)(\w+)\b(?! *\.)(?=[ (]|$).*""".r
  private val insertValues =
    """insert into (\w+) *\(([^)]+)\) *values *\(([^)]+)\)(?: (on conflict|returning)\b.*)?""".r
  private val selectForUpdate =
    ("""select (?!.*\bselect\b)[\w.*]+(?: *, *[\w.*]+)* from (?!only\b)(\w+)(?: (?:as )?\w+)?(?: where .+)?""" +
      """ for update(?: nowait| skip locked)?""").r
  private val retentionDelete =
    ("""with removed as *\(delete from (spoonbill_browser_view|spoonbill_browser_slot) .+ returning .+\)""" +
      """ update spoonbill_browser_retention .+""").r

  private def formatKey(value: Any): Option[String] = value match {
    case null               => None
    case s: String          => Some(s)
    case u: UUID            => Some(u.toString)
    case bytes: Array[Byte] => Some(bytes.map(b => f"${b & 0xff}%02x").mkString)
    case other              => Some(other.toString)
  }

  private def insertKey(colsText: String, valsText: String, keyCol: String, params: Map[Int, Any]): Option[String] = {
    val cols = colsText.split(',').map(_.trim)
    val vals = valsText.split(',').map(_.trim)
    val pos  = cols.indexWhere(_.equalsIgnoreCase(keyCol))
    if (pos < 0 || pos >= vals.length || vals(pos) != "?") None
    else params.get(vals.take(pos + 1).map(_.count(_ == '?')).sum).flatMap(formatKey)
  }

  private def whereKey(norm: String, keyCol: String, params: Map[Int, Any]): Option[String] = {
    val where = norm.indexOf(" where ")
    if (where < 0 || norm.contains(" using ") || (norm.startsWith("update ") && norm.take(where).contains(" from ")))
      return None
    val start = where + " where ".length
    val tail  = norm.substring(start)
    // Only credit a direct, conjunctive key predicate on the one target. Bulk deletes and
    // subqueries can bind the same column name on another row, or on an entirely different table.
    if (complexPredicate.findFirstIn(tail).nonEmpty) None
    else {
      val key = s"(?:^| and )(?:\\w+\\.)?${keyCol} *= *\\?(?= and | for update|$$)".r
      key.findFirstMatchIn(tail).flatMap { m =>
        params.get(norm.take(start + m.end).count(_ == '?')).flatMap(formatKey)
      }
    }
  }

  // Recognize the provider's SQL shapes. A read of an ordered table inside a DELETE/UPDATE on
  // a different target is harmless; a second write or a locking subquery cannot be dropped.
  def classifyEvent(sql: String, params: Map[Int, Any]): Option[LockEvent] = {
    val norm = sql.toLowerCase(Locale.ROOT)
      .replaceAll("'(?:''|[^'])*'", "''").replaceAll("\\s+", " ").trim.stripSuffix(";")
    def unsupported(): Nothing = fail(s"Unclassified locking SQL on an ordered table: $sql")
    // The DO UPDATE of an upsert applies to the INSERT target.
    lazy val writes = writeVerb.findAllIn(norm.replace(" do update set ", " ")).toList

    norm match {
      case advisory(shared) =>
        val stage = if (shared == null) LockStage.RealmExclusive else LockStage.RealmShared
        Some(LockEvent(stage, LockKind.Advisory, params.get(1).flatMap(formatKey)))
      case _ if advisoryCall.findFirstIn(norm).nonEmpty => fail(s"Unclassified advisory lock SQL: $sql")
      case _ if orderedTable.findFirstIn(norm).isEmpty  => None
      case _ if norm.contains(';') || norm.contains("/*") || norm.contains("--") =>
        unsupported()
      case selectForUpdate(table) if writes == List("update") && forClause.findAllIn(norm).size == 1 =>
        tableInfo.get(table).map { case (stage, keyCol) =>
          LockEvent(stage, LockKind.SelectForUpdate, whereKey(norm, keyCol, params))
        }
      case _ if forClause.findFirstIn(norm).nonEmpty => unsupported()
      case retentionDelete(table) if writes == List("delete", "update") =>
        Some(LockEvent(stageOf(table), LockKind.Delete, None))
      case _ if writes.isEmpty && (norm.startsWith("select ") || norm.startsWith("with ")) &&
          !norm.contains(" into ") => None
      case insertValues(table, cols, vals, clause) if writes == List("insert") =>
        tableInfo.get(table).map { case (stage, keyCol) =>
          // A different unique key may conflict. The bound key need not identify the existing row.
          if (clause == "on conflict") LockEvent(stage, LockKind.ConflictInsert, None)
          else LockEvent(stage, LockKind.Insert, insertKey(cols, vals, keyCol, params))
        }
      case target(action, table) if writes.size == 1 =>
        tableInfo.get(table).map { case (stage, keyCol) =>
          val kind = action match {
            case "update"      => LockKind.Update
            case "delete from" => LockKind.Delete
            case _             => unsupported()
          }
          LockEvent(stage, kind, whereKey(norm, keyCol, params))
        }
      case _ => unsupported()
    }
  }

  /**
   * Validates row-keyed monotonic lock progression within a transaction.
   * Advisory locks, FOR UPDATE selects, UPDATEs, and DELETEs register held
   * `(stage, key)` pairs so same-row rechecks and updates remain valid later.
   * INSERTs advance the rank floor without registering held lock ownership, so a
   * missing or delayed host FOR UPDATE behind slot/view still fails.
   */
  def checkMonotonicRowLocks(events: Vector[LockEvent]): Either[String, Unit] = {
    val init: Either[String, TraceState] = Right(TraceState(Set.empty, -1))
    events
      .foldLeft(init) { (acc, ev) =>
        acc.flatMap { state =>
          val already = ev.rowKey.exists(k => state.held.contains(ev.stage -> k))
          val nextHeld =
            ev.kind match {
              case LockKind.Insert | LockKind.ConflictInsert => state.held
              case _ => ev.rowKey.fold(state.held)(k => state.held + (ev.stage -> k))
            }
          if (already) Right(state.copy(held = nextHeld))
          else if (ev.stage.rank < state.maxRank)
            Left(s"Lock $ev acquired out of order after stage rank ${state.maxRank} in $events")
          else Right(TraceState(nextHeld, ev.stage.rank))
        }
      }
      .map(_ => ())
  }

  private def proxy[T](iface: Class[T])(fn: (Method, Array[Object]) => Object): T =
    Proxy
      .newProxyInstance(
        getClass.getClassLoader,
        Array(iface),
        (_, m, a) => fn(m, Option(a).getOrElse(Array.empty[Object]))
      )
      .asInstanceOf[T]

  private def wrapStatement(
    stmt: PreparedStatement,
    sql: String,
    pid: Int,
    buf: AtomicReference[Option[Vector[LockEvent]]],
    recording: AtomicBoolean,
    barrier: AtomicReference[Option[LockBarrier]]
  ): PreparedStatement = {
    val params = new ConcurrentHashMap[Int, Any]()
    proxy(classOf[PreparedStatement]) { (m, argv) =>
      m.getName match {
        case "setString" | "setObject" | "setBytes" | "setLong" | "setInt" if argv.length >= 2 =>
          Option(argv(1)) match {
            case Some(v) => params.put(argv(0).asInstanceOf[Int], v)
            case None    => params.remove(argv(0).asInstanceOf[Int])
          }
        case "setNull" if argv.nonEmpty => params.remove(argv(0).asInstanceOf[Int])
        case "clearParameters"          => params.clear()
        case "executeQuery" | "executeUpdate" | "execute" | "executeBatch" =>
          lazy val event = classifyEvent(sql, params.asScala.toMap)
          if (recording.get()) event.foreach(ev => buf.updateAndGet(_.map(_ :+ ev)))
          // An armed barrier may hold this statement back before it runs.
          barrier.get().foreach(_.pass(pid, event))
        case _ => ()
      }
      try m.invoke(stmt, argv*)
      catch { case e: InvocationTargetException => throw e.getCause }
    }
  }

  def traceConnection(
    raw: Connection,
    pid: Int,
    recording: AtomicBoolean,
    activeTxPids: LinkedBlockingQueue[Int],
    txRecords: ConcurrentLinkedQueue[TxRecord],
    barrier: AtomicReference[Option[LockBarrier]]
  ): Connection = {
    val buf = new AtomicReference(Option.empty[Vector[LockEvent]])
    proxy(classOf[Connection]) { (m, argv) =>
      m.getName match {
        case "setAutoCommit" if argv.headOption.contains(java.lang.Boolean.FALSE) =>
          buf.set(Some(Vector.empty))
          activeTxPids.add(pid)
        case "commit" =>
          buf.getAndSet(None).foreach(s => if (s.nonEmpty) txRecords.add(TxRecord(committed = true, pid, s)))
        case "rollback" =>
          buf.getAndSet(None).foreach(s => if (s.nonEmpty) txRecords.add(TxRecord(committed = false, pid, s)))
        case _ => ()
      }
      val res =
        try m.invoke(raw, argv*)
        catch { case e: InvocationTargetException => throw e.getCause }
      if (m.getName == "prepareStatement" && argv.nonEmpty)
        wrapStatement(res.asInstanceOf[PreparedStatement], argv(0).toString, pid, buf, recording, barrier)
      else res
    }
  }

  def backendPid(conn: Connection): Int =
    Using.resource(conn.createStatement()) { st =>
      Using.resource(st.executeQuery("SELECT pg_backend_pid()")) { rs =>
        rs.next()
        rs.getInt(1)
      }
    }

  def execLockQuery(conn: Connection, sql: String)(bind: PreparedStatement => Unit): LockProbeResult =
    Using.resource(conn.prepareStatement(sql)) { q =>
      bind(q)
      try Using.resource(q.executeQuery())(rs => if (rs.next()) LockProbeResult.Locked else LockProbeResult.Missing)
      catch { case e: SQLException if e.getSQLState == "55P03" => LockProbeResult.Busy }
    }

  def dataSource(open: => Connection): DataSource = new DataSource {
    def getConnection: Connection                        = open
    def getConnection(u: String, p: String): Connection = throw new SQLFeatureNotSupportedException()
    def getLogWriter: PrintWriter                        = throw new SQLFeatureNotSupportedException()
    def setLogWriter(w: PrintWriter): Unit               = throw new SQLFeatureNotSupportedException()
    def getLoginTimeout: Int                             = 0
    def setLoginTimeout(s: Int): Unit                    = throw new SQLFeatureNotSupportedException()
    def getParentLogger: Logger                          = Logger.getLogger("spoonbill.jdbc.lockorder.test")
    def isWrapperFor(k: Class[?]): Boolean               = false
    def unwrap[T](k: Class[T]): T                        = throw new SQLException("Not a wrapper")
  }

  def awaitBlocked(
    openRaw: => Connection,
    queryFragment: String,
    holderPid: Option[Int] = None,
    lockType: Option[String] = None,
    waiterPid: Option[Int] = None
  ): Unit = Using.resource(openRaw) { observer =>
    val deadline  = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
    val pidClause = holderPid.fold("cardinality(pg_blocking_pids(a.pid)) > 0")(_ => "? = ANY(pg_blocking_pids(a.pid))")
    val waiterClause = waiterPid.fold("")(_ => " AND a.pid = ?")
    val typeClause   = lockType.fold("")(_ => " AND l.locktype = ?")
    val sql =
      s"""SELECT EXISTS(SELECT 1 FROM pg_stat_activity a JOIN pg_locks l ON l.pid = a.pid AND NOT l.granted$typeClause
         | WHERE a.wait_event_type = 'Lock' AND a.pid <> pg_backend_pid()
         |   AND a.query LIKE ?$waiterClause AND $pidClause)""".stripMargin
    def waiting: Boolean = Using.resource(observer.prepareStatement(sql)) { q =>
      Vector[Option[String | Int]](lockType, Some(s"%$queryFragment%"), waiterPid, holderPid).flatten.zipWithIndex
        .foreach {
          case (v: String, idx) => q.setString(idx + 1, v)
          case (p: Int, idx)    => q.setInt(idx + 1, p)
        }
      Using.resource(q.executeQuery()) { rs => rs.next() && rs.getBoolean(1) }
    }
    while (!waiting && System.nanoTime() < deadline) Thread.sleep(10)
    val hint = s"expected backend blocked on $queryFragment (holder=$holderPid, waiter=$waiterPid): "
    withClue(hint) { waiting shouldBe true }
  }
}
