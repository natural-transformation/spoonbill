package spoonbill.state.ownership

import avocet.Id
import java.util.UUID
import java.util.concurrent.{CountDownLatch, Executors, RejectedExecutionException, TimeUnit}
import java.util.concurrent.atomic.{AtomicBoolean, AtomicLong}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.concurrent.{Await, ExecutionContext, Future, Promise}
import scala.concurrent.duration.*
import spoonbill.Qsid
import spoonbill.effect.{Effect, Reporter}
import spoonbill.internal.TimerTestSupport.Reports
import spoonbill.state.{StateDeserializer, StateSerializer}
import StorageProtocol.*
import StorageProtocol.Retention.*

class InMemoryPageStoreSpec extends AnyFlatSpec with Matchers {
  private given Effect[Future]               = Effect.futureEffect
  private given StateSerializer[Array[Byte]] = bytes => bytes
  private given StateDeserializer[Byte]      = _.headOption

  private val limits = Limits(
    leaseFor = Millis(10), renderFor = Millis(5), commitWithin = Millis(8), retryFor = Millis(12),
    instances = 2, unclaimed = 4, views = 4, operations = 40, nodesPerPage = 2, bytesPerPage = 4
  )
  private val settings = InMemoryLease.Settings(Millis(3), sweepLimit = 1)
  private val stable   = InstanceId(new UUID(0, 1))
  private val pageKey  = Qsid.of("device", "page").viewKey
  private val fresh    = Millis(4)
  private val keep     = KeepFor(Millis(5))
  private def await[A](future: Future[A]): A = Await.result(future, 5.seconds)

  private final class Timer extends InMemoryLease.Timer {
    var fire: () => Unit = () => fail("No scheduled task")
    var installs         = 0
    var cancellations    = 0
    def every(period: Millis)(tick: () => Unit): () => Unit = {
      period shouldBe settings.period
      installs += 1
      fire = tick
      tick() // A callback dispatched before the scheduler returns the handle.
      () => cancellations += 1
    }
  }

  private final class Fixture(policy: Limits = limits) {
    val now     = new AtomicLong()
    val timer   = new Timer
    val reports = new Reports
    @volatile var beforeSample: () => Unit = () => ()
    val store   = new InMemoryStateRepository(policy, () => { beforeSample(); now.get() }, new StorageMetrics)
    val service = open(timer).toOption.get

    def open(clock: Timer) = InMemoryPageStore.open[Future](store, settings, clock, stable, reports)
    def peer() = InMemoryPageStore.open[Future](store, settings, new Timer, reporter = reports).toOption.get
    def render(value: Byte = 1): Future[Either[Rejection, PageRef]] =
      service.render(pageKey, Array(value), fresh)(Future.successful)
    def read(page: PageRef) = service.claim(page, Discard)(_.manager.read[Byte](Id.TopLevel))
  }

  "Page store startup" should "reject invalid arguments without scheduling a task or sampling the clock" in {
    val store   = new InMemoryStateRepository(limits, () => fail("sampled the store clock"))
    val reports = new Reports
    val timer   = new Timer
    def invalid(
      repository: InMemoryStateRepository = store,
      policy: InMemoryLease.Settings = settings,
      clock: InMemoryLease.Timer = timer,
      instance: InstanceId = stable,
      reporter: Reporter = reports,
      executor: ExecutionContext = ExecutionContext.parasitic
    ): Unit = {
      intercept[IllegalArgumentException] {
        InMemoryPageStore.open[Future](repository, policy, clock, instance, reporter, executor)
      }
      timer.installs shouldBe 0
    }
    invalid(repository = null)
    for (mode <- List(Namespace.Guarded, Namespace.Projected)) {
      invalid(repository = new InMemoryStateRepository(limits.copy(namespace = mode), () => fail("sampled the store clock")))
    }
    invalid(policy = null)
    invalid(clock = null)
    invalid(instance = null)
    invalid(reporter = null)
    invalid(executor = null)
    invalid(policy = settings.copy(period = limits.leaseFor))
  }

  it should "validate before executor rejection and leave the registration available" in {
    val store    = new InMemoryStateRepository(limits.copy(operations = 1), () => 0L)
    val reports  = new Reports
    val executor = Executors.newSingleThreadScheduledExecutor()
    executor.shutdown()
    val timer = InMemoryLease.timer(executor)
    intercept[IllegalArgumentException] {
      InMemoryPageStore.open[Future](store, settings.copy(period = limits.leaseFor), timer, stable, reports)
    }
    intercept[RejectedExecutionException] {
      InMemoryPageStore.open[Future](store, settings, timer, stable, reports)
    }
    InMemoryPageStore.open[Future](store, settings, new Timer, stable, reports).toOption.get.close()
  }

