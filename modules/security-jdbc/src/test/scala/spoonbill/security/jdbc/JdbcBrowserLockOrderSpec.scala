package spoonbill.security.jdbc

import java.sql.PreparedStatement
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
import spoonbill.core.auth.BrowserPersistenceLimits
import spoonbill.core.security.Identifiers.{ConnectionId, InvocationId}

/**
 * Verifies PostgreSQL lock order (`realm -> ceremony -> host -> slot -> view [-> material]`)
 * using both per-transaction SQL/DML + bound-row-key execution traces and live two-connection
 * contention observed via `pg_stat_activity` and `pg_locks`.
 *
 * The monotonic checks below cover prepare, recover, deliver, authorize and replacement preparation
 * and recovery. Maintenance must resolve every eligible host before locking delivery material. A trace records
 * a statement before execution, even if it matches zero rows. The independent connection probes
 * distinguish a held row from a statement that only mentions it.
 */
class JdbcBrowserLockOrderSpec extends AnyFlatSpec with Matchers {
  import JdbcBrowserLockOrderFixture.*
  import LockStage.*

  private given ExecutionContext                     = ExecutionContext.global
  private def await[A](value: Future[A]): A          = Await.result(value, 20.seconds)
  private def accepted[E, A](value: Either[E, A]): A = value.fold(err => fail(s"Unexpected rejection: $err"), identity)

  private def firstStages(tx: TxRecord): Vector[LockStage] = tx.events.map(_.stage).distinct

  private def assertTxOrder(tx: TxRecord, expectedFirstStages: Vector[LockStage]): Unit = {
    JdbcLockTrace.checkMonotonicRowLocks(tx.events) shouldBe Right(())
    firstStages(tx) shouldBe expectedFirstStages
  }

