package spoonbill.security.jdbc

import java.util.UUID
import java.util.concurrent.{CountDownLatch, TimeUnit}
import java.util.concurrent.atomic.AtomicInteger
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.concurrent.{Await, ExecutionContext, Future}
import scala.concurrent.duration.*
import scala.util.Using
import spoonbill.Qsid
import spoonbill.action.InvocationBinding
import spoonbill.auth.*
import spoonbill.security.Identifiers.{ConnectionId, InvocationId}

/**
 * Verifies PostgreSQL lock order (`realm -> ceremony -> host -> slot -> view [-> material]`)
 * using both per-transaction SQL/DML + bound-row-key execution traces and live two-connection
 * contention observed via `pg_stat_activity` and `pg_locks`.
 */
class JdbcBrowserLockOrderSpec extends AnyFlatSpec with Matchers {
  import JdbcBrowserLockOrderFixture.*

  private given ExecutionContext                     = ExecutionContext.global
  private def await[A](value: Future[A]): A          = Await.result(value, 20.seconds)
  private def accepted[E, A](value: Either[E, A]): A = value.fold(err => fail(s"Unexpected rejection: $err"), identity)

  private def firstStages(tx: TxRecord): Vector[String] =
    tx.events.map(_.stage).foldLeft(Vector.empty[String]) { (acc, s) => if (acc.contains(s)) acc else acc :+ s }

  private def assertTxOrder(tx: TxRecord, expectedFirstStages: Vector[String]): Unit = {
    JdbcLockTrace.checkMonotonicRowLocks(tx.events) shouldBe Right(())
    firstStages(tx) shouldBe expectedFirstStages
  }

  "Row-key monotonic validator" should
    "reject unscoped DML (MD), out-of-order DML (MF), and delayed successor FOR UPDATE (MH)" in {
      val md = Vector(
        LockEvent("realm-exclusive", LockKind.Advisory, Some("r")),
        LockEvent("view", LockKind.Update, None),
        LockEvent("ceremony", LockKind.SelectForUpdate, Some("c1"))
      )
      JdbcLockTrace.checkMonotonicRowLocks(md).isLeft shouldBe true

      val mf = Vector(
        LockEvent("realm-shared", LockKind.Advisory, Some("r")),
        LockEvent("view", LockKind.Update, Some("v1")),
        LockEvent("host", LockKind.SelectForUpdate, Some("h1"))
      )
      JdbcLockTrace.checkMonotonicRowLocks(mf).isLeft shouldBe true

      val mh = Vector(
        LockEvent("realm-exclusive", LockKind.Advisory, Some("r")),
        LockEvent("ceremony", LockKind.SelectForUpdate, Some("c1")),
        LockEvent("host", LockKind.SelectForUpdate, Some("pred")),
        LockEvent("host", LockKind.Insert, Some("succ")),
        LockEvent("slot", LockKind.SelectForUpdate, Some("s1")),
        LockEvent("view", LockKind.SelectForUpdate, Some("v1")),
        LockEvent("host", LockKind.SelectForUpdate, Some("succ"))
      )
      JdbcLockTrace.checkMonotonicRowLocks(mh).isLeft shouldBe true
    }

  "Missing-row lock probe" should "fail instead of reporting locked or busy when a probe matches zero rows" in Using
    .resource(new JdbcBrowserLockOrderFixture) { db =>
      val held = new db.HeldTx
      held.holding {
        val missing = intercept[org.scalatest.exceptions.TestFailedException] {
          held.tryLockNoWait(db.sqlHost) { q =>
            q.setString(1, db.realm)
            q.setObject(2, UUID.randomUUID())
          }
        }
        missing.getMessage should include("matched no row")
      }
    }