  it should "keep a registration error primary when cancelling the task also fails" in {
    val problem = new IllegalArgumentException("clock failed")
    val cleanup = new IllegalStateException("cancellation failed")
    val store   = new InMemoryStateRepository(limits, () => throw problem)
    val timer   = new InMemoryLease.Timer {
      def every(period: Millis)(tick: () => Unit): () => Unit = () => throw cleanup
    }
    val error = intercept[IllegalArgumentException] {
      InMemoryPageStore.open[Future](store, settings, timer, stable, new Reports)
    }
    error should be theSameInstanceAs problem
    error.getSuppressed.toList shouldBe List(cleanup)
  }

  it should "use the process-wide storage metrics by default" in {
    InMemoryStateRepository(limits).metrics should be theSameInstanceAs spoonbill.Metrics.storage
  }

  for (expire <- List(false, true)) {
    "A local view" should s"finish after its epoch ends without a stale operation (expired=$expire)" in {
      val f = new Fixture
      val done = Promise[Unit]()
      val started = Promise[Unit]()
      val result = f.service.claim(await(f.render()).toOption.get, Discard) { _ =>
        f.service.onShutdown(() => { done.trySuccess(()); () }) shouldBe true
        started.success(())
        done.future
      }
      await(started.future)
      if (expire) {
        f.now.set(limits.leaseFor.value)
        f.timer.fire()
        done.success(())
      } else f.service.close()
      await(result) shouldBe Right(())
      StorageCounts.read(f.store.metrics) shouldBe StorageCounts(renewalsFailed = if (expire) 1 else 0)
      f.service.close()
    }
  }

  "A closed page store" should "count each refused operation without charging shutdown" in {
    val f = new Fixture
    val page = await(f.render()).toOption.get
    f.service.close()
    f.store.metrics.staleOperations shouldBe 0L
    await(f.render()) shouldBe Left(Rejection.Lost)
    f.store.metrics.staleOperations shouldBe 1L
    await(f.read(page)) shouldBe Left(Rejection.Lost)
    f.store.metrics.staleOperations shouldBe 2L
  }

  "An unguarded page" should "discard the acquired owner without serving a setup that already timed out" in {
    val f = new Fixture()
    val page = await(f.render()).toOption.get
    val setup = new PageStore.Setup[Future] {
      def begin(cancel: () => Future[Unit]): Boolean = false
      def lost(): Unit = fail("unexpected loss")
    }
    try {
      await(f.service.attach(page, setup)(_ => fail("expired setup ran"))) shouldBe Right(())
      await(f.read(page)) shouldBe Left(Rejection.Missing)
    } finally f.service.close()
  }

  "A guarded page" should "observe without taking a claim and seal a cancelled attach before acquisition" in {
    // Registration and rendering leave just one receipt for the successful claim.
    val f = new Fixture(limits.copy(operations = 3))
    val page = await(f.render()).toOption.get
    val cancelled = await(f.service.guarded(page, keep)).get
    cancelled.page shouldBe page
    cancelled.recovering shouldBe false
    await(cancelled.live) shouldBe false
    val next = await(f.service.guarded(page, keep)).get
    await(cancelled.release())
    await(cancelled.acquire()) shouldBe Left(Rejection.Lost)
    val manager = await(next.acquire()).toOption.get
    await(next.live) shouldBe true
    await(next.acquire()) shouldBe Left(Rejection.Lost)
    await(cancelled.release())
    await(manager.read[Byte](Id.TopLevel)) shouldBe Some(1.toByte)
    await(next.release())
    await(next.release())
    await(next.live) shouldBe false
    intercept[InMemoryStateRepository.Rejected](await(manager.read[Byte](Id.TopLevel))).reason shouldBe Rejection.Lost
    await(f.service.guarded(page, keep)) shouldBe None // No room to acquire the retained row.
    f.service.close()
  }

  for (stop <- List(false, true); confirmed <- List(false, true)) {
    val ending = if (stop) "host shutdown" else "release"
    val result = if (confirmed) "keep an acknowledged" else "discard an unacknowledged"
    it should s"$result reconstruction on $ending" in {
      val f = new Fixture
      val peer = f.peer()
      try {
        val page = await(f.render()).toOption.get
        val held = await(f.service.guarded(page, keep)).get
        await(held.confirmReconstruction()) shouldBe false
        val manager = await(held.acquire(reconstruct = true)).toOption.get
        await(manager.write(Id.TopLevel, Array[Byte](9)))
        if (confirmed) {
          await(held.confirmReconstruction()) shouldBe true
          await(held.confirmReconstruction()) shouldBe false
        }
        if (stop) f.service.close() else await(held.release())
        await(held.confirmReconstruction()) shouldBe false
        val next = await(peer.guarded(page, Discard))
        next.isDefined shouldBe confirmed
        next.foreach { guard =>
          val recovered = await(guard.acquire()).toOption.get
          await(recovered.read[Byte](Id.TopLevel)) shouldBe Some(9.toByte)
          await(guard.release())
        }
      } finally {
        f.service.close()
        peer.close()
      }
    }
  }

