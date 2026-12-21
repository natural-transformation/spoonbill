package spoonbill.state.ownership

import avocet.Id
import java.util.UUID
import java.util.concurrent.{CountDownLatch, RejectedExecutionException, ScheduledThreadPoolExecutor, TimeUnit}
import java.util.concurrent.atomic.{AtomicBoolean, AtomicLong}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.concurrent.{Await, Future, Promise}
import scala.concurrent.duration.*
import spoonbill.Qsid
import spoonbill.effect.{Effect, Reporter}
import spoonbill.internal.TimerTestSupport.Reports
import spoonbill.state.{GuardedStateManager, StateDeserializer, StateSerializer}
import StorageProtocol.*
import StorageProtocol.Command.*
import StorageProtocol.Retention.*

class InMemoryLeaseSpec extends AnyFlatSpec with Matchers {
  private given Effect[Future]          = Effect.futureEffect
  private given StateSerializer[Byte]   = value => Array(value)
  private given StateDeserializer[Byte] = _.headOption

  private val limits = Limits(
    leaseFor = Millis(10), renderFor = Millis(3), commitWithin = Millis(20), retryFor = Millis(30),
    instances = 3, unclaimed = 4, views = 4, operations = 40, nodesPerPage = 2, bytesPerPage = 16
  )
  private val settings = InMemoryLease.Settings(Millis(3), sweepLimit = 1)
  private val stable   = InstanceId(new UUID(0, 1))
  private val keep     = KeepFor(Millis(5))
  private val root     = Id.TopLevel
  private val lostWarning = "Local storage lease expired before renewal. A new lease is required for new views."
  private def await[A](future: Future[A]): A = Await.result(future, 5.seconds)

  private def render(service: InMemoryLease[Future], name: String): PageRef =
    await(service.renderLoaded(Qsid.of("device", name).viewKey, Millis(4))(Future.successful(1.toByte)) {
      (page, _) => Future.successful(page)
    }).toOption.get

  private final class Timer extends InMemoryLease.Timer {
    var fire: () => Unit      = () => fail("No scheduled task")
    var onInstall: () => Unit = () => ()
    var cancellations         = 0
    def every(period: Millis)(tick: () => Unit): () => Unit = {
      period shouldBe settings.period
      fire = tick
      onInstall()
      () => cancellations += 1
    }
  }

  private final class Fixture(policy: Limits = limits) {
    val now     = new AtomicLong()
    val timer   = new Timer
    val reports = new Reports
    val store   = new InMemoryStateRepository(policy, () => now.get(), new StorageMetrics)
    val client  = store.client[Future]
    def open(clock: Timer = timer): InMemoryLease[Future] =
      InMemoryLease.open[Future](store, settings, clock, stable, reports).toOption.get

    def publish(name: String): PageRef = {
      // Registration and reservation consume the two receipts budgeted per page.
      val renderer = InMemoryLease.open[Future](store, settings, new Timer, reporter = reports).toOption.get
      try render(renderer, name)
      finally renderer.close()
    }
  }

  private final class Held(val service: InMemoryLease[Future], page: PageRef, policy: Retention = keep) {
    private val entered = Promise[service.View]()
    private val done    = Promise[Unit]()
    private val request = service.claim(page, policy) { view =>
      entered.success(view)
      done.future
    }
    val view = await(entered.future)
    def finish(): Unit = {
      done.success(())
      await(request) shouldBe Right(())
    }
  }

  "Periodic maintenance" should "renew and sweep one due page per tick with no free receipts" in {
    val f = new Fixture(limits.copy(operations = 8))
    val service = f.open()
    val held = new Held(service, f.publish("live"))
    f.publish("first")
    f.publish("second")
    await(f.client.admit(Register(stable))) shouldBe Left(Rejection.Capacity)
    val refused = service.renderLoaded[Byte, Unit](Qsid.of("device", "busy").viewKey, Millis(4))(Future.successful(1.toByte)) {
      (_, _) => fail("rendered without a free receipt")
    }
    await(refused) shouldBe Left(Rejection.Capacity)
    f.store.metrics.capacityRefusals shouldBe 1L
    f.now.set(6)
    f.timer.fire()
    await(f.client.expiredCandidates(3)).size shouldBe 1
    f.store.metrics.expirations shouldBe 1L
    f.now.set(10)
    f.timer.fire()
    await(f.client.expiredCandidates(3)) shouldBe empty
    f.store.metrics.expirations shouldBe 2L
    await(held.view.manager.read[Byte](root)) shouldBe Some(1.toByte)
    await(held.view.release(Discard))
    await(held.view.live) shouldBe false
    intercept[StateRepository.Rejected](await(held.view.manager.snapshot)).reason shouldBe Rejection.Lost
    f.store.metrics.staleOperations shouldBe 1L
    f.store.metrics.pendingReleases shouldBe 0L
    held.finish()
    service.close()
    f.timer.cancellations shouldBe 1
  }

