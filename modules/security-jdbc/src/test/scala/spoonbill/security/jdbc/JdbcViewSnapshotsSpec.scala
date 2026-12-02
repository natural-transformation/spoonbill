package spoonbill.security.jdbc

import java.sql.PreparedStatement
import java.util.UUID
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.concurrent.{Await, ExecutionContext, Future}
import scala.concurrent.duration.*
import scala.util.Using
import spoonbill.auth.BrowserView
import spoonbill.core.security.Identifiers.ConnectionId
import spoonbill.core.security.Versions.ViewRevision
import spoonbill.snapshot.*

class JdbcViewSnapshotsSpec extends AnyFlatSpec with Matchers {
  case class Counter(value: Int) derives StateSchema
  private given ExecutionContext = ExecutionContext.global
  private def await[A](future: Future[A]): A = Await.result(future, 20.seconds)
  private def accepted[E, A](value: Either[E, A]): A = value.fold(error => fail(error.toString), identity)

  private class Fixture(val limits: SnapshotLimits = SnapshotLimits.default) extends JdbcBrowserLockOrderFixture {
    val (view, _, _) = signIn(provider)
    val namespace = provider.namespace
    val viewId = BrowserView.key(view.qsid)
    val format = new SnapshotFormat[Counter](accepted(SchemaId.parse("counter")), accepted(SchemaVersion.fromInt(1)), limits)

    def bound(schema: SnapshotFormat[Counter] = format, owner: BrowserView[String] = view) =
      JdbcBrowserSnapshots.store(provider, owner, schema).get

    def reclaim() = accepted(await(provider.claim(view.identity, view.qsid, ConnectionId.fromUuid(UUID.randomUUID()), true)))

    def scope(statement: PreparedStatement): Unit = {
      statement.setString(1, realm); statement.setString(2, namespace); statement.setString(3, viewId)
    }
    def sql[A](text: String)(run: PreparedStatement => A): A =
      Using.resource(rawConnection())(connection => Using.resource(connection.prepareStatement(text))(run))
    def restored(store: JdbcInlineSnapshotStore[Future, String, Counter] = bound()): (ViewRevision, Counter) =
      accepted(await(store.load())) match {
        case SnapshotLoad.Restored(revision, value) => revision -> value
        case other => fail(s"Expected restored data, got $other")
      }
  }

  "Durable typed snapshots" should "restore after release and takeover while fencing the prior owner" in Using.resource(new Fixture) { db =>
    val old = db.bound()
    await(old.load()) shouldBe Right(SnapshotLoad.Empty(ViewRevision.initial))
    val revision = accepted(await(old.save(ViewRevision.initial, Counter(41))))
    await(db.provider.release(db.view))
    val resumed = db.bound(owner = db.reclaim())
    await(db.provider.release(db.view))
    await(old.save(revision, Counter(99))) shouldBe Left(ViewSnapshotError.AccessDenied)
    db.restored(resumed) shouldBe (revision -> Counter(41))
    val updated = accepted(await(resumed.save(revision, Counter(42))))
    db.restored(resumed) shouldBe (updated -> Counter(42))
  }

  it should "commit exactly one same-owner write for an expected revision" in Using.resource(new Fixture) { db =>
    val revision = accepted(await(db.bound().save(ViewRevision.initial, Counter(0))))
    val results = await(Future.traverse(Vector(11, 12))(n => db.bound().save(revision, Counter(n))))
    results.count(_.isRight) shouldBe 1
    results.count(_ == Left(ViewSnapshotError.RevisionConflict)) shouldBe 1
    val (storedRevision, value) = db.restored()
    storedRevision.toLong shouldBe 2L
    Set(11, 12) should contain(value.value)
  }