  it should "bound projected nodes and keep each manager local to its exact owner" in {
    val f = new Fixture
    try {
      val ref = await(f.service.render(pageKey, Array.emptyByteArray, fresh)(Future.successful)).toOption.get
      val first = await(f.service.guarded(ref, keep)).get
      val manager = await(first.acquireProjected()).toOption.get
      given StateSerializer[String] = _ => fail("Serialized a local component")
      given StateDeserializer[String] = _ => fail("Decoded a local component")
      val child = Id("1_2")
      val other = Id("1_3")
      await(manager.write(Id.TopLevel, "root"))
      await(manager.write(child, "child"))
      val before = await(manager.snapshot)
      val refused = intercept[InMemoryStateRepository.Rejected](await(manager.write(other, "extra")))
      refused.reason shouldBe Rejection.Capacity
      StorageCounts.read(f.store.metrics) shouldBe StorageCounts(capacity = 1)
      await(manager.write(Id.TopLevel, "edited"))
      await(manager.delete(child))
      await(manager.write(other, "replacement"))
      await(manager.read[String](Id.TopLevel)) shouldBe Some("edited")
      await(first.confirmReconstruction()) shouldBe true
      await(first.release())
      val next = await(f.service.guarded(ref, keep)).get
      val current = await(next.acquireProjected()).toOption.get
      await(current.read[String](Id.TopLevel)) shouldBe None
      await(current.read[String](other)) shouldBe None
      before[String](Id.TopLevel) shouldBe Some("root")
      before[String](child) shouldBe Some("child")
      def lost(operation: Future[?]): Unit =
        intercept[InMemoryStateRepository.Rejected](await(operation)).reason shouldBe Rejection.Lost
      lost(manager.write(Id.TopLevel, "late"))
      lost(manager.read[String](other))
      lost(manager.delete(other))
      lost(manager.snapshot)
      f.now.set(limits.leaseFor.value)
      lost(current.write(Id.TopLevel, "expired"))
      StorageCounts.read(f.store.metrics) shouldBe StorageCounts(stale = 5, capacity = 1)
    } finally f.service.close()
  }

  it should "refuse a late acknowledgement at the lease deadline before any sweep" in {
    val f = new Fixture
    try {
      val page = await(f.render()).toOption.get
      val held = await(f.service.guarded(page, keep)).get
      await(held.acquire(reconstruct = true)).isRight shouldBe true
      f.now.set(10)
      await(held.confirmReconstruction()) shouldBe false
      f.store.metrics.staleOperations shouldBe 1L
      f.timer.fire()
      await(f.service.guarded(page, keep)) shouldBe None
    } finally f.service.close()
  }

  it should "hide fresh and retained pages from guards while another owner needs both release receipts" in {
    val f = new Fixture(limits.copy(renewals = 1, releases = 2))
    try {
      val first = await(f.render()).toOption.get
      val second = await(f.service.render(Qsid.of("device", "other").viewKey, Array[Byte](2), fresh)(
        Future.successful
      )).toOption.get
      await(f.service.claim(first, keep) { _ =>
        await(f.service.guarded(second, keep)) shouldBe None
        Future.unit
      }) shouldBe Right(())
      await(f.service.claim(second, Discard) { _ =>
        await(f.service.guarded(first, keep)) shouldBe None
        Future.unit
      }) shouldBe Right(())
      await(f.service.guarded(first, keep)).get.recovering shouldBe true
    } finally f.service.close()
  }

  it should "refuse fresh pages at the view limit while allowing recovery of a retained view" in {
    val f = new Fixture(limits.copy(views = 1))
    try {
      val first = await(f.render()).toOption.get
      val second = await(f.service.render(Qsid.of("device", "other").viewKey, Array[Byte](2), fresh)(
        Future.successful
      )).toOption.get
      await(f.service.claim(first, keep) { _ =>
        await(f.service.guarded(second, keep)) shouldBe None
        Future.unit
      }) shouldBe Right(())
      await(f.service.guarded(second, keep)) shouldBe None
      val recovery = await(f.service.guarded(first, Discard)).get
      recovery.recovering shouldBe true
      await(recovery.acquire()).isRight shouldBe true
      await(recovery.release())
      await(f.service.guarded(second, keep)).get.recovering shouldBe false
    } finally f.service.close()
  }

