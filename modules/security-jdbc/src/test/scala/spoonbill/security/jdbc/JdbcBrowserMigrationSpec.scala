package spoonbill.security.jdbc

import java.io.PrintWriter
import java.security.MessageDigest
import java.sql.{Connection, PreparedStatement, ResultSet, SQLException, SQLFeatureNotSupportedException, Timestamp}
import java.time.Instant
import java.util.{Properties, UUID}
import java.util.logging.Logger
import javax.sql.DataSource
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.concurrent.{Await, ExecutionContext, Future}
import scala.concurrent.duration.*
import scala.util.Using
import spoonbill.Qsid
import spoonbill.auth.testkit.BrowserTestSecrets.{bindingSecret, sessionToken}
import spoonbill.core.auth.HostPrincipal
import spoonbill.core.security.Identifiers.ConnectionId
import spoonbill.core.security.Sha256Digest
import spoonbill.effect.Effect
import spoonbill.recovery.*
import spoonbill.security.CredentialVault
import spoonbill.snapshot.*

/** Populated upgrade proof; all schemas and bearer credentials are disposable test fixtures. */
class JdbcBrowserMigrationSpec extends AnyFlatSpec with Matchers {
  private given ExecutionContext = ExecutionContext.global
  private given Effect[Future] = Effect.futureEffect
  private def await[A](value: Future[A]): A = Await.result(value, 20.seconds)
  private def accepted[E, A](value: Either[E, A]): A = value.fold(error => fail(error.toString), identity)
  private val now = Instant.parse("2026-12-02T12:00:00Z")
  private val namespace = "migration-browser"
  private val subjectKey = Sha256Digest.ofUtf8("subject").bytes.iterator.map(b => f"${b & 0xff}%02x").mkString
  private val up = "/spoonbill/migrations/postgresql/V8__normalize_browser_auth_columns.sql"
  private val down = "/spoonbill/rollback/postgresql/V8__restore_browser_auth_columns.sql"
  private val viewTables = Vector("spoonbill_browser_view", "spoonbill_view_snapshot",
    "spoonbill_browser_replacement", "spoonbill_snapshot_reference", "spoonbill_snapshot_read_pin")
  private val format = new SnapshotFormat[String](accepted(SchemaId.parse("migration-draft")), accepted(SchemaVersion.fromInt(1)))

  private def execute(connection: Connection, sql: String, values: Any*): Unit =
    Using.resource(connection.prepareStatement(sql)) { query =>
      bind(query, values); query.executeUpdate(); ()
    }
  private def bind(query: PreparedStatement, values: Seq[Any]): Unit = values.zipWithIndex.foreach { (value, offset) =>
    value match {
      case bytes: Array[Byte] => query.setBytes(offset + 1, bytes)
      case instant: Instant => query.setTimestamp(offset + 1, Timestamp.from(instant))
      case other => query.setObject(offset + 1, other)
    }
  }
  private def read[A](connection: Connection, sql: String, values: Any*)(f: ResultSet => A): A =
    Using.resource(connection.prepareStatement(sql)) { query =>
      bind(query, values)
      Using.resource(query.executeQuery()) { rows =>
        rows.next() shouldBe true
        val result = f(rows)
        rows.next() shouldBe false
        result
      }
    }
  private def script(connection: Connection, resource: String): Unit = {
    val sql = Using.resource(scala.io.Source.fromInputStream(getClass.getResourceAsStream(resource)))(_.mkString)
    // Execute the entire resource: V8's atomic DO block contains internal semicolons.
    Using.resource(connection.createStatement())(_.execute(sql))
    ()
  }
  private def strings(connection: Connection, sql: String): Vector[String] =
    Using.resource(connection.createStatement()) { query =>
      Using.resource(query.executeQuery(sql)) { rows =>
        val values = Vector.newBuilder[String]
        while (rows.next()) values += rows.getString(1).replace(connection.getSchema + ".", "")
        values.result()
      }
    }