  "Per-transaction lock observations" should
    "preserve monotonic row lock order across prepare, deliver, recover, authorize, and replacement" in {
      Using.resource(new JdbcBrowserLockOrderFixture) { db =>
        val p      = db.sharedConcurrentProvider()
        val (v, c) = db.beginLogin(p)
        val prepTxs = db.observeDomainTxs(accepted(await(db.prepare(p, c))))
        prepTxs.size shouldBe 2
        assertTxOrder(prepTxs.head, Vector("realm-exclusive", "ceremony", "slot", "view"))
        assertTxOrder(prepTxs.last, Vector("realm-exclusive", "ceremony", "host", "slot", "view", "material"))

        val recTxs = db.observeDomainTxs(accepted(await(p.recover(v, c.id))))
        recTxs.size shouldBe 1
        assertTxOrder(recTxs.head, Vector("realm-exclusive", "ceremony", "host", "slot", "view"))

        val receipt = accepted(await(p.recover(v, c.id))) match {
          case BrowserRecovery.Committed(r) => r
          case other                        => fail(s"Expected committed: $other")
        }
        val delTxs = db.observeDomainTxs(await(p.deliver(receipt.completionId, binding)).get)
        delTxs.size shouldBe 1
        assertTxOrder(delTxs.head, Vector("realm-exclusive", "ceremony", "host", "slot", "material"))

        val token  = await(p.deliver(receipt.completionId, binding)).get
        val active = accepted(await(p.capture(binding, Some(token.value), activate = true)))
        val v1Conn = ConnectionId.fromUuid(UUID.randomUUID())
        val v1     = accepted(await(p.claim(active, qsid, v1Conn, existingOnly = true)))
        p.isEnrolled shouldBe true

        val sharedAuthTxs = db.observeDomainTxs(accepted(await(p.authorize(v1))))
        sharedAuthTxs.size shouldBe 1
        JdbcLockTrace.checkMonotonicRowLocks(sharedAuthTxs.head.events) shouldBe Right(())
        sharedAuthTxs.head.events.collect {
          case LockEvent(s, LockKind.Advisory | LockKind.SelectForUpdate, _) => s
        } shouldBe Vector("realm-shared", "host", "slot", "view")

        val replCeremony = accepted(await(p.beginReplacement(v1, "rotate")))
        val invId        = InvocationId.fromUuid(UUID.randomUUID())
        val replCall     = BrowserReplacementInvocation.capture(v1, new InvocationBinding(invId, v1.connectionId))
        var successorId: UUID = null
        val replPrepTxs = db.observeDomainTxs(accepted(await(p.prepareReplacement(replCeremony, replCall) { tx =>
          Using.resource(
            tx.connection.prepareStatement("UPDATE spoonbill_auth_test_host SET enabled=FALSE WHERE realm=? AND id=?")
          ) { q =>
            q.setString(1, db.realm)
            q.setObject(2, v1.identity.sessionId.get)
            q.executeUpdate() shouldBe 1
          }
          val sid = UUID.randomUUID()
          val cid = UUID.randomUUID()
          val exp = db.clock.get().plusSeconds(600)
          successorId = sid
          db.insertHostSession(tx.connection, sid, cid, exp)
          new HostSessionPrepared(sid, cid, exp, db.randomToken)
        })))
        replPrepTxs.size shouldBe 2
        replPrepTxs.foreach(tx => JdbcLockTrace.checkMonotonicRowLocks(tx.events) shouldBe Right(()))
        val replEvents = replPrepTxs.last.events
        assertTxOrder(replPrepTxs.last, Vector("realm-exclusive", "ceremony", "host", "slot", "view", "material"))
        val succLockIdx =
          replEvents.indexOf(LockEvent("host", LockKind.SelectForUpdate, Some(successorId.toString)))
        val firstSlotOrViewIdx = replEvents.indexWhere(ev => ev.stage == "slot" || ev.stage == "view")
        succLockIdx should be >= 0
        firstSlotOrViewIdx should be > succLockIdx

        val replReq    = new BrowserReplacementRequest(binding, Some(token.value), Some(replCeremony.id))
        val replRecTxs = db.observeDomainTxs(accepted(await(p.recoverReplacement(replReq))))
        replRecTxs.size shouldBe 1
        assertTxOrder(replRecTxs.head, Vector("realm-exclusive", "ceremony", "host", "slot"))
      }
      Using.resource(new JdbcBrowserLockOrderFixture) { exclusiveDb =>
        val (_, token, _) = exclusiveDb.signIn(exclusiveDb.provider)
        val active        = accepted(await(exclusiveDb.provider.capture(binding, Some(token.value), activate = false)))
        val connId        = ConnectionId.fromUuid(UUID.randomUUID())
        val vExclusive    = accepted(await(exclusiveDb.provider.claim(active, qsid, connId, existingOnly = false)))
        val legacyTxs     = exclusiveDb.observeDomainTxs(accepted(await(exclusiveDb.provider.authorize(vExclusive))))
        legacyTxs.size shouldBe 1
        assertTxOrder(legacyTxs.head, Vector("realm-exclusive", "host", "slot", "view"))
      }
    }

  "Two-connection lock boundaries" should
    "run checks beside a shared realm lock and queue later checks behind a waiting writer" in {
      Using.resource(new JdbcBrowserLockOrderFixture) { db =>
        val p              = db.sharedConcurrentProvider()
        val (view, tok, _) = db.signIn(p)
        p.isEnrolled shouldBe true
        val held = new db.HeldTx
        held.holding {
          held.lock(db.sqlRealmShared)(_.setString(1, db.realmKey))
          accepted(await(p.authorize(view)))
          val beforeHosts = db.hostResolutions.get()
          val beforeHolds = db.hostHolds.get()
          db.activeTxPids.clear()
          val loggingOut = p.logout(binding, Some(tok.value))
          db.awaitBlocked("pg_advisory_xact_lock(", Some(held.pid), Some("advisory"))
          val writerPid = Option(db.activeTxPids.poll()).getOrElse(fail("Logout writer did not open a transaction"))
          val lateCheck = p.authorize(view)
          db.awaitBlocked("pg_advisory_xact_lock_shared(", Some(writerPid), Some("advisory"))
          (db.hostResolutions.get(), db.hostHolds.get()) shouldBe (beforeHosts, beforeHolds)
          held.release()
          accepted(await(loggingOut))
          await(lateCheck) shouldBe Left(BrowserFailure.Denied)
        }
      }
    }