  "Row-key monotonic validator" should
    "reject unscoped DML, out-of-order DML, and a delayed successor FOR UPDATE" in {
      val unscopedDml = Vector(
        LockEvent(RealmExclusive, LockKind.Advisory, Some("r")),
        LockEvent(View, LockKind.Update, None),
        LockEvent(Ceremony, LockKind.SelectForUpdate, Some("c1"))
      )
      JdbcLockTrace.checkMonotonicRowLocks(unscopedDml).isLeft shouldBe true

      val outOfOrderDml = Vector(
        LockEvent(RealmShared, LockKind.Advisory, Some("r")),
        LockEvent(View, LockKind.Update, Some("v1")),
        LockEvent(Host, LockKind.SelectForUpdate, Some("h1"))
      )
      JdbcLockTrace.checkMonotonicRowLocks(outOfOrderDml).isLeft shouldBe true

      val delayedSuccessorLock = Vector(
        LockEvent(RealmExclusive, LockKind.Advisory, Some("r")),
        LockEvent(Ceremony, LockKind.SelectForUpdate, Some("c1")),
        LockEvent(Host, LockKind.SelectForUpdate, Some("pred")),
        LockEvent(Host, LockKind.Insert, Some("succ")),
        LockEvent(Slot, LockKind.SelectForUpdate, Some("s1")),
        LockEvent(View, LockKind.SelectForUpdate, Some("v1")),
        LockEvent(Host, LockKind.SelectForUpdate, Some("succ"))
      )
      JdbcLockTrace.checkMonotonicRowLocks(delayedSuccessorLock).isLeft shouldBe true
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
        assertTxOrder(prepTxs.head, Vector(RealmExclusive, Ceremony, Slot, View))
        assertTxOrder(prepTxs.last, Vector(RealmExclusive, Ceremony, Host, Slot, View, Material))

        val recTxs = db.observeDomainTxs(accepted(await(p.recover(v, c.id))))
        recTxs.size shouldBe 1
        assertTxOrder(recTxs.head, Vector(RealmExclusive, Ceremony, Host, Slot, View))

        val receipt = accepted(await(p.recover(v, c.id))) match {
          case BrowserRecovery.Committed(r) => r
          case other                        => fail(s"Expected committed: $other")
        }
        val delTxs = db.observeDomainTxs(await(p.deliver(receipt.completionId, binding)).get)
        delTxs.size shouldBe 1
        assertTxOrder(delTxs.head, Vector(RealmExclusive, Ceremony, Host, Slot, Material))

        val token  = await(p.deliver(receipt.completionId, binding)).get
        val active = accepted(await(p.capture(binding, Some(token), activate = true)))
        val v1Conn = ConnectionId.fromUuid(UUID.randomUUID())
        val v1     = accepted(await(p.claim(active, qsid, v1Conn, existingOnly = true)))
        p.isEnrolled shouldBe true

        val sharedAuthTxs = db.observeDomainTxs(accepted(await(p.authorize(v1))))
        sharedAuthTxs.size shouldBe 1
        JdbcLockTrace.checkMonotonicRowLocks(sharedAuthTxs.head.events) shouldBe Right(())
        sharedAuthTxs.head.events.collect {
          case LockEvent(s, LockKind.Advisory | LockKind.SelectForUpdate, _) => s
        } shouldBe Vector(RealmShared, Host, Slot, View)

        val replCeremony = accepted(await(p.beginReplacement(v1, "rotate")))
        val invId        = InvocationId.fromUuid(UUID.randomUUID())
        val replCall     = BrowserReplacementInvocation.capture(v1, new InvocationBinding(invId, v1.connectionId))
        val successorId  = UUID.randomUUID()
        val replPrepTxs = db.observeDomainTxs(accepted(await(p.prepareReplacement(replCeremony, replCall) { tx =>
          Using.resource(
            tx.connection.prepareStatement("UPDATE spoonbill_auth_test_host SET enabled=FALSE WHERE realm=? AND id=?")
          ) { q =>
            q.setString(1, db.realm)
            q.setObject(2, v1.identity.sessionId.getOrElse(fail("Missing predecessor session id")))
            q.executeUpdate() shouldBe 1
          }
          val cid = UUID.randomUUID()
          val exp = db.clock.get().plusSeconds(600)
          db.insertHostSession(tx.connection, successorId, cid, exp)
          new HostSessionPrepared(successorId, cid, exp, db.randomToken)
        })))
        replPrepTxs.size shouldBe 2
        replPrepTxs.foreach(tx => JdbcLockTrace.checkMonotonicRowLocks(tx.events) shouldBe Right(()))
        // Admission revalidates the view under the host, slot and view locks: all of them must appear.
        assertTxOrder(replPrepTxs.head, Vector(RealmExclusive, Ceremony, Host, Slot, View))
        val replEvents = replPrepTxs.last.events
        assertTxOrder(replPrepTxs.last, Vector(RealmExclusive, Ceremony, Host, Slot, View, Material))
        val succLockIdx =
          replEvents.indexOf(LockEvent(Host, LockKind.SelectForUpdate, Some(successorId.toString)))
        val firstSlotOrViewIdx = replEvents.indexWhere(ev => ev.stage == Slot || ev.stage == View)
        succLockIdx should be >= 0
        firstSlotOrViewIdx should be > succLockIdx

        val replReq    = new BrowserReplacementRequest(binding, Some(token), Some(replCeremony.id))
        val replRecTxs = db.observeDomainTxs(accepted(await(p.recoverReplacement(replReq))))
        replRecTxs.size shouldBe 1
        assertTxOrder(replRecTxs.head, Vector(RealmExclusive, Ceremony, Host, Slot))
      }
      Using.resource(new JdbcBrowserLockOrderFixture) { exclusiveDb =>
        val (_, token, _) = exclusiveDb.signIn(exclusiveDb.provider)
        val active        = accepted(await(exclusiveDb.provider.capture(binding, Some(token), activate = false)))
        val connId        = ConnectionId.fromUuid(UUID.randomUUID())
        val vExclusive    = accepted(await(exclusiveDb.provider.claim(active, qsid, connId, existingOnly = false)))
        val legacyTxs     = exclusiveDb.observeDomainTxs(accepted(await(exclusiveDb.provider.authorize(vExclusive))))
        legacyTxs.size shouldBe 1
        assertTxOrder(legacyTxs.head, Vector(RealmExclusive, Host, Slot, View))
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
          val loggingOut = p.logout(binding, Some(tok))
          db.awaitBlocked("pg_advisory_xact_lock(", Some(held.pid), Some("advisory"))
          val writerPid = db.awaitTxPid("Logout writer did not open a transaction")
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
      val peerView = accepted(await(peer.claim(peerAnon, Qsid.of("lock-device", "peer-view"), peerConn, false)))
      val second    = accepted(await(writer.begin(v, "login")))
      val writerPid = new AtomicInteger()
      val entered   = new CountDownLatch(1)
      val release   = new CountDownLatch(1)
      val writing   = db.prepare(writer, second, Some(WriterPause(writerPid, entered, release)))
      try {
        entered.await(10, TimeUnit.SECONDS) shouldBe true
        db.activeTxPids.clear()
        val recovering = peer.recover(peerView, second.id)
        val peerPid    = db.awaitTxPid("Peer recovery did not open a DB transaction")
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

  "Maintenance with expired and live material" should "resolve eligible hosts before locking any material" in
    Using.resource(new JdbcBrowserLockOrderFixture) { db =>
      val p             = db.provider
      val (view, first) = db.beginLogin(p)
      val expiredHost   = UUID.randomUUID()
      val expired       = accepted(await(db.prepare(p, first, sessionId = expiredHost))).completionId
      db.clock.set(start.plusSeconds(1))
      def prepareMaterial(session: UUID): UUID = {
        val ceremony = accepted(await(p.begin(view, "login")))
        accepted(await(db.prepare(p, ceremony, sessionId = session))).completionId
      }
      val liveHost    = UUID.randomUUID()
      val live        = prepareMaterial(liveHost)
      val deniedHosts = Vector.fill(2)(UUID.randomUUID())
      val denied      = deniedHosts.map(prepareMaterial)
      Using.resource(db.rawConnection()) { conn =>
        val disableHost = "UPDATE spoonbill_auth_test_host SET enabled=FALSE WHERE realm=? AND id=?"
        Using.resource(conn.prepareStatement(disableHost)) { q =>
          q.setString(1, db.realm)
          deniedHosts.foreach { host =>
            q.setObject(2, host)
            q.executeUpdate() shouldBe 1
          }
        }
      }
      // Run the due sweep while every material row is still live. The later absence of the expired
      // row must come from maintenance retirement itself, even when the sweep is between runs.
      val cutoff = start.plusSeconds(BrowserPersistenceLimits().deliverySeconds)
      db.clock.set(cutoff.minusMillis(1))
      accepted(await(p.capture(binding, None, activate = false)))
      db.clock.set(cutoff)

      def material(id: UUID)(q: PreparedStatement): Unit = {
        q.setString(1, db.realm)
        q.setObject(2, id)
      }

      val held = new db.HeldTx
      val txs = db.observeDomainTxs {
        held.holding {
          held.lock(db.sqlHost) { q =>
            q.setString(1, db.realm)
            q.setObject(2, liveHost)
          }
          val maintaining = p.maintenance()
          db.awaitBlocked("spoonbill_auth_test_host", Some(held.pid))
          (Vector(expired, live) ++ denied).foreach { id =>
            db.canLockNowait(db.sqlMaterial)(material(id)) shouldBe true
          }
          held.release()
          await(maintaining)
        }
      }
      txs.size shouldBe 1
      txs.head.committed shouldBe true
      val events = txs.head.events
      events.head shouldBe LockEvent(RealmExclusive, LockKind.Advisory, Some(db.realmKey))
      events.contains(LockEvent(View, LockKind.Delete, None)) shouldBe false
      val (beforeMaterial, fromMaterial) = events.span(_.stage != Material)
      val expectedHostLocks = (liveHost +: deniedHosts).map { id =>
        LockEvent(Host, LockKind.SelectForUpdate, Some(id.toString))
      }.toSet
      beforeMaterial.filter(_.stage == Host).toSet shouldBe expectedHostLocks
      fromMaterial.exists(ev => ev.stage == Material && ev.kind == LockKind.Delete) shouldBe true
      fromMaterial.exists(_.stage == Host) shouldBe false
      Using.resource(db.rawConnection()) { conn =>
        (expired +: denied).foreach { id =>
          JdbcLockTrace.execLockQuery(conn, db.sqlMaterial)(material(id)) shouldBe LockProbeResult.Missing
        }
      }
      await(p.deliver(live, binding)).isDefined shouldBe true
    }
}
