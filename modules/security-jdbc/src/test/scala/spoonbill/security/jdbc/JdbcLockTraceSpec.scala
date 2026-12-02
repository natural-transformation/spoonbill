package spoonbill.security.jdbc

import org.scalatest.exceptions.TestFailedException
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class JdbcLockTraceSpec extends AnyFlatSpec with Matchers {
  private def classify(sql: String, params: (Int, Any)*): Option[LockEvent] =
    JdbcLockTrace.classifyEvent(sql, params.toMap)

  "The JDBC lock trace" should "record the sweep's view and slot deletes without crediting a single held row" in {
    val targets = List("spoonbill_browser_view" -> LockStage.View, "spoonbill_browser_slot" -> LockStage.Slot)
    for ((table, stage) <- targets) {
      val sql = s"""WITH removed AS (DELETE FROM $table v WHERE v.realm=? AND v.last_seen<=?
                   |  RETURNING realm,namespace)
                   |UPDATE spoonbill_browser_retention m SET view_floor=m.view_floor+1
                   |FROM removed WHERE m.realm=removed.realm""".stripMargin
      classify(sql, 1 -> "realm", 2 -> "cutoff") shouldBe Some(LockEvent(stage, LockKind.Delete, None))
    }
  }

  it should "keep reads of ordered tables out of the trace unless the statement locks them" in {
    val reads = List(
      "SELECT v.view_id FROM spoonbill_browser_view v JOIN spoonbill_browser_slot s ON s.binding_hash=v.binding_hash",
      "WITH slots AS (SELECT * FROM spoonbill_browser_slot) SELECT count(*) FROM slots",
      "DELETE FROM spoonbill_view_snapshot s USING spoonbill_browser_view v WHERE s.view_id=v.view_id",
      "UPDATE spoonbill_snapshot_reference SET state='retired' WHERE EXISTS (SELECT 1 FROM spoonbill_auth_ceremony)"
    )
    reads.foreach(sql => withClue(sql) { classify(sql) shouldBe None })
  }

  it should "credit only a direct target key and count its parameter after update assignments" in {
    val update = "UPDATE spoonbill_browser_view v SET owner_id=? WHERE v.realm=? AND v.view_id=? AND v.epoch=?"
    classify(update, 1 -> "owner", 2 -> "realm", 3 -> "v1", 4 -> 10L) shouldBe
      Some(LockEvent(LockStage.View, LockKind.Update, Some("v1")))
    val insert = "INSERT INTO spoonbill_browser_view(realm,view_id) VALUES (?::varchar,?) RETURNING view_id"
    classify(insert, 1 -> "realm", 2 -> "v1") shouldBe Some(LockEvent(LockStage.View, LockKind.Insert, Some("v1")))

    val deletes = List(
      "DELETE FROM spoonbill_browser_view WHERE view_id=? OR epoch=0",
      "DELETE FROM spoonbill_browser_view WHERE EXISTS (SELECT 1 FROM spoonbill_view_snapshot WHERE view_id=?)",
      "DELETE FROM spoonbill_browser_view v USING spoonbill_view_snapshot s WHERE s.view_id=?"
    )
    deletes.foreach { sql =>
      withClue(sql) { classify(sql, 1 -> "v1") shouldBe Some(LockEvent(LockStage.View, LockKind.Delete, None)) }
    }
  }

  it should "distinguish a fresh insert from conflict handling on another unique ceremony key" in {
    val insert = "INSERT INTO spoonbill_auth_ceremony(realm,namespace,id,completion_id) VALUES (?,?,?,?)"
    val params = List(1 -> "realm", 2 -> "scope", 3 -> "new-id", 4 -> "attempt")
    classify(insert, params*) shouldBe Some(LockEvent(LockStage.Ceremony, LockKind.Insert, Some("new-id")))

    val earlier = Vector(
      LockEvent(LockStage.Ceremony, LockKind.SelectForUpdate, Some("new-id")),
      LockEvent(LockStage.View, LockKind.SelectForUpdate, Some("view"))
    )
    for (action <- List("DO UPDATE SET expires_at=EXCLUDED.expires_at", "DO NOTHING")) {
      val sql = s"$insert ON CONFLICT(realm,namespace,completion_id) $action"
      val conflict = classify(sql, params*).getOrElse(fail(s"Missing lock event for $sql"))
      conflict shouldBe LockEvent(LockStage.Ceremony, LockKind.ConflictInsert, None)
      JdbcLockTrace.checkMonotonicRowLocks(earlier :+ conflict).isLeft shouldBe true
    }
  }

  it should "reject unexpected advisory locks even when the statement names no ordered table" in {
    for ((suffix, stage) <- List("" -> LockStage.RealmExclusive, "_shared" -> LockStage.RealmShared)) {
      val sql = s"SELECT pg_advisory_xact_lock${suffix}(hashtextextended(?,0))"
      classify(sql, 1 -> "realm") shouldBe Some(LockEvent(stage, LockKind.Advisory, Some("realm")))
    }
    for (sql <- List("SELECT pg_advisory_xact_lock(?)", "SELECT pg_catalog.pg_try_advisory_xact_lock_shared(?)")) {
      withClue(sql) { intercept[TestFailedException](classify(sql)).getMessage should include(sql) }
    }
    classify("SELECT 'pg_advisory_xact_lock(?)'") shouldBe None
  }

  it should "flag unfamiliar locking statements even when another tracked operation in the SQL is recognizable" in {
    val unsupported = List(
      "SELECT * FROM spoonbill_auth_ceremony FOR KEY SHARE",
      "SELECT * FROM ONLY spoonbill_auth_test_host FOR UPDATE",
      "INSERT INTO spoonbill_auth_material(completion_id) SELECT completion_id FROM source",
      "SELECT * FROM spoonbill_browser_slot s JOIN spoonbill_browser_view v USING (binding_hash) FOR UPDATE",
      "UPDATE public.spoonbill_browser_slot SET generation=generation+1",
      """UPDATE "spoonbill_browser_slot" SET generation=generation+1""",
      "UPDATE ONLY (spoonbill_browser_slot) SET generation=generation+1",
      "WITH x AS (DELETE FROM spoonbill_browser_view RETURNING *) DELETE FROM spoonbill_browser_slot",
      "DELETE FROM spoonbill_browser_slot WHERE EXISTS (SELECT 1 FROM spoonbill_browser_view FOR UPDATE)"
    )
    unsupported.foreach { sql =>
      withClue(sql) { intercept[TestFailedException](classify(sql)).getMessage should include(sql) }
    }
  }
}