  private def catalog(connection: Connection): Vector[String] = strings(connection, """
    SELECT 'column|' || c.relname || '|' || a.attnum || '|' || a.attname || '|' ||
      format_type(a.atttypid,a.atttypmod) || '|' || a.attnotnull::text || '|' ||
      COALESCE(pg_get_expr(d.adbin,d.adrelid),'') AS definition
    FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace
    JOIN pg_attribute a ON a.attrelid=c.oid AND a.attnum>0 AND NOT a.attisdropped
    LEFT JOIN pg_attrdef d ON d.adrelid=c.oid AND d.adnum=a.attnum
    WHERE n.nspname=current_schema() AND c.relkind='r' AND c.relname LIKE 'spoonbill_%'
    UNION ALL
    SELECT 'constraint|' || c.relname || '|' || k.conname || '|' || pg_get_constraintdef(k.oid)
    FROM pg_constraint k JOIN pg_class c ON c.oid=k.conrelid JOIN pg_namespace n ON n.oid=c.relnamespace
    WHERE n.nspname=current_schema() AND c.relname LIKE 'spoonbill_%'
    UNION ALL
    SELECT 'index|' || c.relname || '|' || i.relname || '|' || pg_get_indexdef(x.indexrelid)
    FROM pg_index x JOIN pg_class c ON c.oid=x.indrelid JOIN pg_class i ON i.oid=x.indexrelid
    JOIN pg_namespace n ON n.oid=c.relnamespace
    WHERE n.nspname=current_schema() AND c.relname LIKE 'spoonbill_%'
    ORDER BY definition""")

  private def contents(connection: Connection): Vector[String] = {
    val tables = strings(connection, """SELECT tablename FROM pg_tables
      WHERE schemaname=current_schema() AND tablename LIKE 'spoonbill_%' ORDER BY tablename""")
    tables.flatMap(table => strings(connection, s"SELECT '$table|' || to_jsonb(t)::text FROM $table t ORDER BY to_jsonb(t)::text"))
  }

  private final class Saved(val device: String, val session: String, secret: Char) {
    val legacyKey = s"${device.length}:$device$session"
    val binding = bindingSecret(secret.toString * 43)
    val token = sessionToken(secret.toUpper.toString * 43)
    val host = UUID.randomUUID()
    val completion = UUID.randomUUID()
    val owner = UUID.randomUUID()
    val operation = UUID.randomUUID()
    val pin = UUID.randomUUID()
    val payloadId = UUID.randomUUID()
    val value = s"saved presentation for $device"
    val payload = accepted(format.write(value).flatMap(SnapshotBinaryCodec.encode(_, format.limits)))
    val digest = accepted(Sha256Digest.fromBytes(MessageDigest.getInstance("SHA-256").digest(payload)))
  }