  it should "enforce ceremony -> host order and hold peer recovery behind an active prepare writer" in Using
    .resource(new JdbcBrowserLockOrderFixture) { db =>
      val writer  = db.sharedConcurrentProvider()
      val peer    = db.sharedConcurrentProvider()
      val (v, c1) = db.beginLogin(writer)
      val receipt = accepted(await(db.prepare(writer, c1)))
      val held    = new db.HeldTx
      held.holding {
        held.lock(db.sqlCeremony) { q =>
          q.setString(1, db.realm)
          q.setObject(2, c1.id.value)
        }
        val beforeHosts = db.hostResolutions.get()
        val delivering  = writer.deliver(receipt.completionId, binding)
        db.awaitBlocked("spoonbill_auth_ceremony", Some(held.pid))
        db.hostResolutions.get() shouldBe beforeHosts
        held.release()
        await(delivering).isDefined shouldBe true
      }
      val peerAnon = accepted(await(peer.capture(binding, None, activate = false)))
      val peerConn = ConnectionId.fromUuid(UUID.randomUUID())
      val peerView = accepted(await(peer.claim(peerAnon, Qsid("lock-device", "peer-view"), peerConn, false)))
      val second    = accepted(await(writer.begin(v, "login")))
      val writerPid = new AtomicInteger()
      val entered   = new CountDownLatch(1)
      val release   = new CountDownLatch(1)
      val writing   = db.prepare(writer, second, Some((writerPid, entered, release)))
      try {
        entered.await(10, TimeUnit.SECONDS) shouldBe true
        db.activeTxPids.clear()
        val recovering = peer.recover(peerView, second.id)
        val deadline   = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (db.activeTxPids.isEmpty && System.nanoTime() < deadline) Thread.sleep(5)
        val peerPid = Option(db.activeTxPids.poll()).getOrElse(fail("Peer recovery did not open a DB transaction"))
        db.awaitBlocked("pg_advisory_xact_lock(", Some(writerPid.get()), Some("advisory"), Some(peerPid))
        release.countDown()
        val written = accepted(await(writing))
        accepted(await(recovering)) match {
          case BrowserRecovery.Committed(r) => r.completionId shouldBe written.completionId
          case other                        => fail(s"Expected committed: $other")
        }
      } finally release.countDown()
    }

  it should "enforce host -> slot order under forward contention and retry once on reverse-order deadlock" in Using
    .resource(new JdbcBrowserLockOrderFixture) { db =>
      val p            = db.sharedConcurrentProvider()
      val (view, _, _) = db.signIn(p)
      val sessionId    = view.identity.sessionId.get
      db.assertEdgeContentionAndDeadlockRetry(
        p,
        view,
        LockProbe(
          "spoonbill_auth_test_host",
          db.sqlHost,
          q => {
            q.setString(1, db.realm)
            q.setObject(2, sessionId)
          }
        ),
        LockProbe("spoonbill_browser_slot", db.sqlSlot, _.setString(1, db.realm)),
        checkHoldsBeforeSecondLock = true
      )
    }

  it should "enforce slot -> view order under forward contention and retry once on reverse-order deadlock" in Using
    .resource(new JdbcBrowserLockOrderFixture) { db =>
      val p            = db.sharedConcurrentProvider()
      val (view, _, _) = db.signIn(p)
      val viewKey      = BrowserView.key(qsid)
      db.assertEdgeContentionAndDeadlockRetry(
        p,
        view,
        LockProbe("spoonbill_browser_slot", db.sqlSlot, _.setString(1, db.realm)),
        LockProbe(
          "spoonbill_browser_view",
          db.sqlView,
          q => {
            q.setString(1, db.realm)
            q.setString(2, viewKey)
          }
        )
      )
    }

  it should "hold the slot lock before waiting on material during deliver" in Using
    .resource(new JdbcBrowserLockOrderFixture) { db =>
      val (_, ceremony) = db.beginLogin(db.provider)
      val receipt       = accepted(await(db.prepare(db.provider, ceremony)))
      val held          = new db.HeldTx
      held.holding {
        held.lock(db.sqlMaterial) { q =>
          q.setString(1, db.realm)
          q.setObject(2, receipt.completionId)
        }
        val delivering = db.provider.deliver(receipt.completionId, binding)
        db.awaitBlocked("spoonbill_auth_material", Some(held.pid))
        db.canLockNowait(db.sqlSlot)(_.setString(1, db.realm)) shouldBe false
        held.release()
        await(delivering).isDefined shouldBe true
      }
    }
}