  it should "require a new guard after both first claim and an intervening recovery without edits" in {
    val f = new Fixture
    val peer = f.peer()
    val page = await(f.render()).toOption.get
    val freshAttach = await(f.service.guarded(page, keep)).get
    await(peer.claim(page, keep) { _ =>
      await(f.service.guarded(page, keep)) shouldBe None
      Future.unit
    }) shouldBe Right(())
    await(freshAttach.acquire()) shouldBe Left(Rejection.Stale)
    val prior = await(f.service.guarded(page, keep)).get
    prior.recovering shouldBe true
    await(peer.recover(page, keep)(_ => Future.unit)) shouldBe Right(())
    await(prior.acquire()) shouldBe Left(Rejection.Stale)
    StorageCounts.read(f.store.metrics) shouldBe StorageCounts(stale = 2)
    val next = await(f.service.guarded(page, keep)).get
    val manager = await(next.acquire()).toOption.get
    await(freshAttach.release())
    await(prior.release())
    await(manager.write(Id.TopLevel, Array[Byte](2)))
    await(next.release())
    await(peer.recover(page, Discard)(_.manager.read[Byte](Id.TopLevel))) shouldBe Right(Some(2.toByte))
    await(f.service.guarded(page, keep)) shouldBe None
    peer.close()
    f.service.close()
  }

  it should "recover the guarded root without exposing the old view's child bytes to a new component" in {
    val f = new Fixture
    val peer = f.peer()
    val child = Id("1_2")
    try {
      val page = await(f.render()).toOption.get
      val first = await(f.service.guarded(page, keep)).get
      val original = await(first.acquire()).toOption.get
      await(original.write(child, Array[Byte](2, 3, 4)))
      for (size <- List(limits.bytesPerPage, limits.bytesPerPage + 1)) {
        val error = intercept[InMemoryStateRepository.Rejected](await(original.write(child, new Array[Byte](size))))
        error.reason shouldBe Rejection.Capacity
      }
      StorageCounts.read(f.store.metrics) shouldBe StorageCounts(capacity = 2)
      await(original.write(Id.TopLevel, Array[Byte](5)))
      val before = await(original.snapshot)
      await(first.release())
      val next = await(peer.guarded(page, keep)).get
      val recovered = await(next.acquire()).toOption.get
      await(recovered.read[Byte](Id.TopLevel)) shouldBe Some(5.toByte)
      await(recovered.read[Byte](child)) shouldBe None
      await(recovered.snapshot)[Byte](child) shouldBe None
      before[Byte](child) shouldBe Some(2.toByte)
      // Reusing the whole child budget must work even at the node and byte limits.
      await(recovered.write(Id("1_3"), Array[Byte](6, 7, 8)))
      await(next.release())
    } finally {
      peer.close()
      f.service.close()
    }
  }

  it should "refuse an expired page before sweep and never switch to a replacement generation" in {
    val f = new Fixture
    val page = await(f.render()).toOption.get
    await(f.service.guarded(page.copy(store = StoreId(new UUID(0, 0))), keep)) shouldBe None
    val expired = await(f.service.guarded(page, keep)).get
    val stale = await(f.service.guarded(page, keep)).get
    f.now.set(fresh.value)
    await(f.service.guarded(page, keep)) shouldBe None
    await(expired.acquire()) shouldBe Left(Rejection.Stale)
    f.timer.fire()
    val next = await(f.render(2)).toOption.get
    await(f.service.guarded(page, keep)) shouldBe None
    await(stale.acquire()) shouldBe Left(Rejection.Stale)
    await(f.service.claim(next, keep)(_.manager.read[Byte](Id.TopLevel))) shouldBe Right(Some(2.toByte))
    val retained = await(f.service.guarded(next, keep)).get
    f.now.set(9)
    await(f.service.guarded(next, keep)) shouldBe None
    await(retained.acquire()) shouldBe Left(Rejection.Stale)
    f.service.close()
  }

  it should "bind a pending guard to the observed lease across replacement and host shutdown" in {
    val f = new Fixture
    val page = await(f.service.render(pageKey, Array[Byte](1), Millis(50))(Future.successful)).toOption.get
    val old = await(f.service.guarded(page, keep)).get
    f.now.set(10)
    await(f.service.guarded(page, keep)) shouldBe None
    f.timer.fire()
    await(f.service.active) shouldBe true
    await(old.acquire()) shouldBe Left(Rejection.Lost)
    val pending = await(f.service.guarded(page, keep)).get
    f.service.close()
    await(f.service.guarded(page, keep)) shouldBe None
    await(pending.acquire()) shouldBe Left(Rejection.Lost)
    val peer = f.peer()
    await(peer.claim(page, Discard)(_ => Future.unit)) shouldBe Right(())
    peer.close()
  }

  it should "fence the epoch if releasing a guarded owner fails" in {
    val f = new Fixture
    val page = await(f.render()).toOption.get
    val held = await(f.service.guarded(page, keep)).get
    val manager = await(held.acquire()).toOption.get
    val error = new IllegalStateException("clock failed")
    f.beforeSample = () => { f.beforeSample = () => (); throw error }
    intercept[IllegalStateException](await(held.release())) should be theSameInstanceAs error
    await(f.service.active) shouldBe false
    await(held.live) shouldBe false
    f.timer.fire()
    val next = await(f.service.guarded(page, Discard)).get
    next.recovering shouldBe true
    await(next.acquire()).isRight shouldBe true
    await(held.release())
    intercept[InMemoryStateRepository.Rejected](await(manager.write(Id.TopLevel, Array[Byte](2)))).reason shouldBe Rejection.Lost
    await(next.live) shouldBe true
    await(next.release())
    f.service.close()
  }