  private final class Fixture(referenceBacked: Boolean = true) extends AutoCloseable {
    private val referenceRevision = if (referenceBacked) 7L else 6L
    private val url = sys.env.getOrElse("SPOONBILL_JDBC_TEST_URL", cancel("Use the owned disposable PostgreSQL test database"))
    val schema = "v8_proof_" + UUID.randomUUID().toString.replace("-", "")
    val realm = "migration-" + UUID.randomUUID().toString
    private val driver = new org.postgresql.Driver()
    private def connection(): Connection = {
      val properties = new Properties()
      sys.env.get("SPOONBILL_JDBC_TEST_USER").foreach(properties.setProperty("user", _))
      sys.env.get("SPOONBILL_JDBC_TEST_PASSWORD").foreach(properties.setProperty("password", _))
      properties.setProperty("options", "-c statement_timeout=15000 -c lock_timeout=12000")
      Option(driver.connect(url, properties)).getOrElse(throw new SQLException("Unsupported PostgreSQL test URL"))
    }
    val source: DataSource = new DataSource {
      def getConnection: Connection = { val result = connection(); result.setSchema(schema); result }
      def getConnection(user: String, password: String): Connection = throw new SQLFeatureNotSupportedException()
      def getLogWriter: PrintWriter = throw new SQLFeatureNotSupportedException()
      def setLogWriter(writer: PrintWriter): Unit = throw new SQLFeatureNotSupportedException()
      def getLoginTimeout: Int = 0
      def setLoginTimeout(seconds: Int): Unit = ()
      def getParentLogger: Logger = Logger.getLogger("spoonbill.migration.test")
      def isWrapperFor(kind: Class[?]): Boolean = false
      def unwrap[T](kind: Class[T]): T = throw new SQLException("Not a wrapper")
    }
    val valid = new Saved("d", "survivor", 'a')
    val incompatible = new Saved("x", "s" * 61, 'b')
    private val host = new JdbcHostSessions[String] {
      def resolve(connection: Connection, sessionId: UUID, time: Instant): Option[HostPrincipal[String]] =
        Option.when(Set(valid.host, incompatible.host).contains(sessionId) && time.isBefore(now.plusSeconds(3600)))(
          HostPrincipal("subject", "subject", 3L, 3L, now.plusSeconds(3600)))
      def acknowledge(connection: Connection, completionId: UUID, sessionId: UUID, time: Instant): Unit = ()
    }
    def provider(): JdbcBrowserPersistence[Future, String] = new JdbcBrowserPersistence(
      source, ExecutionContext.global, realm, namespace, () => now, JdbcOwnershipMode.Exclusive(host),
      CredentialVault.aesGcm(Array.fill[Byte](32)(7)))
    Using.resource(connection()) { connection =>
      execute(connection, s"CREATE SCHEMA $schema")
      connection.setSchema(schema)
      Vector("V4__browser_auth.sql", "V5__authenticated_session_replacement.sql", "V6__browser_retention.sql",
        "V7__snapshot_references.sql").foreach(name => script(connection, s"/spoonbill/migrations/postgresql/$name"))
      seed(connection, valid); seed(connection, incompatible)
    }
    def close(): Unit = Using.resource(connection())(connection => execute(connection, s"DROP SCHEMA $schema CASCADE"))

    private def seed(connection: Connection, saved: Saved): Unit = {
      execute(connection, """INSERT INTO spoonbill_browser_slot
        (realm,cookie_namespace,binding_hash,generation,current_session_id,last_seen) VALUES (?,?,?,4,?,?)""",
        realm, namespace, saved.binding.digest.bytes, saved.host, now)
      execute(connection, """INSERT INTO spoonbill_browser_session
        (realm,cookie_namespace,token_hash,host_session_id,binding_hash,origin_generation,active_generation,expires_at)
        VALUES (?,?,?,?,?,3,4,?)""", realm, namespace, saved.token.digest.bytes, saved.host, saved.binding.digest.bytes, now.plusSeconds(3600))
      execute(connection, """INSERT INTO spoonbill_browser_completion
        (realm,cookie_namespace,completion_id,host_completion_id,token_hash,expires_at,acknowledged_at)
        VALUES (?,?,?,?,?,?,?)""", realm, namespace, saved.completion, saved.completion, saved.token.digest.bytes,
        now.plusSeconds(60), now)
      execute(connection, """INSERT INTO spoonbill_browser_view
        (realm,cookie_namespace,view_id,binding_hash,owner_id,epoch,snapshot_revision,last_seen) VALUES (?,?,?,?,?,2,7,?)""",
        realm, namespace, saved.legacyKey, saved.binding.digest.bytes, saved.owner, now)
      execute(connection, """INSERT INTO spoonbill_view_snapshot
        (realm,cookie_namespace,view_id,revision,subject_key,scope_key,session_id,security_generation,slot_generation,
        schema_id,schema_version,payload,payload_operation) VALUES (?,?,?,7,?,'policy:3',?,3,4,?,1,?,?)""",
        realm, namespace, saved.legacyKey, subjectKey, saved.host, format.schemaId.value,
        if (referenceBacked) Array.emptyByteArray else saved.payload, if (referenceBacked) saved.operation else null)
      execute(connection, """INSERT INTO spoonbill_snapshot_reference
        (realm,cookie_namespace,operation_id,view_id,payload_id,payload_digest,payload_length,owner_id,epoch,
        expected_revision,published_revision,intent,state,schema_id,schema_version,reserved_at,reservation_deadline,retired_at)
        VALUES (?,?,?,?,?,?,?,?,2,?,?,'save',?,?,1,?,?,?)""", realm, namespace, saved.operation,
        saved.legacyKey, saved.payloadId, saved.digest.bytes, saved.payload.length, saved.owner, referenceRevision - 1, referenceRevision,
        if (referenceBacked) "published" else "retired", format.schemaId.value, now, now.plusSeconds(300),
        if (referenceBacked) null else now)
      execute(connection, """INSERT INTO spoonbill_snapshot_read_pin
        (realm,cookie_namespace,pin_id,operation_id,view_id,owner_id,epoch,revision,expires_at) VALUES (?,?,?,?,?,?,2,?,?)""",
        realm, namespace, saved.pin, saved.operation, saved.legacyKey, saved.owner, referenceRevision, now.plusSeconds(60))
      execute(connection, """INSERT INTO spoonbill_browser_replacement
        (realm,namespace,ceremony_id,binding_hash,generation,predecessor_session_id,predecessor_token_hash,
        subject_key,security_version,policy_version,predecessor_expires_at,view_id,owner_id,owner_epoch,connection_id)
        VALUES (?,?,?,?,4,?,?,'subject',3,3,?,?,?,2,?)""", realm, namespace, UUID.randomUUID(), saved.binding.digest.bytes,
        saved.host, saved.token.digest.bytes, now.plusSeconds(3600).toString, saved.legacyKey, saved.owner, UUID.randomUUID())
    }