  it should "stop at the deadline and leave a stable replacement's epoch alone" in {
    val f       = new Fixture
    val first   = f.open()
    val retired = new Held(first, f.publish("old"))
    InMemoryLease.open[Future](f.store, settings, new Timer, stable, f.reports) shouldBe Left(Rejection.AlreadyActive)
    f.now.set(10)
    val nextTimer = new Timer
    val next      = f.open(nextTimer)
    val current   = new Held(next, f.publish("current"))
    f.timer.fire()
    f.timer.cancellations shouldBe 1
    f.reports.warnings shouldBe Vector(lostWarning)
    await(first.active) shouldBe false
    await(retired.view.live) shouldBe false
    retired.finish()
    f.now.set(19)
    f.timer.fire() // A cancelled task already dispatched by the executor.
    f.reports.warnings shouldBe Vector(lostWarning)
    f.store.metrics.renewalFailures shouldBe 1L
    await(current.view.live) shouldBe true
    f.now.set(20)
    await(current.view.live) shouldBe false
    current.finish()
    next.close()
    nextTimer.cancellations shouldBe 1
  }

  it should "allow a replacement to claim a new page even when the loss warning throws" in {
    val f = new Fixture
    val failing = new Reporter {
      export f.reports.{debug, error, info}
      def warning(message: String): Unit = {
        f.reports.warning(message)
        throw new IllegalStateException("warning failed")
      }
      def warning(message: String, cause: Throwable): Unit = warning(message)
    }
    val old = InMemoryLease.open[Future](f.store, settings, f.timer, stable, failing).toOption.get
    f.now.set(11)
    f.timer.fire()
    f.timer.fire()
    f.reports.warnings shouldBe Vector(lostWarning)
    f.reports.errors shouldBe empty
    f.timer.cancellations shouldBe 1
    await(old.active) shouldBe false
    val page = f.publish("after-pause")
    await(old.claim(page, Discard)(_ => fail("expired lease"))) shouldBe Left(Rejection.Lost)
    StorageCounts.read(f.store.metrics) shouldBe StorageCounts(stale = 1, renewalsFailed = 1)
    await(old.renderLoaded[Byte, Unit](page.key, Millis(4))(fail("expired loader"))((_, _) => fail("expired render"))) shouldBe
      Left(Rejection.Lost)
    StorageCounts.read(f.store.metrics) shouldBe StorageCounts(stale = 2, renewalsFailed = 1)
    val next = f.open(new Timer)
    try await(next.claim(page, Discard)(_.manager.read[Byte](root))) shouldBe Right(Some(1.toByte))
    finally next.close()
  }

  it should "stay silent if explicit shutdown wins after the tick has started" in {
    val timer   = new Timer
    val reports = new Reports
    var beforeSample: () => Unit = () => ()
    val store = new InMemoryStateRepository(limits, () => { beforeSample(); 0L }, new StorageMetrics)
    val service = InMemoryLease.open[Future](store, settings, timer, reporter = reports).toOption.get
    // The tick has passed its running check but has not yet renewed the epoch.
    beforeSample = () => { beforeSample = () => (); service.close() }
    timer.fire()
    await(service.active) shouldBe false
    timer.cancellations shouldBe 1
    reports.warnings shouldBe empty
    reports.errors shouldBe empty
    store.metrics.renewalFailures shouldBe 0L
  }

  it should "remove a pending release even when the local clock fails" in {
    val metrics = new StorageMetrics
    var fault = false
    val store = new InMemoryStateRepository(limits, () => {
      if (fault) {
        fault = false
        metrics.pendingReleases shouldBe 1L
        throw new IllegalStateException("clock failed")
      }
      0L
    }, metrics)
    val service = InMemoryLease.open[Future](store, settings, new Timer, reporter = new Reports).toOption.get
    val held = new Held(service, render(service, "release"))
    fault = true
    intercept[IllegalStateException](await(held.view.release(Discard))).getMessage shouldBe "clock failed"
    metrics.pendingReleases shouldBe 0L
    held.finish()
    metrics.pendingReleases shouldBe 0L
  }

  it should "count a late shutdown's retention from the original expiry" in {
    val f       = new Fixture
    val service = f.open()
    val page    = f.publish("old")
    val held    = new Held(service, page)
    f.now.set(15)
    f.timer.fire()
    val next = f.open(new Timer)
    await(next.recover(page, Discard)(_ => Future.unit)) shouldBe Left(Rejection.Missing)
    held.finish()
    next.close()
  }