  "A page render" should "publish the reserved generation only after building the response" in {
    val f       = new Fixture
    val peer    = f.peer()
    val input   = Array[Byte](1)
    val started = Promise[PageRef]()
    val ready   = Promise[String]()
    val result  = f.service.render(pageKey, input, fresh) { ref =>
      started.success(ref)
      ready.future
    }
    val page = await(started.future)
    input(0) = 2
    result.isCompleted shouldBe false
    await(peer.claim(page, Discard)(_ => fail("premature claim"))) shouldBe Left(Rejection.NotFresh)
    await(peer.render(pageKey, input, fresh)(_ => fail("conflicting render"))) shouldBe Left(Rejection.Conflict)
    f.now.set(4)
    ready.success("response")
    await(result) shouldBe Right("response")
    f.now.set(7) // The fresh lifetime began at publication.
    f.timer.fire()
    await(peer.claim(page, Discard)(_.manager.read[Byte](Id.TopLevel))) shouldBe Right(Some(1.toByte))
    await(f.read(page)) shouldBe Left(Rejection.Missing)
    f.service.close()
    peer.close()
  }

  it should "count the stale check after a sweep once even when the finalizer aborts the same token" in {
    val f = new Fixture
    val result = f.service.renderLoaded[Array[Byte], Unit](pageKey, fresh) {
      f.now.set(limits.renderFor.value)
      f.timer.fire()
      Future.successful(Array[Byte](1))
    }((_, _) => fail("built a swept render"))
    await(result) shouldBe Left(Rejection.Stale)
    StorageCounts.read(f.store.metrics) shouldBe StorageCounts(expirations = 1, stale = 1)
    f.service.close()
  }

  it should "keep a later reservation when the old render publishes or aborts after a sweep" in {
    for (success <- List(true, false)) {
      val f       = new Fixture
      val prior   = Promise[PageRef]()
      val done    = Promise[Unit]()
      val request = f.service.render(pageKey, Array[Byte](1), fresh) { page =>
        prior.success(page)
        done.future
      }
      val old = await(prior.future)
      f.now.set(5)
      f.timer.fire()
      val current = Promise[PageRef]()
      val ready   = Promise[Unit]()
      val next    = f.service.render(pageKey, Array[Byte](2), fresh) { page =>
        current.success(page)
        ready.future
      }
      val page = await(current.future)
      page.generation should be > old.generation
      if (success) {
        done.success(())
        await(request) shouldBe Left(Rejection.Stale)
      } else {
        val error = new IllegalArgumentException("late failure")
        done.failure(error)
        await(request.failed) should be theSameInstanceAs error
      }
      StorageCounts.read(f.store.metrics) shouldBe StorageCounts(expirations = 1, stale = if (success) 1 else 0)
      ready.success(())
      await(next) shouldBe Right(())
      await(f.read(old)) shouldBe Left(Rejection.Stale)
      await(f.read(page)) shouldBe Right(Some(2.toByte))
      f.service.close()
    }
  }

  it should "release the key on codec and setup errors, excess bytes and expiry at the deadline" in {
    val f = new Fixture
    val error = new IllegalArgumentException("failed")
    val bad = f.service.render(pageKey, "state", fresh)(_ => Future.unit)(using (_: String) => throw error)
    await(bad.failed) should be theSameInstanceAs error
    await(f.service.render(pageKey, Array[Byte](1), fresh)(_ => throw error).failed) should be theSameInstanceAs error
    await(f.service.render(pageKey, Array.fill[Byte](5)(1), fresh)(_ => fail("oversized"))) shouldBe
      Left(Rejection.Capacity)
    await(f.service.render(pageKey, Array[Byte](1), fresh) { _ =>
      f.now.set(5)
      Future.unit
    }) shouldBe Left(Rejection.Expired)
    StorageCounts.read(f.store.metrics) shouldBe StorageCounts(capacity = 1)
    await(f.read(await(f.render()).toOption.get)) shouldBe Right(Some(1.toByte))
    f.service.close()
  }

  it should "publish or abort even if the reservation used the last receipt" in {
    for (publish <- List(true, false)) {
      val f     = new Fixture(limits.copy(operations = 2))
      val error = new IllegalArgumentException("render failed")
      val result = f.service.render(pageKey, Array[Byte](1), fresh) { _ =>
        if (publish) Future.unit else Future.failed(error)
      }
      if (publish) await(result) shouldBe Right(())
      else await(result.failed) should be theSameInstanceAs error
      f.now.set(if (publish) 4 else 5)
      val due = await(f.store.client[Future].expiredCandidates(4))
      if (publish) due.collect { case ExpiryCandidate.Fresh(page, 4L) => page.key } shouldBe List(pageKey)
      else due shouldBe empty
      await(f.store.sweep[Future](4)) shouldBe due.size
      StorageCounts.read(f.store.metrics) shouldBe StorageCounts(expirations = due.size)
      f.service.close()
    }
  }