    /** Test-only 11.1 read adapter. SQL names, colon key construction, active-session checks and snapshot/reference
      * checks are retained from v11.1.0 JdbcBrowserSessions (checkHost/active/row), JdbcViewSnapshotData
      * (mismatch/readPayload), and JdbcSnapshotReferences (acquireRead). It intentionally does not construct
      * 12.0 Qsid/SessionId: 11.x accepted these 61-character sessions under the old combined-key bound.
      * The fixture host and external payload store are deterministic; this is a read path, not an old binary.
      */
    def read11(connection: Connection, saved: Saved): Unit = {
      saved.legacyKey.length should be <= 192
      read(connection, """SELECT s.host_session_id,s.binding_hash,s.active_generation,s.revoked,s.expires_at,
        c.acknowledged_at,b.generation,b.current_session_id FROM spoonbill_browser_session s
        JOIN spoonbill_browser_completion c ON s.realm=c.realm AND s.cookie_namespace=c.cookie_namespace AND s.token_hash=c.token_hash
        JOIN spoonbill_browser_slot b ON s.realm=b.realm AND s.cookie_namespace=b.cookie_namespace AND s.binding_hash=b.binding_hash
        WHERE s.realm=? AND s.cookie_namespace=? AND s.token_hash=?""", realm, namespace, saved.token.digest.bytes) { rows =>
        rows.getObject(1, classOf[UUID]) shouldBe saved.host
        rows.getBytes(2).toVector shouldBe saved.binding.digest.bytes.toVector
        rows.getLong(3) shouldBe rows.getLong(7)
        rows.getBoolean(4) shouldBe false
        now.isBefore(rows.getTimestamp(5).toInstant) shouldBe true
        rows.getTimestamp(6) should not be null
        rows.getObject(8, classOf[UUID]) shouldBe saved.host
        host.resolve(connection, saved.host, now).map(_.subject) shouldBe Some("subject")
      }
      read(connection, """SELECT binding_hash,epoch,snapshot_revision FROM spoonbill_browser_view
        WHERE realm=? AND cookie_namespace=? AND view_id=?""", realm, namespace, saved.legacyKey) { rows =>
        rows.getBytes(1).toVector shouldBe saved.binding.digest.bytes.toVector
        rows.getLong(2) should be >= 2L
        rows.getLong(3) shouldBe 7L
      }
      read(connection, """SELECT revision,subject_key,scope_key,session_id,security_generation,slot_generation,
        schema_id,schema_version,payload,payload_operation FROM spoonbill_view_snapshot
        WHERE realm=? AND cookie_namespace=? AND view_id=?""", realm, namespace, saved.legacyKey) { rows =>
        rows.getLong(1) shouldBe 7L
        rows.getString(2) shouldBe subjectKey; rows.getString(3) shouldBe "policy:3"
        rows.getObject(4, classOf[UUID]) shouldBe saved.host
        rows.getLong(5) shouldBe 3L; rows.getLong(6) shouldBe 4L
        rows.getString(7) shouldBe format.schemaId.value; rows.getInt(8) shouldBe 1
        Option(rows.getObject(10, classOf[UUID])) shouldBe Option.when(referenceBacked)(saved.operation)
        val bytes = if (referenceBacked) saved.payload else rows.getBytes(9)
        accepted(SnapshotBinaryCodec.decode(bytes, format.limits).flatMap(format.read)) shouldBe saved.value
      }
      read(connection, """SELECT payload_id,payload_digest,payload_length,published_revision,state,schema_id,schema_version
        FROM spoonbill_snapshot_reference WHERE realm=? AND cookie_namespace=? AND operation_id=? AND view_id=?""",
        realm, namespace, saved.operation, saved.legacyKey) { rows =>
        rows.getObject(1, classOf[UUID]) shouldBe saved.payloadId
        rows.getBytes(2).toVector shouldBe MessageDigest.getInstance("SHA-256").digest(saved.payload).toVector
        rows.getInt(3) shouldBe saved.payload.length
        rows.getLong(4) shouldBe referenceRevision; rows.getString(5) shouldBe (if (referenceBacked) "published" else "retired")
        format.accepts(rows.getString(6), rows.getInt(7)) shouldBe true
      }
      read(connection, """SELECT operation_id,revision FROM spoonbill_snapshot_read_pin
        WHERE realm=? AND cookie_namespace=? AND pin_id=? AND view_id=?""", realm, namespace, saved.pin, saved.legacyKey) { rows =>
        rows.getObject(1, classOf[UUID]) shouldBe saved.operation; rows.getLong(2) shouldBe referenceRevision
      }
    }