  it should "require a revision-preserving reset when any stored identity field differs" in Using.resource(new Fixture) { db =>
    var revision = accepted(await(db.bound().save(ViewRevision.initial, Counter(37))))
    for (mutation <- Seq("subject_key='other'", "scope_key='other'", "session_id='00000000-0000-0000-0000-000000000000'",
      "security_generation=security_generation+1", "slot_generation=slot_generation+1")) {
      db.sql(s"UPDATE spoonbill_view_snapshot SET $mutation WHERE realm=? AND cookie_namespace=? AND view_id=?") { query =>
        db.scope(query); query.executeUpdate() shouldBe 1
      }
      val store = db.bound()
      await(store.load()) shouldBe Right(SnapshotLoad.ResetRequired(revision, SnapshotResetReason.IdentityChanged))
      await(store.save(revision, Counter(0))) shouldBe Left(ViewSnapshotError.ResetRequired)
      revision = accepted(await(store.reset(revision, Counter(0))))
      db.restored() shouldBe (revision -> Counter(0))
    }
  }

  it should "reject schema evolution until an explicit current-owner reset" in Using.resource(new Fixture) { db =>
    val revision = accepted(await(db.bound().save(ViewRevision.initial, Counter(7))))
    val next = new SnapshotFormat[Counter](db.format.schemaId, accepted(SchemaVersion.fromInt(2)))
    val upgraded = db.bound(schema = next)
    await(upgraded.load()) shouldBe Right(SnapshotLoad.ResetRequired(revision, SnapshotResetReason.SchemaChanged))
    await(upgraded.save(revision, Counter(0))) shouldBe Left(ViewSnapshotError.ResetRequired)
    val reset = accepted(await(upgraded.reset(revision, Counter(0))))
    reset.toLong shouldBe 2L
    await(upgraded.reset(reset, Counter(0))) shouldBe Left(ViewSnapshotError.ResetNotRequired)
    db.restored(upgraded) shouldBe (reset -> Counter(0))
  }

  it should "fail closed on compatible corrupt or oversized payload and refuse an automatic reset" in Using.resource(
    new Fixture(accepted(SnapshotLimits.create(maxUtf8Bytes = 64, maxNodes = 8, maxStringUtf8Bytes = 32)))
  ) { db =>
    val revision = accepted(await(db.bound().save(ViewRevision.initial, Counter(1))))
    def corrupt(bytes: Array[Byte]): Unit = db.sql("UPDATE spoonbill_view_snapshot SET payload = ? WHERE realm = ? AND cookie_namespace = ? AND view_id = ?") { statement =>
      statement.setBytes(1, bytes); statement.setString(2, db.realm); statement.setString(3, db.namespace)
      statement.setString(4, db.viewId); statement.executeUpdate(); ()
    }
    corrupt(Array[Byte](1, 2, 3))
    await(db.bound().load()) shouldBe Left(ViewSnapshotError.MalformedSnapshot)
    await(db.bound().reset(revision, Counter(0))) shouldBe Left(ViewSnapshotError.ResetNotRequired)
    corrupt(new Array[Byte](SnapshotBinaryCodec.maxEncodedBytes(db.limits) + 1))
    await(db.bound().load()) shouldBe Left(ViewSnapshotError.MalformedSnapshot)
  }

  it should "read explicitly compatible schemas without rewriting the acknowledged projection until the next commit" in Using.resource(new Fixture) { db =>
    val revision = accepted(await(db.bound().save(ViewRevision.initial, Counter(7))))
    val next = new SnapshotFormat[Counter](db.format.schemaId, accepted(SchemaVersion.fromInt(2)))
      .reading(db.format)(old => Right(Counter(old.value + 10)))
    val upgraded = db.bound(schema = next)
    db.restored(upgraded) shouldBe (revision -> Counter(17))
    db.restored() shouldBe (revision -> Counter(7))
    val saved = accepted(await(upgraded.save(revision, Counter(18))))
    saved.toLong shouldBe 2L
    db.restored(upgraded) shouldBe (saved -> Counter(18))
    await(db.bound().load()) shouldBe Right(SnapshotLoad.ResetRequired(saved, SnapshotResetReason.SchemaChanged))
  }

  it should "reject payload metadata disagreement even when both declared schemas have compatible readers" in Using.resource(new Fixture) { db =>
    accepted(await(db.bound().save(ViewRevision.initial, Counter(7))))
    val next = new SnapshotFormat[Counter](db.format.schemaId, accepted(SchemaVersion.fromInt(2)))
      .reading(db.format)(Right(_))
    db.sql("UPDATE spoonbill_view_snapshot SET schema_version = 2 WHERE realm = ? AND cookie_namespace = ? AND view_id = ?") { statement =>
      db.scope(statement); statement.executeUpdate()
    }
    await(db.bound(schema = next).load()) shouldBe Left(ViewSnapshotError.MalformedSnapshot)
  }