  it should "preserve the render failure and retire the epoch if abort fails" in {
    val f = new Fixture
    val error = new IllegalArgumentException("render failed")
    val result = f.service.render(pageKey, Array[Byte](1), fresh) { _ =>
      f.reports.failing = true
      f.now.set(-1)
      Future.failed[Unit](error)
    }
    await(result.failed) should be theSameInstanceAs error
    f.reports.errors.size shouldBe 1
    f.now.set(5)
    await(f.service.active) shouldBe false
    f.timer.fire() // Register a replacement.
    f.timer.fire() // Sweep the abandoned reservation.
    await(f.read(await(f.render()).toOption.get)) shouldBe Right(Some(1.toByte))
    f.service.close()
  }

  it should "refuse late publication across replacement or shutdown and let a peer reuse the key" in {
    for (replace <- List(true, false)) {
      val f       = new Fixture
      val started = Promise[Unit]()
      val ready   = Promise[Unit]()
      f.now.set(9)
      val response = f.service.render(pageKey, Array[Byte](1), fresh) { _ =>
        started.success(())
        ready.future
      }
      await(started.future)
      if (replace) {
        f.now.set(10)
        f.timer.fire()
        await(f.service.active) shouldBe true
      } else f.service.close()
      ready.success(())
      await(response) shouldBe Left(Rejection.Lost)
      val other = f.peer()
      await(other.render(pageKey, Array[Byte](2), fresh)(_ => Future.unit)) shouldBe Right(())
      other.close()
      f.service.close()
    }
  }

  it should "skip loading if the service closes between reservation and its continuation" in {
    val f     = new Fixture
    val armed = new AtomicBoolean()
    var close: () => Unit = () => fail("not registered")
    val effect = Effect.future(Effect.FutureInstrumentation(continuation = Some(() =>
      if (armed.compareAndSet(true, false)) close()
    )))
    val peer = InMemoryPageStore.open[Future](f.store, settings, new Timer, reporter = f.reports)(using effect)
      .toOption.get
    close = () => peer.close()
    f.beforeSample = () => { f.beforeSample = () => (); armed.set(true) }
    val result = peer.renderLoaded[Array[Byte], Unit](pageKey, fresh)(fail("late loader")) {
      (_, _) => fail("late render")
    }
    await(result) shouldBe Left(Rejection.Lost)
    await(f.render()).isRight shouldBe true
    f.service.close()
  }

  it should "skip encoding when the loader finishes in a later epoch" in {
    val f = new Fixture
    val state = Promise[String]()
    val result = f.service.renderLoaded(pageKey, fresh)(state.future)((_, _) => fail("late render"))(
      using (_: String) => fail("late codec")
    )
    f.now.set(limits.leaseFor.value)
    f.timer.fire()
    state.success("old state")
    await(result) shouldBe Left(Rejection.Lost)
    await(f.render()).isRight shouldBe true
    f.service.close()
  }

  it should "finish a published render without going back to storage" in {
    val f = new Fixture
    val result = f.service.render(pageKey, Array[Byte](1), fresh) { page =>
      // Publication gets a good clock sample. Any cleanup transaction would fail.
      f.beforeSample = () => { f.beforeSample = () => f.now.set(-1L) }
      Future.successful(page)
    }
    val page = await(result).toOption.get
    f.beforeSample = () => ()
    f.reports.errors shouldBe empty
    await(f.service.active) shouldBe true
    await(f.read(page)) shouldBe Right(Some(1.toByte))
    f.service.close()
  }

  it should "check the epoch and reservation again after serialization before calling the renderer" in {
    for (stop <- List(true, false)) {
      val f = new Fixture
      val result = f.service.render(pageKey, "state", fresh)(_ => fail("stale render"))(using (_: String) => {
        if (stop) f.service.close() else f.now.set(5)
        Array[Byte](1)
      })
      await(result) shouldBe Left(if (stop) Rejection.Lost else Rejection.Expired)
      val peer = f.peer()
      await(peer.render(pageKey, Array[Byte](2), fresh)(_ => Future.unit)) shouldBe Right(())
      peer.close()
      f.service.close()
    }
  }

  "Lease retry" should "double the interval up to the number of whole ticks in a lifetime" in {
    def attempts(period: Long, lifetime: Long): List[Int] = {
      var state = LeaseRetryMachine.ready
      (1 to 21).filter { tick =>
        LeaseRetryMachine.tick(state) match {
          case Some(waiting) =>
            state = waiting
            false
          case None =>
            state = LeaseRetryMachine.failed(state, Millis(period), Millis(lifetime))
            true
        }
      }.toList
    }
    attempts(3, 17) shouldBe List(1, 2, 4, 8, 13, 18)
    attempts(6, 10) shouldBe (1 to 21).toList
    attempts(1, Long.MaxValue / 4) shouldBe List(1, 2, 4, 8, 16)
  }