    def read12(): Unit = {
      val current = provider()
      try {
        val identity = accepted(await(current.capture(valid.binding, Some(valid.token), activate = false)))
        identity.sessionId shouldBe Some(valid.host)
        identity.principal.map(_.subject) shouldBe Some("subject")
        val view = accepted(await(current.claim(identity, Qsid.of(valid.device, valid.session),
          ConnectionId.fromUuid(UUID.randomUUID()), existingOnly = true)))
        val references = current.snapshotReferences().bind(view, SnapshotSchemaPolicy.of(format)).get
        await(references.acquireRead()) match {
          case ReferenceLoad.Pinned(pin, ref, schema) if referenceBacked =>
            pin.operation shouldBe PublicationId(valid.operation)
            pin.revision.toLong shouldBe 7L
            ref shouldBe PayloadRef(valid.payloadId, valid.digest.bytes.toVector, valid.payload.length)
            schema shouldBe SnapshotSchema(format.schemaId.value, 1)
            accepted(SnapshotBinaryCodec.decode(valid.payload, format.limits).flatMap(format.read)) shouldBe valid.value
            await(references.finishRead(pin)) shouldBe Right(())
          case ReferenceLoad.Inline(revision, schema, bytes) if !referenceBacked =>
            revision.toLong shouldBe 7L
            schema shouldBe SnapshotSchema(format.schemaId.value, 1)
            val snapshot = current.projectedSnapshots[String, String](format, value => value, (_, restored) => restored)(view).get
            await(snapshot.initialize("fresh presentation")) shouldBe valid.value
          case other => fail(s"Surviving snapshot was not readable: $other")
        }
      } finally await(current.close())
    }

