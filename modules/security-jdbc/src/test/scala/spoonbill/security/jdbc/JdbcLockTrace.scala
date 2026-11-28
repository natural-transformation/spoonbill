package spoonbill.security.jdbc

import java.io.PrintWriter
import java.lang.reflect.{InvocationHandler, InvocationTargetException, Method, Proxy}
import java.sql.{Connection, PreparedStatement, SQLException, SQLFeatureNotSupportedException}
import java.util.UUID
import java.util.concurrent.{ConcurrentHashMap, ConcurrentLinkedQueue, TimeUnit}
import java.util.concurrent.atomic.{AtomicBoolean, AtomicReference}
import java.util.logging.Logger
import javax.sql.DataSource
import org.scalatest.matchers.should.Matchers.*
import scala.jdk.CollectionConverters.*
import scala.util.Using

private[jdbc] enum LockKind {
  case Advisory, SelectForUpdate, Insert, Update, Delete
}

private[jdbc] enum LockProbeResult {
  case Locked, Busy, Missing
}

private[jdbc] final case class LockEvent(stage: String, kind: LockKind, rowKey: Option[String])

private[jdbc] final case class TxRecord(committed: Boolean, backendPid: Int, events: Vector[LockEvent])

private[jdbc] final case class LockProbe(table: String, sql: String, bind: PreparedStatement => Unit)

private[jdbc] object JdbcLockTrace {
  val stageRank = Map(
    "realm-exclusive" -> 0,
    "realm-shared"    -> 0,
    "ceremony"        -> 1,
    "host"            -> 2,
    "slot"            -> 3,
    "view"            -> 4,
    "material"        -> 5
  )

  private val tableInfo = Map(
    "spoonbill_auth_ceremony"  -> ("ceremony", "id"),
    "spoonbill_auth_test_host" -> ("host", "id"),
    "spoonbill_browser_slot"   -> ("slot", "binding_hash"),
    "spoonbill_browser_view"   -> ("view", "view_id"),
    "spoonbill_auth_material"  -> ("material", "attempt")
  )

  private val insertRx = "(?i)^INSERT\\s+INTO\\s+([a-z_]+)\\s*\\(([^)]+)\\)\\s*VALUES\\s*\\(([^)]+)\\)".r
  private val updateRx = "(?i)^UPDATE\\s+([a-z_]+)\\b".r
  private val deleteRx = "(?i)^DELETE\\s+FROM\\s+([a-z_]+)\\b".r
  private val selectRx = "(?i)\\bFROM\\s+([a-z_]+)\\b.*\\bFOR\\s+UPDATE\\b".r
  private val whereRx  = "(?i)\\bWHERE\\b".r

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
    else params.get(vals.take(pos + 1).count(_ == "?")).flatMap(formatKey)
  }

  private def whereKey(norm: String, keyCol: String, params: Map[Int, Any]): Option[String] =
    whereRx.findFirstMatchIn(norm).flatMap { m =>
      val tail = norm.substring(m.end)
      s"(?i)(?:\\b[a-z]+\\.)?\\b$keyCol\\s*=\\s*\\?".r.findFirstMatchIn(tail).flatMap { km =>
        params.get(norm.substring(0, m.end + km.end).count(_ == '?')).flatMap(formatKey)
      }
    }

  def classifyEvent(sql: String, params: Map[Int, Any]): Option[LockEvent] = {
    val norm = sql.replaceAll("\\s+", " ").trim
    if (norm.contains("pg_advisory_xact_lock_shared"))
      Some(LockEvent("realm-shared", LockKind.Advisory, params.get(1).flatMap(formatKey)))
    else if (norm.contains("pg_advisory_xact_lock"))
      Some(LockEvent("realm-exclusive", LockKind.Advisory, params.get(1).flatMap(formatKey)))
    else
      insertRx
        .findFirstMatchIn(norm)
        .flatMap { m =>
          tableInfo.get(m.group(1).toLowerCase).map { case (stage, keyCol) =>
            LockEvent(stage, LockKind.Insert, insertKey(m.group(2), m.group(3), keyCol, params))
          }
        }
        .orElse {
          updateRx.findFirstMatchIn(norm).flatMap { m =>
            tableInfo.get(m.group(1).toLowerCase).map { case (stage, keyCol) =>
              LockEvent(stage, LockKind.Update, whereKey(norm, keyCol, params))
            }
          }
        }
        .orElse {
          deleteRx.findFirstMatchIn(norm).flatMap { m =>
            tableInfo.get(m.group(1).toLowerCase).map { case (stage, keyCol) =>
              LockEvent(stage, LockKind.Delete, whereKey(norm, keyCol, params))
            }
          }
        }
        .orElse {
          selectRx.findFirstMatchIn(norm).flatMap { m =>
            tableInfo.get(m.group(1).toLowerCase).map { case (stage, keyCol) =>
              LockEvent(stage, LockKind.SelectForUpdate, whereKey(norm, keyCol, params))
            }
          }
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
    val init = (Set.empty[(String, String)], -1, Right(()): Either[String, Unit])
    events
      .foldLeft(init) {
        case (err @ (_, _, Left(_)), _) => err
        case ((held, maxRank, Right(_)), ev) =>
          val rank     = stageRank(ev.stage)
          val already  = ev.rowKey.exists(k => held.contains(ev.stage -> k))
          val nextHeld = if (ev.kind != LockKind.Insert) ev.rowKey.fold(held)(k => held + (ev.stage -> k)) else held
          if (already) (nextHeld, maxRank, Right(()))
          else if (rank < maxRank)
            (nextHeld, maxRank, Left(s"Lock $ev acquired out of order after stage rank $maxRank in $events"))
          else (nextHeld, rank, Right(()))
      }
      ._3
  }

  private def proxy[T](iface: Class[T])(fn: (Method, Array[Object]) => Object): T =
    Proxy
      .newProxyInstance(
        getClass.getClassLoader,
        Array(iface),
        new InvocationHandler {
          def invoke(p: Object, m: Method, a: Array[Object]): Object =
            fn(m, Option(a).getOrElse(Array.empty[Object]))
        }
      )
      .asInstanceOf[T]

  private def wrapStatement(
    stmt: PreparedStatement,
    sql: String,
    buf: AtomicReference[Option[Vector[LockEvent]]],
    recording: AtomicBoolean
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
        case "executeQuery" | "executeUpdate" | "execute" | "executeBatch" if recording.get() =>
          classifyEvent(sql, params.asScala.toMap).foreach(ev => buf.updateAndGet(_.map(_ :+ ev)))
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
    activeTxPids: ConcurrentLinkedQueue[Int],
    txRecords: ConcurrentLinkedQueue[TxRecord]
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
        wrapStatement(res.asInstanceOf[PreparedStatement], argv(0).toString, buf, recording)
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
      Vector(lockType, Some(s"%$queryFragment%"), waiterPid, holderPid).flatten.zipWithIndex.foreach {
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