  it should "roll back payload replacement if the view revision update fails" in Using.resource(new Fixture) { db =>
    val revision = accepted(await(db.bound().save(ViewRevision.initial, Counter(4))))
    val name = "snapshot_test_" + UUID.randomUUID().toString.replace("-", "")
    Using.resource(db.rawConnection()) { connection =>
      Using.resource(connection.createStatement())(_.executeUpdate(
        s"ALTER TABLE spoonbill_browser_view ADD CONSTRAINT $name CHECK (realm <> '${db.realm}' OR snapshot_revision <= 1)"))
    }
    try {
      await(db.bound().save(revision, Counter(99))) shouldBe Left(ViewSnapshotError.StorageFailure)
      db.restored() shouldBe (revision -> Counter(4))
    } finally Using.resource(db.rawConnection()) { connection =>
      Using.resource(connection.createStatement())(_.executeUpdate(s"ALTER TABLE spoonbill_browser_view DROP CONSTRAINT $name"))
    }
  }

  it should "report a missing view as a stale owner" in Using.resource(new Fixture) { db =>
    val store = db.bound()
    db.sql("DELETE FROM spoonbill_browser_view WHERE realm=? AND cookie_namespace=? AND view_id=?") { q =>
      db.scope(q)
      q.executeUpdate() shouldBe 1
    }
    await(store.load()) shouldBe Left(ViewSnapshotError.StaleOwner)
  }

  it should "roll back the payload when PostgreSQL skips the locked revision update" in Using.resource(new Fixture) { db =>
    val store = db.bound()
    val revision = accepted(await(store.save(ViewRevision.initial, Counter(4))))
    Using.resource(db.rawConnection()) { connection =>
      Using.resource(connection.createStatement()) { statement =>
        statement.executeUpdate("CREATE FUNCTION skip_revision() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN RETURN NULL; END; $$")
        statement.executeUpdate("""CREATE TRIGGER skip_revision BEFORE UPDATE OF snapshot_revision ON spoonbill_browser_view
          FOR EACH ROW EXECUTE FUNCTION skip_revision()""")
      }
    }
    await(store.save(revision, Counter(99))) shouldBe Left(ViewSnapshotError.StorageFailure)
    db.restored(store) shouldBe (revision -> Counter(4))
  }

  for (change <- Seq("logout", "takeover", "expiry")) {
    it should s"refuse a snapshot write when $change wins during the slot lock wait" in Using.resource(new Fixture) { db =>
      val store = db.bound()
      val revision = accepted(await(store.save(ViewRevision.initial, Counter(4))))
      Using.resource(db.rawConnection()) { blocker =>
        blocker.setAutoCommit(false)
        Using.resource(blocker.prepareStatement(db.sqlSlot)) { query =>
          query.setString(1, db.realm)
          Using.resource(query.executeQuery())(_.next() shouldBe true)
        }
        val writing = store.save(revision, Counter(99))
        db.awaitBlocked("spoonbill_browser_slot", Some(JdbcLockTrace.backendPid(blocker)))
        change match {
          case "logout" =>
            Using.resource(blocker.createStatement())(_.executeUpdate(
              "UPDATE spoonbill_browser_slot SET generation=generation+1,current_session_id=NULL"))
          case "takeover" =>
            Using.resource(blocker.createStatement())(_.executeUpdate(
              "UPDATE spoonbill_browser_view SET owner_id=NULL,epoch=epoch+1"))
          case "expiry" => db.clock.set(db.view.principal.get.expiresAt)
        }
        blocker.commit()
        await(writing) shouldBe Left(ViewSnapshotError.AccessDenied)
        db.sql("SELECT snapshot_revision FROM spoonbill_browser_view WHERE realm=? AND cookie_namespace=? AND view_id=?") { q =>
          db.scope(q)
          Using.resource(q.executeQuery()) { rows => rows.next() shouldBe true; rows.getLong(1) shouldBe revision.toLong }
        }
      }
    }
  }
}