    def remediate(connection: Connection): Unit = {
      // Remove only the incompatible view and its dependents after the operator has settled the test payload.
      // The session, binding and their permanent retention floors remain untouched.
      Vector("spoonbill_snapshot_read_pin", "spoonbill_snapshot_reference", "spoonbill_browser_replacement",
        "spoonbill_view_snapshot", "spoonbill_browser_view").foreach { table =>
        val column = if (table == "spoonbill_browser_replacement") "namespace" else "cookie_namespace"
        execute(connection, s"DELETE FROM $table WHERE realm=? AND $column=? AND view_id=?", realm, namespace, incompatible.legacyKey)
      }
    }
  }

  for (referenceBacked <- Vector(true, false)) {
    "V8 migration" should s"refuse intact, then upgrade and roll back populated ${if (referenceBacked) "reference" else "inline"} snapshots" in
      Using.resource(new Fixture(referenceBacked)) { fixture =>
        Using.resource(fixture.source.getConnection) { connection =>
          val oldCatalog = catalog(connection)
          val before = contents(connection)
          fixture.read11(connection, fixture.valid); fixture.read11(connection, fixture.incompatible)
          val error = intercept[SQLException](script(connection, up))
          error.getSQLState shouldBe "22023"
          Vector(fixture.realm, namespace, "spoonbill_browser_view", "session length must be between 1 and 60")
            .foreach(error.getMessage should include(_))
          catalog(connection) shouldBe oldCatalog
          contents(connection) shouldBe before
          fixture.read11(connection, fixture.valid); fixture.read11(connection, fixture.incompatible)
          fixture.remediate(connection)
          val remediated = contents(connection)
          script(connection, up)
          val migratedCatalog = catalog(connection)
          val freshSchema = fixture.schema + "_fresh"
          execute(connection, s"CREATE SCHEMA $freshSchema")
          try {
            connection.setSchema(freshSchema)
            val current = fixture.provider()
            try current.initialize(connection) finally await(current.close())
            catalog(connection) shouldBe migratedCatalog
          } finally {
            connection.setSchema(fixture.schema)
            execute(connection, s"DROP SCHEMA $freshSchema CASCADE")
          }
          // Prove the untouched migration round trip before provider claims legitimately advance owner epochs.
          script(connection, down)
          catalog(connection) shouldBe oldCatalog
          contents(connection) shouldBe remediated
          fixture.read11(connection, fixture.valid)
          script(connection, up)
          fixture.read12()
          script(connection, down)
          catalog(connection) shouldBe oldCatalog
          fixture.read11(connection, fixture.valid)
        }
      }
  }

  for (table <- viewTables) {
    "V8 preflight" should s"inspect incompatible keys in $table before any changes" in Using.resource(new Fixture()) { fixture =>
      Using.resource(fixture.source.getConnection) { connection =>
        fixture.remediate(connection)
        // Snapshot's immediate FK requires its parent; keep that parent valid and use a malformed child only
        // for this corruption probe. The missing FK is itself included in the before/after catalog comparison.
        if (table == "spoonbill_view_snapshot") {
          execute(connection, "ALTER TABLE spoonbill_view_snapshot DROP CONSTRAINT spoonbill_view_snapshot_realm_cookie_namespace_view_id_fkey")
        }
        val column = if (table == "spoonbill_browser_replacement") "namespace" else "cookie_namespace"
        if (table == "spoonbill_browser_view") execute(connection, "DELETE FROM spoonbill_view_snapshot")
        execute(connection, s"UPDATE $table SET view_id=? WHERE realm=? AND $column=?", fixture.incompatible.legacyKey, fixture.realm, namespace)
        val before = contents(connection)
        val beforeCatalog = catalog(connection)
        val error = intercept[SQLException](script(connection, up))
        error.getSQLState shouldBe "22023"
        Vector(fixture.realm, namespace, s"table=$table", "session length must be between 1 and 60")
          .foreach(error.getMessage should include(_))
        contents(connection) shouldBe before
        catalog(connection) shouldBe beforeCatalog
      }
    }
  }
}