  it should "refuse expired work before it can consume the last slot needed for restart" in {
    val f = new Fixture(limits.copy(operations = 4))
    val service = f.open()
    f.now.set(9)
    val page = f.publish("fresh")
    f.now.set(10)
    await(service.claim(page, keep)(_ => fail("expired claim"))) shouldBe Left(Rejection.Lost)
    await(service.recover(page, keep)(_ => fail("expired recovery"))) shouldBe Left(Rejection.Lost)
    StorageCounts.read(f.store.metrics) shouldBe StorageCounts(stale = 2)
    val replacement = f.open(new Timer)
    service.close()
    await(replacement.active) shouldBe true
    replacement.close()
  }

  "Lease shutdown" should "retire only its own views, including at time zero, before callers finish" in {
    val f = new Fixture
    val a = f.open()
    val b = InMemoryLease.open[Future](f.store, settings, new Timer, reporter = f.reports).toOption.get
    val page = f.publish("keep")
    val gone = f.publish("discard")
    val kept = new Held(a, page)
    val discarded = new Held(a, gone, Discard)
    val live = new Held(b, f.publish("other"))
    a.close()
    a.close()
    f.timer.fire()
    f.reports.warnings shouldBe empty
    f.timer.cancellations shouldBe 1
    await(a.claim(page, keep)(_ => Future.unit)) shouldBe Left(Rejection.Lost)
    await(kept.view.live) shouldBe false
    await(discarded.view.live) shouldBe false
    await(live.view.live) shouldBe true
    await(b.recover(gone, Discard)(_ => Future.unit)) shouldBe Left(Rejection.Missing)
    val successor = f.open(new Timer)
    await(successor.recover(page, Discard) { view =>
      kept.finish() // Late finalization cannot release the replacement.
      view.manager.read[Byte](root)
    }) shouldBe Right(Some(1.toByte))
    discarded.finish()
    live.finish()
    // Only the new claim on the stopped lease was refused. The two
    // finalizers after shutdown had no remaining owner to release.
    StorageCounts.read(f.store.metrics) shouldBe StorageCounts(stale = 1)
    b.close()
    successor.close()
  }

  it should "refuse setup when the service stops after claim and before its continuation" in {
    val armed = new AtomicBoolean()
    var watch = false
    val store = new InMemoryStateRepository(limits, () => { if (watch) armed.set(true); 0L }, new StorageMetrics)
    var close: () => Unit = () => fail("not registered")
    val effect = Effect.future(Effect.FutureInstrumentation(continuation = Some(() =>
      if (armed.compareAndSet(true, false)) { watch = false; close() }
    )))
    val reports = new Reports
    val service = InMemoryLease.open[Future](store, settings, new Timer, reporter = reports)(using effect).toOption.get
    close = () => service.close()
    val page = render(service, "race")
    watch = true
    await(service.claim(page, keep)(_ => fail("stale setup"))) shouldBe Left(Rejection.Lost)
    StorageCounts.read(store.metrics) shouldBe StorageCounts(stale = 1)
    val next = InMemoryLease.open[Future](store, settings, new Timer, reporter = reports).toOption.get
    await(next.recover(page, Discard)(_ => Future.unit)) shouldBe Right(())
    next.close()
  }

  for (stage <- List("loader", "builder")) {
    "An early finalizer" should s"count the refused continuation once when the $stage resumes" in {
      val f = new Fixture
      val early = new Effect[Future] {
        export Effect.futureEffect.{blocking, delay, fail, flatMap, fork, fromTry, map, never, promise, promiseF, pure,
          recover, recoverF, run, runAsync, sequence, start, toFuture, uncancelable, unit}
        override def guarantee[A](task: Future[A])(finish: => Future[Unit]): Future[A] = {
          await(finish)
          task
        }
      }
      val service = InMemoryLease.open[Future](f.store, settings, f.timer, stable, f.reports)(using early).toOption.get
      val paused = Promise[Byte]()
      val result = service.renderLoaded(Qsid.of("device", "slow").viewKey, Millis(4)) {
        if (stage == "loader") paused.future else Future.successful(1.toByte)
      } { (_, _) =>
        if (stage == "loader") fail("built after cancellation")
        paused.future
      }
      StorageCounts.read(f.store.metrics) shouldBe StorageCounts()
      paused.success(1.toByte)
      await(result) shouldBe Left(Rejection.Lost)
      StorageCounts.read(f.store.metrics) shouldBe StorageCounts(stale = 1)
      service.close()
    }
  }

  "A view scope" should "release on synchronous and effect failures without stopping renewal" in {
    val f       = new Fixture
    val service = f.open()
    val page    = f.publish("page")
    val problem = new IllegalArgumentException("application failed")
    await(service.claim(page, keep)(_ => throw problem).failed) should be theSameInstanceAs problem
    await(service.recover(page, keep)(_ => Future.failed(problem)).failed) should be theSameInstanceAs problem
    await(service.recover(page, Discard)(_.manager.read[Byte](root))) shouldBe Right(Some(1.toByte))
    service.close()
  }