  it should "reject a missing interval or one that leaves no time for renewal" in {
    def invalid(period: Millis, lifetime: Millis): Unit = {
      intercept[IllegalArgumentException] {
        LeaseRetryMachine.failed(LeaseRetryMachine.ready, period, lifetime)
      }
    }
    invalid(null, limits.leaseFor)
    invalid(settings.period, null)
    invalid(limits.leaseFor, limits.leaseFor)
    invalid(limits.leaseFor, settings.period)
  }

  "Lease replacement" should "keep the final receipt for restart when an expired service tries to render" in {
    val f = new Fixture(limits.copy(operations = 2))
    f.now.set(10)
    await(f.render()) shouldBe Left(Rejection.Lost)
    f.timer.fire()
    await(f.service.active) shouldBe true
    f.service.close()
  }

  it should "refuse work before a late tick and never revive old managers or finalizers" in {
    val f       = new Fixture
    val page    = await(f.render()).toOption.get
    val started = Promise[f.service.View]()
    val done    = Promise[Unit]()
    val first   = f.service.claim(page, keep) { view =>
      started.success(view)
      done.future
    }
    val old = await(started.future)
    await(old.manager.write(Id.TopLevel, Array[Byte](2)))
    f.now.set(10)
    await(old.live) shouldBe false
    await(f.service.active) shouldBe false
    f.service.isReady shouldBe false
    f.service.termination.isCompleted shouldBe false
    await(f.service.render(pageKey, Array[Byte](9), fresh)(_ => fail("late render"))) shouldBe Left(Rejection.Lost)
    await(f.read(page)) shouldBe Left(Rejection.Lost)
    await(f.service.recover(page, Discard)(_ => fail("late recovery"))) shouldBe Left(Rejection.Lost)
    f.timer.fire()
    f.reports.warnings.size shouldBe 1
    await(f.service.active) shouldBe true
    f.service.isReady shouldBe true
    f.service.termination.isCompleted shouldBe false
    await(f.read(page)) shouldBe Left(Rejection.NotFresh)
    await(f.service.recover(page, Discard) { next =>
      done.success(())
      await(first) shouldBe Right(())
      await(old.live) shouldBe false
      intercept[InMemoryStateRepository.Rejected] {
        await(old.manager.write(Id.TopLevel, Array[Byte](3)))
      }.reason shouldBe Rejection.Lost
      f.now.set(19)
      f.timer.fire()
      f.now.set(20)
      await(next.live) shouldBe true
      next.manager.read[Byte](Id.TopLevel)
    }) shouldBe Right(Some(2.toByte))
    await(f.read(await(f.render(4)).toOption.get)) shouldBe Right(Some(4.toByte))
    f.timer.installs shouldBe 1
    f.service.close()
    f.timer.cancellations shouldBe 1
  }

  it should "keep the instance id and back off by one, two, then at most three periods without traffic" in {
    val f = new Fixture
    val duplicate = new Timer
    f.open(duplicate) shouldBe Left(Rejection.AlreadyActive)
    duplicate.cancellations shouldBe 1
    f.now.set(10)
    val peer = f.open(new Timer).toOption.get
    f.timer.fire()
    await(f.service.active) shouldBe false
    await(f.render()) shouldBe Left(Rejection.Lost)
    await(peer.active) shouldBe true
    f.timer.fire()
    f.timer.fire()
    f.timer.fire()
    f.reports.warnings.count(_.contains("AlreadyActive")) shouldBe 3
    peer.close()
    f.timer.fire()
    f.timer.fire()
    await(f.service.active) shouldBe false
    f.timer.fire()
    await(f.service.active) shouldBe true
    f.now.set(20)
    val other = f.open(new Timer).toOption.get
    f.timer.fire()
    other.close()
    f.timer.fire() // The previous success reset the backoff.
    await(f.service.active) shouldBe true
    f.service.close()
  }

  it should "retry when receipt capacity returns and survive a failing clock and reporter" in {
    val f = new Fixture(limits.copy(operations = 1))
    f.now.set(10)
    f.timer.fire()
    f.reports.warnings.last should include("Capacity")
    f.now.set(20)
    f.timer.fire()
    await(f.service.active) shouldBe true
    f.reports.failing = true
    f.now.set(-1)
    f.timer.fire() // Maintenance and replacement both fail.
    f.reports.errors.size shouldBe 2
    StorageCounts.read(f.store.metrics) shouldBe StorageCounts(renewalsFailed = 2, capacity = 1)
    f.timer.fire() // A second registration throws. The interval increases to two ticks.
    f.reports.errors.size shouldBe 3
    f.now.set(40)
    f.timer.fire()
    await(f.service.active) shouldBe false
    f.timer.fire()
    await(f.service.active) shouldBe true
    f.service.close()
  }

