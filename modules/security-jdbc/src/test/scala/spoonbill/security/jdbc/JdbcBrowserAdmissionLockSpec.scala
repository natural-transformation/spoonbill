package spoonbill.security.jdbc

import java.util.UUID
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.concurrent.{Await, ExecutionContext, Future}
import scala.concurrent.duration.*
import scala.util.Using
import spoonbill.auth.BrowserView
import spoonbill.core.auth.BrowserRetentionPolicy
import spoonbill.core.security.Identifiers.ConnectionId

class JdbcBrowserAdmissionLockSpec extends AnyFlatSpec with Matchers {
  import JdbcBrowserLockOrderFixture.*
  import LockStage.*

  private given ExecutionContext                 = ExecutionContext.global
  private def await[A](v: Future[A]): A          = Await.result(v, 20.seconds)
  private def accepted[E, A](v: Either[E, A]): A = v.fold(e => fail(s"Unexpected rejection: $e"), identity)
  private def connectionId: ConnectionId         = ConnectionId.fromUuid(UUID.randomUUID())
  private val slotKey = Some(binding.digest.bytes.map(b => f"${b & 0xff}%02x").mkString)

  private def committedEvents(txs: Vector[TxRecord]): Vector[LockEvent] = {
    txs.size shouldBe 1
    txs.head.committed shouldBe true
    txs.head.events
  }

  private def checkFreshInsert(db: JdbcBrowserLockOrderFixture, view: BrowserView[String])(begin: => UUID): Unit = {
    val (id, txs) = db.observeDomainResult(begin)
    val events    = committedEvents(txs)
    val prefix    = events.init
    val hostLock  = view.identity.sessionId.map(sid => LockEvent(Host, LockKind.SelectForUpdate, Some(sid.toString)))
    val requiredLocks = hostLock.toVector ++ Vector(
      LockEvent(Slot, LockKind.SelectForUpdate, slotKey),
      LockEvent(View, LockKind.SelectForUpdate, Some(BrowserView.key(view.qsid)))
    )
    prefix.head shouldBe LockEvent(RealmExclusive, LockKind.Advisory, Some(db.realmKey))
    // The host may be rechecked. Each authority row must already be locked when lease renewal starts.
    prefix.tail.takeWhile(_.kind == LockKind.SelectForUpdate).distinct shouldBe requiredLocks
    prefix.map(_.stage).distinct shouldBe (RealmExclusive +: requiredLocks.map(_.stage))
    JdbcLockTrace.checkMonotonicRowLocks(prefix) shouldBe Right(())
    events.last shouldBe LockEvent(Ceremony, LockKind.Insert, Some(id.toString))
  }

  "Beginning a ceremony" should "lock the current authority before inserting the newly issued ceremony key" in {
    Using.resource(new JdbcBrowserLockOrderFixture) { db =>
      val p    = db.sharedConcurrentProvider()
      val anon = accepted(await(p.capture(binding, None, activate = false)))
      val view = accepted(await(p.claim(anon, qsid, connectionId, existingOnly = false)))
      checkFreshInsert(db, view) {
        accepted(await(p.begin(view, "login"))).id.value
      }

      val (active, _, _) = db.signIn(p)
      checkFreshInsert(db, active) {
        accepted(await(p.beginReplacement(active, "rotate"))).id.value
      }
    }
  }

  private def canTakeSharedRealm(db: JdbcBrowserLockOrderFixture): Boolean =
    Using.resource(db.rawConnection()) { conn =>
      Using.resource(conn.prepareStatement("SELECT pg_try_advisory_xact_lock_shared(hashtextextended(?,0))")) { q =>
        q.setString(1, db.realmKey)
        Using.resource(q.executeQuery()) { rows => rows.next(); rows.getBoolean(1) }
      }
    }

  "A due admission sweep" should "hold the exclusive realm lock through view and slot reclamation" in {
    Using.resource(new JdbcBrowserLockOrderFixture) { db =>
      val p    = db.provider
      val anon = accepted(await(p.capture(binding, None, activate = false)))
      val view = accepted(await(p.claim(anon, qsid, connectionId, existingOnly = false)))
      await(p.release(view))
      val policy = BrowserRetentionPolicy()
      db.clock.set(start.plusSeconds(policy.idleBindingSeconds.max(policy.idleViewSeconds) + 1))

      val held = new db.HeldTx
      val (recreated, txs) = held.holding {
        held.lock(db.sqlView) { q => q.setString(1, db.realm); q.setString(2, BrowserView.key(qsid)) }
        db.observeDomainResult {
          val capturing = p.capture(binding, None, activate = false)
          db.awaitBlocked("WITH removed AS (DELETE FROM spoonbill_browser_view", Some(held.pid))
          canTakeSharedRealm(db) shouldBe false
          held.release()
          accepted(await(capturing))
        }
      }
      canTakeSharedRealm(db) shouldBe true

      // These set-based writes run before capture examines its own binding. Both CTE deletes
      // have to reclaim a row for the recreated generation and first owned epoch to advance.
      val sweep = Vector(
        LockEvent(RealmExclusive, LockKind.Advisory, Some(db.realmKey)),
        LockEvent(Slot, LockKind.Update, None),
        LockEvent(View, LockKind.Update, None),
        LockEvent(Material, LockKind.Delete, None),
        LockEvent(Material, LockKind.Delete, None),
        LockEvent(Ceremony, LockKind.Delete, None),
        LockEvent(View, LockKind.Delete, None),
        LockEvent(Slot, LockKind.Delete, None)
      )
      val events = committedEvents(txs)
      events.take(sweep.size) shouldBe sweep
      val capture = events.drop(sweep.size)
      val kinds   = Vector(LockKind.Insert, LockKind.SelectForUpdate, LockKind.Update)
      capture shouldBe kinds.map(kind => LockEvent(Slot, kind, slotKey))
      recreated.generation shouldBe anon.generation + 1
      // A release advances the old epoch once; reclaiming the row raises the floor once more.
      accepted(await(p.claim(recreated, qsid, connectionId, existingOnly = false))).epoch shouldBe view.epoch + 2
    }
  }
}