  it should "finish an explicitly released scope without going back to storage" in {
    val f       = new Fixture
    val service = f.open()
    val held    = new Held(service, f.publish("released"))
    await(held.view.release(Discard))
    f.now.set(-1) // Any extra store call would now fail.
    await(held.view.release(keep))
    held.finish()
    f.now.set(1)
    await(service.active) shouldBe true
    f.reports.errors shouldBe empty
    service.close()
  }

  it should "release storage independently of an unfinished guarded write drain" in {
    val f       = new Fixture
    val service = f.open()
    val page    = f.publish("draining")
    val held    = new Held(service, page, Discard)
    val other   = new Held(service, f.publish("other"))
    val permit  = Promise[Unit]()
    val guarded = new GuardedStateManager[Future, Byte](held.view.manager, _ => permit.future)
    val write   = guarded.write(root, 2.toByte)
    val drain   = guarded.closeAndDrain()
    await(held.view.release(keep))
    drain.isCompleted shouldBe false
    await(service.recover(page, Discard) { recovered =>
      held.finish()
      permit.success(())
      intercept[InMemoryStateRepository.Rejected](await(write)).reason shouldBe Rejection.Lost
      await(drain)
      recovered.manager.read[Byte](root)
    }) shouldBe Right(Some(1.toByte))
    f.now.set(9)
    f.timer.fire()
    f.now.set(10)
    await(other.view.manager.write(root, 3.toByte))
    other.finish()
    service.close()
  }

  it should "preserve a setup failure when the cleanup clock and reporter both throw" in {
    val f = new Fixture
    f.reports.failing = true
    val service = f.open()
    val page    = f.publish("clock")
    val problem = new IllegalArgumentException("setup failed")
    val request = service.claim(page, keep) { _ =>
      f.now.set(-1)
      Future.failed[Unit](problem)
    }
    await(request.failed) should be theSameInstanceAs problem
    f.now.set(0)
    await(service.active) shouldBe false
    f.reports.errors.size shouldBe 1
    f.timer.cancellations shouldBe 1
    val replacement = f.open(new Timer)
    await(replacement.recover(page, Discard)(_ => Future.unit)) shouldBe Right(())
    replacement.close()
  }

  "Timer installation" should "cancel a late handle when the first tick already observed expiry" in {
    val f = new Fixture
    f.timer.onInstall = () => { f.now.set(10); f.timer.fire() }
    InMemoryLease.open[Future](f.store, settings, f.timer, stable, f.reports) shouldBe Left(Rejection.Lost)
    f.timer.cancellations shouldBe 1
    f.reports.warnings shouldBe Vector(lostWarning)
    f.open(new Timer).close()
  }

  it should "report expiry during installation even if the first tick has not run" in {
    val f = new Fixture
    f.timer.onInstall = () => f.now.set(10)
    InMemoryLease.open[Future](f.store, settings, f.timer, stable, f.reports) shouldBe Left(Rejection.Lost)
    f.timer.fire()
    f.reports.warnings shouldBe Vector(lostWarning)
    f.timer.cancellations shouldBe 1
  }

  it should "sweep without a new render and leave the borrowed executor running on close" in {
    val f = new Fixture
    f.publish("unclaimed")
    f.now.set(4)
    await(f.client.expiredCandidates(1)).size shouldBe 1
    val executor = new ScheduledThreadPoolExecutor(1)
    try {
      val swept = new CountDownLatch(1)
      val timer = new InMemoryLease.Timer {
        def every(period: Millis)(tick: () => Unit): () => Unit =
          InMemoryLease.timer(executor).every(period)(() => { tick(); swept.countDown() })
      }
      val service = InMemoryLease.open[Future](f.store, settings, timer, reporter = f.reports).toOption.get
      try {
        swept.await(5, TimeUnit.SECONDS) shouldBe true
        await(f.client.expiredCandidates(1)) shouldBe empty
        await(service.active) shouldBe true
      } finally service.close()
      executor.isShutdown shouldBe false
    } finally {
      executor.shutdownNow()
      executor.awaitTermination(5, TimeUnit.SECONDS) shouldBe true
    }
  }

  it should "release the registration on executor rejection and validate the period before registration" in {
    val f = new Fixture
    intercept[IllegalArgumentException] {
      InMemoryLease.open[Future](f.store, settings, f.timer, stable, reporter = null)
    }
    intercept[IllegalArgumentException] {
      InMemoryLease.open[Future](f.store, settings.copy(period = limits.leaseFor), f.timer, stable, f.reports)
    }
    val executor = new ScheduledThreadPoolExecutor(1)
    executor.shutdown()
    intercept[RejectedExecutionException] {
      InMemoryLease.open[Future](f.store, settings, InMemoryLease.timer(executor), stable, f.reports)
    }
    f.open(new Timer).close()
  }
}