  it should "permit only one registration and close a late result if shutdown wins" in {
    // Only one period fits, so backoff cannot skip the overlapping tick.
    val f = new Fixture(limits.copy(leaseFor = Millis(5)))
    f.now.set(5)
    val peer = f.open(new Timer).toOption.get
    f.timer.fire() // Retire the expired epoch, but the peer holds the stable id.
    peer.close()
    val entered = new CountDownLatch(1)
    val ready   = new CountDownLatch(1)
    val pool    = Executors.newSingleThreadExecutor()
    try {
      f.beforeSample = () => {
        f.beforeSample = () => ()
        entered.countDown()
        if (!ready.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("Registration stalled")
      }
      val pending = Future(f.timer.fire())(using ExecutionContext.fromExecutor(pool))
      entered.await(5, TimeUnit.SECONDS) shouldBe true
      f.timer.fire() // No second attempt and no wait on the store.
      await(f.render()) shouldBe Left(Rejection.Lost)
      f.service.close()
      ready.countDown()
      await(pending)
      f.reports.errors shouldBe empty
      f.timer.fire()
      await(f.service.active) shouldBe false
      await(f.render()) shouldBe Left(Rejection.Lost)
      f.timer.cancellations shouldBe 1
      f.open(new Timer).toOption.get.close()
    } finally {
      ready.countDown()
      pool.shutdown()
      pool.awaitTermination(5, TimeUnit.SECONDS) shouldBe true
    }
  }

  it should "let only the caller that stops renewal signal termination" in {
    val cancelling = Promise[Unit]()
    val finish = Promise[Unit]()
    val timer = new InMemoryLease.Timer {
      def every(period: Millis)(tick: () => Unit): () => Unit = () => {
        cancelling.success(())
        await(finish.future)
      }
    }
    val store = new InMemoryStateRepository(limits, () => 0L)
    val pages = InMemoryPageStore.open[Future](store, settings, timer, stable, new Reports).toOption.get
    val closing = Future(pages.close())(ExecutionContext.global)
    try {
      await(cancelling.future)
      pages.close()
      pages.isReady shouldBe false
      pages.termination.isCompleted shouldBe false
    } finally finish.success(())
    await(closing)
    await(pages.termination)
  }

  it should "signal each remaining listener after fencing even if cancellation and reporting fail" in {
    val stopped = new IllegalStateException("timer cancellation")
    val badView = new IllegalStateException("view shutdown")
    val timer = new InMemoryLease.Timer {
      def every(period: Millis)(tick: () => Unit): () => Unit = () => throw stopped
    }
    val worker = new spoonbill.internal.TimerTestSupport.Worker
    val reports = new Reports
    reports.failing = true
    val store = new InMemoryStateRepository(limits, () => 0L)
    val pages = InMemoryPageStore.open[Future](store, settings, timer, stable, reports, worker).toOption.get
    var signals = Vector.empty[Int]
    val retired = () => signals :+= 0
    pages.onShutdown(retired) shouldBe true
    pages.removeShutdownListener(retired)
    pages.onShutdown(() => throw badView) shouldBe true
    pages.onShutdown(() => signals :+= 1) shouldBe true
    pages.onShutdown(() => signals :+= 2) shouldBe true
    intercept[IllegalStateException](pages.close()) should be theSameInstanceAs stopped
    pages.close()
    await(pages.termination.failed) should be theSameInstanceAs stopped
    pages.onShutdown(retired) shouldBe false
    signals shouldBe empty
    // The same instance can restart before the first callback even begins.
    InMemoryPageStore.open[Future](store, settings, new Timer, stable, reports).toOption.get.close()
    worker.drain()
    signals.sorted shouldBe Vector(1, 2)
    reports.errors.map(_._2) shouldBe Vector(badView)
  }

  it should "never register again if shutdown wins during renewal" in {
    val f = new Fixture(limits.copy(operations = 2))
    f.beforeSample = () => { f.beforeSample = () => (); f.service.close() }
    f.timer.fire()
    f.service.close()
    f.timer.fire()
    f.timer.cancellations shouldBe 1
    f.reports.warnings shouldBe empty
    f.open(new Timer).toOption.get.close() // The final receipt was never spent.
  }

  it should "stay silent if an outstanding registration is refused after shutdown" in {
    val f = new Fixture
    f.now.set(10)
    val peer = f.open(new Timer).toOption.get
    f.timer.fire()
    val reported = f.reports.warnings
    f.beforeSample = () => { f.beforeSample = () => (); f.service.close() }
    f.timer.fire() // The peer still owns this instance id.
    f.reports.warnings shouldBe reported
    await(peer.active) shouldBe true
    peer.close()
  }
}
