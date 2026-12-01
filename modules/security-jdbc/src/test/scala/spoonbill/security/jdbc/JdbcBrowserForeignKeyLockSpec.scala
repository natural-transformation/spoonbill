package spoonbill.security.jdbc

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.concurrent.{Await, ExecutionContext, Future}
import scala.concurrent.duration.*
import scala.util.Using

class JdbcBrowserForeignKeyLockSpec extends AnyFlatSpec with Matchers {
  private given ExecutionContext = ExecutionContext.global

  "Browser child inserts" should "hold KEY SHARE on each referenced parent until the child transaction ends" in {
    Using.resource(new JdbcBrowserLockOrderFixture) { db =>
      db.beginLogin(db.provider)
      Using.resources(db.rawConnection(), db.rawConnection()) { (writer, observer) =>
        writer.setAutoCommit(false)
        // Each NOWAIT probe gets its own transaction so that a busy result leaves the observer usable.
        observer.setAutoCommit(true)
        def check(parent: String, insertSelect: String): Unit = withClue(s"$insertSelect from $parent: ") {
          val fromParent = s"FROM $parent WHERE realm=?"
          // A single child referencing the same single row that the observer probes. An ordinary SELECT on the
          // writer keeps the implicit FK lock distinguishable from explicit provider FOR UPDATE locks.
          try {
            Using.resource(writer.prepareStatement(s"$insertSelect $fromParent")) { q =>
              q.setString(1, db.realm)
              q.executeUpdate() shouldBe 1
            }
            def probe(mode: String): LockProbeResult =
              JdbcLockTrace.execLockQuery(observer, s"SELECT 1 $fromParent FOR $mode NOWAIT")(_.setString(1, db.realm))
            probe("NO KEY UPDATE") shouldBe LockProbeResult.Locked
            probe("UPDATE") shouldBe LockProbeResult.Busy
            writer.commit()
            probe("UPDATE") shouldBe LockProbeResult.Locked
          } finally writer.rollback()
        }

        check(
          "spoonbill_browser_slot",
          """INSERT INTO spoonbill_browser_session
            |(realm,cookie_namespace,token_hash,host_session_id,binding_hash,origin_generation,expires_at)
            |SELECT realm,cookie_namespace,decode(repeat('00',32),'hex'),gen_random_uuid(),binding_hash,
            |generation,CURRENT_TIMESTAMP""".stripMargin
        )
        check(
          "spoonbill_browser_session",
          """INSERT INTO spoonbill_browser_completion
            |(realm,cookie_namespace,completion_id,host_completion_id,token_hash,expires_at)
            |SELECT realm,cookie_namespace,gen_random_uuid(),gen_random_uuid(),token_hash,expires_at""".stripMargin
        )
        check(
          "spoonbill_auth_ceremony",
          """INSERT INTO spoonbill_auth_material(realm,namespace,attempt,payload,deliveries,expires_at)
            |SELECT realm,namespace,attempt,'x'::bytea,0,expires_at""".stripMargin
        )
        check(
          "spoonbill_browser_view",
          """INSERT INTO spoonbill_view_snapshot
            |(realm,cookie_namespace,view_id,revision,subject_key,scope_key,session_id,
            |security_generation,slot_generation,schema_id,schema_version,payload)
            |SELECT realm,cookie_namespace,view_id,1,'subject','scope',gen_random_uuid(),0,0,'test',1,'x'::bytea"""
            .stripMargin
        )
        check(
          "spoonbill_browser_slot",
          """INSERT INTO spoonbill_browser_view(realm,cookie_namespace,view_id,binding_hash,epoch)
            |SELECT realm,cookie_namespace,'2,fkview',binding_hash,1""".stripMargin
        )
      }
    }
  }

  "Ordinary and replacement begin" should "insert fresh keys while a previous ceremony on the same view is locked" in {
    Using.resource(new JdbcBrowserLockOrderFixture) { db =>
      def accepted[E, A](op: Future[Either[E, A]]): A =
        Await.result(op, 20.seconds).fold(error => fail(s"Unexpected rejection: $error"), identity)
      val (view, _, _) = db.signIn(db.provider)
      val previous     = accepted(db.provider.begin(view, "login"))
      val held         = new db.HeldTx
      held.holding {
        held.lock(db.sqlCeremony) { q =>
          q.setString(1, db.realm)
          q.setObject(2, previous.id.value)
        }
        val ordinary    = accepted(db.provider.begin(view, "login"))
        val replacement = accepted(db.provider.beginReplacement(view, "rotate"))
        Set(previous.id, ordinary.id, replacement.id).size shouldBe 3
      }
      // These inserts currently have no referenced parents. A new FK would require checking its implicit lock
      // against the host, slot and view locks that begin already holds.
      Using.resource(db.rawConnection()) { conn =>
        Using.resource(conn.createStatement()) { statement =>
          val sql =
            """SELECT conname FROM pg_constraint WHERE contype='f' AND conrelid IN
              |('spoonbill_auth_ceremony'::regclass, 'spoonbill_browser_replacement'::regclass)""".stripMargin
          Using.resource(statement.executeQuery(sql)) { rows => rows.next() shouldBe false }
        }
      }
    }
  }
}
