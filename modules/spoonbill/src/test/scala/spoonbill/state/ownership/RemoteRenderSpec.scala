package spoonbill.state.ownership

import avocet.Id
import java.util.concurrent.{LinkedBlockingQueue, RejectedExecutionException, TimeUnit}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.concurrent.{Await, ExecutionContext, Future, Promise}
import scala.concurrent.duration.*
import spoonbill.Qsid
import spoonbill.effect.Effect
import spoonbill.internal.TimerTestSupport.Reports
import spoonbill.state.StateSerializer
import StorageProtocol.*
import StorageProtocol.Command.*
import StorageProtocol.Result.*

final class RemoteRenderSpec extends AnyFlatSpec with Matchers {
  private val pageKey = Qsid.of("device", "page").viewKey
  private val fresh = Millis(10)
  private def await[A](future: Future[A]): A = Await.result(future, 10.seconds)
  private given StateSerializer[Byte] = byte => Array(byte)
  private val limits = Limits(Millis(100), Millis(50), Millis(25), Millis(35), 2, 4, 2, 100, 4, 16)

  private class Worker {
    private val queue = new LinkedBlockingQueue[Runnable]()
    var refuse = false
    val executor = ExecutionContext.fromExecutor { task =>
      queue.add(task)
      if (refuse) throw new RejectedExecutionException()
    }
    def size: Int = queue.size()
    def take(): Runnable = Option(queue.poll(10, TimeUnit.SECONDS)).getOrElse(fail("Missing task"))
    def run(): Unit = take().run()
    def complete(): Unit = (1 to 4).foreach(_ => run())
  }

  // Separate the worker's completed answer from the caller resuming its effect.
  private def deliverOn(worker: Worker): Effect[Future] = new Effect[Future] {
    export Effect.futureEffect.{blocking, delay, fail, flatMap, fork, fromTry, map, never, promiseF, pure,
      recover, recoverF, run, runAsync, sequence, start, toFuture, uncancelable, unit}
    def promise[A](register: Effect.Promise[A] => Unit): Future[A] =
      Effect.futureEffect.promise[A](resume => register(answer => worker.executor.execute(() => resume(answer))))
  }

  private final class Interruption extends RuntimeException
      with StateRepository.CallFailure {
    def retryableBeforeSubmission: Boolean = true
  }

  private final class Fixture(start: Long = 0L) extends InMemoryLease.Timer {
    @volatile var time = 0L
    @volatile var storeTime = 0L
    var tick: () => Unit = () => fail("Missing tick")
    def every(period: Millis)(run: () => Unit): () => Unit = {
      tick = run
      () => tick = () => ()
    }
    val renew = new Worker
    val primary = new Worker
    val cleanup = new Worker
    val reports = new Reports
    val store = new InMemoryStateRepository(limits, () => storeTime, new StorageMetrics)
    val db = store.client[Future]
    class Repository extends RenderRepository {
      def limits = RemoteRenderSpec.this.limits
      var commands = Vector.empty[Command]
      var commits = Vector.empty[OperationId]
      var cancellations = Vector.empty[OperationId]
      var scans = Vector.empty[Int]
      def admit(command: Command) = {
        commands :+= command
        await(db.admit(command))
      }
      def commit(id: OperationId): Result = {
        commits :+= id
        await(db.commit(id))
      }
      def cancel(id: OperationId): Result = {
        cancellations :+= id
        await(db.cancel(id))
      }
      def resolve(id: OperationId): Result = await(db.resolve(id))
      def read(owner: Owner, revision: Option[Long]): ReadResult = await(db.read(owner, revision))
      def expiredCandidates(limit: Int): List[ExpiryCandidate] = {
        scans :+= limit
        await(db.expiredCandidates(limit))
      }
      def renderRejection(token: RenderToken, published: Boolean) = store.renderRejection(token, published)
    }
    val lease = RemoteLease.start(new Repository, RemoteLease.Settings(Millis(10), Millis(5)), this, renew.executor,
      nanoTime = () => start + time.millis.toNanos, metrics = new StorageMetrics)
    renew.run()
    val epoch = await(lease.registration)
    val in = new Repository
    val out = new Repository
    def open(
      render: Repository = in, retire: Repository = out, max: Int = 1, batch: Int = 2,
      effect: Effect[Future] = Effect.futureEffect
    ) = new RemoteRender[Future](lease, render, retire, primary.executor, cleanup.executor,
      RemoteRender.Settings(max, Millis(40), batch), reports)(using effect)

    def freshPage(name: String): PageRef = {
      val token = store.reserve(epoch, Qsid.of("device", name).viewKey).asInstanceOf[Reserved].render
      store.publish(token, Vector[Byte](1), fresh) shouldBe Published(token.page)
      token.page
    }
    def rendered(render: RemoteRender[Future]) =
      render.renderLoaded(pageKey, fresh)(Future.successful(1.toByte))((page, _) => Future.successful(page))
  }

  "A remote render" should "charge queue time, skip an expired worker and keep the original deadline across nanoTime wrap" in {
    val f = new Fixture(Long.MaxValue - 1)
    val render = f.open()
    val first = f.rendered(render)
    await(f.rendered(render)) shouldBe Left(Rejection.Capacity)
    f.time = 40
    f.lease.current shouldBe Some(f.epoch)
    await(first) shouldBe Left(Rejection.Expired)
    // The slot has closed, but the abandoned task still owns its queue permit.
    await(f.rendered(render)) shouldBe Left(Rejection.Capacity)
    f.primary.run()
    f.in.commands shouldBe empty
    f.lease.metrics.capacityRefusals shouldBe 2L
    val second = f.rendered(render)
    f.primary.complete()
    await(second).isRight shouldBe true
  }

  it should "honor an early finalizer and refuse the render without starting the loader" in {
    val f = new Fixture
    val early = new Effect[Future] {
      export Effect.futureEffect.{blocking, delay, fail, flatMap, fork, fromTry, map, never, promise, promiseF, pure,
        recover, recoverF, run, runAsync, sequence, start, toFuture, uncancelable, unit}
      override def guarantee[A](task: Future[A])(finish: => Future[Unit]): Future[A] = {
        await(finish)
        task
      }
    }
    val result = f.open(effect = early).renderLoaded[Byte, Unit](pageKey, fresh)(fail("late loader"))(
      (_, _) => fail("late builder"))
    await(result) shouldBe Left(Rejection.Cancelled)
    f.primary.run()
    f.in.commands shouldBe empty
  }

  it should "skip the loader if the render expires between the reservation answer and its delivery" in {
    val f = new Fixture
    val replies = new Worker
    val render = f.open(effect = deliverOn(replies))
    val result = render.renderLoaded[Byte, Unit](pageKey, fresh)(fail("late loader"))((_, _) => fail("late builder"))
    f.primary.run()
    val deliver = replies.take()
    f.time = 40
    f.lease.current shouldBe Some(f.epoch)
    deliver.run()
    await(result) shouldBe Left(Rejection.Expired)
    f.cleanup.run()
    f.freshPage("page").generation shouldBe 2L
  }

  it should "withhold a confirmed response if the lease stops before delivery" in {
    val f = new Fixture
    val replies = new Worker
    val result = f.rendered(f.open(effect = deliverOn(replies)))
    (1 to 3).foreach { _ => f.primary.run(); replies.run() }
    f.primary.run()
    val deliver = replies.take()
    f.in.resolve(f.in.commits.last) shouldBe a[Published]
    f.lease.close()
    deliver.run()
    await(result) shouldBe Left(Rejection.Lost)
    f.lease.metrics.staleOperations shouldBe 0L
    f.cleanup.size shouldBe 0
  }

  for (expire <- List(false, true)) {
    it should s"count a refused admission once before delivery (expired=$expire)" in {
      val f = new Fixture
      val replies = new Worker
      val full = new f.Repository {
        override def admit(command: Command) = {
          if (expire) {
            f.time = 40
            f.lease.current shouldBe Some(f.epoch)
          }
          Left(Rejection.Capacity)
        }
      }
      val result = f.rendered(f.open(full, effect = deliverOn(replies)))
      f.primary.run()
      f.lease.metrics.capacityRefusals shouldBe 1L
      replies.run()
      await(result) shouldBe Left(if (expire) Rejection.Expired else Rejection.Capacity)
      f.lease.metrics.capacityRefusals shouldBe 1L
    }

    it should s"count a stale reservation once even after its abort (expired=$expire)" in {
      val f = new Fixture
      val stale = new f.Repository {
        override def renderRejection(token: RenderToken, published: Boolean) = {
          f.storeTime = this.limits.renderFor.value
          await(f.store.sweep[Future](1)) shouldBe 1
          if (expire) {
            f.time = 40
            f.lease.current shouldBe Some(f.epoch)
          }
          super.renderRejection(token, published)
        }
      }
      val result = f.rendered(f.open(stale))
      f.primary.run()
      await(result) shouldBe Left(if (expire) Rejection.Expired else Rejection.Stale)
      f.lease.metrics.staleOperations shouldBe 1L
      f.cleanup.run()
      f.out.resolve(f.out.commits.head) shouldBe Rejected(Rejection.Stale)
      StorageCounts.read(f.lease.metrics) shouldBe StorageCounts(stale = 1)
    }
  }

  it should "count a paused loader against the active limit even with an empty worker queue" in {
    val f = new Fixture
    val render = f.open()
    val entered = Promise[Unit]()
    val loaded = Promise[Byte]()
    val first = render.renderLoaded(pageKey, fresh)({
      entered.success(())
      loaded.future
    })((page, _) => Future.successful(page))
    f.primary.run()
    await(entered.future)
    f.primary.size shouldBe 0
    val other = Qsid.of("device", "other").viewKey
    val second = render.renderLoaded[Byte, Unit](other, fresh)(fail("second loader"))((_, _) => fail("second builder"))
    f.primary.size shouldBe 0
    await(second) shouldBe Left(Rejection.Capacity)
    loaded.success(1.toByte)
    (1 to 3).foreach(_ => f.primary.run())
    await(first).isRight shouldBe true
  }

  it should "abort a held reservation on lease shutdown without waiting for the loader" in {
    val f = new Fixture
    val entered = Promise[Unit]()
    val loaded = Promise[Byte]()
    val result = f.open().renderLoaded[Byte, Unit](pageKey, fresh)({
      entered.success(())
      loaded.future
    })((_, _) => fail("late builder"))
    f.primary.run()
    await(entered.future)
    val token = f.in.resolve(f.in.commits.head).asInstanceOf[Reserved].render
    f.lease.close()
    f.cleanup.size shouldBe 1
    f.cleanup.run()
    f.out.commands shouldBe Vector(Abort(token))
    f.out.resolve(f.out.commits.head) shouldBe Released
    f.lease.metrics.staleOperations shouldBe 0L
    loaded.success(1.toByte)
    await(result) shouldBe Left(Rejection.Lost)
    f.lease.metrics.staleOperations shouldBe 1L // A new check after shutdown.
  }

  it should "copy encoded bytes before the builder reuses the array" in {
    val f = new Fixture
    val bytes = Array[Byte](1, 2)
    val result = f.open().renderLoaded(pageKey, fresh)(Future.successful(1.toByte)) { (page, _) =>
      bytes(0) = 9
      Future.successful(page)
    }(using _ => bytes)
    f.primary.complete()
    val page = await(result).toOption.get
    val owner = f.store.acquire(Claim(f.epoch, page, Retention.Discard)).asInstanceOf[Claimed].owner
    await(f.db.read(owner, None)) shouldBe ReadResult.Snapshot(1, Map(Id.TopLevel -> Vector[Byte](1, 2)))
  }

  it should "revoke a paused loader without blocking renewal or allowing a late codec" in {
    val f = new Fixture
    val render = f.open()
    val loaded = Promise[Byte]()
    val entered = Promise[Unit]()
    val first = render.renderLoaded[Byte, Unit](pageKey, fresh)({
      entered.success(())
      loaded.future
    })((_, _) => fail("late builder"))(using _ => fail("late codec"))
    f.primary.run()
    await(entered.future)
    f.time = 40
    f.tick()
    f.cleanup.run()
    f.renew.run()
    f.out.commands.head shouldBe a[Abort]
    val next = f.rendered(render)
    f.primary.complete()
    await(next).isRight shouldBe true
    loaded.success(1.toByte)
    await(first) shouldBe Left(Rejection.Expired)
    f.time = 100
    f.lease.current shouldBe Some(f.epoch)
  }

  it should "reject a historical reservation before invoking any application code" in {
    val f = new Fixture
    val held = new f.Repository {
      override def commit(id: OperationId): Result = {
        val answer = super.commit(id)
        f.storeTime = 50
        answer
      }
    }
    val result = f.open(held).renderLoaded[Byte, Unit](pageKey, fresh)(fail("late loader"))(
      (_, _) => fail("late builder"))
    f.primary.run()
    await(result) shouldBe Left(Rejection.Expired)
    f.cleanup.run()
    f.freshPage("page").generation shouldBe 2L
  }

  it should "skip a rejected publication task and recover a refused abort through the periodic sweep" in {
    val f = new Fixture
    val render = f.open()
    val first = render.renderLoaded(pageKey, fresh)(Future.successful(1.toByte)) { (page, _) =>
      f.primary.refuse = true
      f.cleanup.refuse = true
      Future.successful(page)
    }
    (1 to 3).foreach(_ => f.primary.run())
    await(first) shouldBe Left(Rejection.Capacity)
    f.primary.run()
    f.cleanup.run()
    f.in.commands shouldBe Vector(Reserve(f.epoch, pageKey))
    f.out.commands shouldBe empty
    f.lease.metrics.capacityRefusals shouldBe 2L
    f.storeTime = 50
    f.cleanup.refuse = false
    f.tick()
    f.cleanup.run()
    f.freshPage("page").generation shouldBe 2L
  }

  it should "recheck the store deadline after encoding and abort only the old token" in {
    val f = new Fixture
    val render = f.open()
    val first = render.renderLoaded[Byte, Unit](pageKey, fresh)(Future.successful(1.toByte))(
      (_, _) => fail("late builder"))(using value => { f.storeTime = 50; Array(value) })
    (1 to 3).foreach(_ => f.primary.run())
    await(first) shouldBe Left(Rejection.Expired)
    await(f.store.sweep[Future](1)) shouldBe 1
    val next = f.freshPage("page")
    f.cleanup.run()
    StorageCounts.read(f.lease.metrics) shouldBe StorageCounts()
    f.store.acquire(Claim(f.epoch, next, Retention.Discard)) shouldBe a[Claimed]
  }

  it should "abort on an oversized encoding, a synchronous builder failure or an effect failure" in {
    val f = new Fixture
    val render = f.open()
    val boom = new IllegalArgumentException("failed")
    val oversized = render.renderLoaded[Byte, Unit](pageKey, fresh)(Future.successful(1.toByte))(
      (_, _) => fail("oversized builder"))(using _ => Array.fill[Byte](17)(0))
    f.primary.run()
    f.primary.run()
    await(oversized) shouldBe Left(Rejection.Capacity)
    f.lease.metrics.capacityRefusals shouldBe 1L
    f.cleanup.run()
    val broken = render.renderLoaded[Byte, Unit](pageKey, fresh)(Future.successful(1.toByte))((_, _) => throw boom)
    (1 to 3).foreach(_ => f.primary.run())
    await(broken.failed) should be theSameInstanceAs boom
    f.cleanup.run()
    val failed = render.renderLoaded[Byte, Unit](pageKey, fresh)(Future.failed(boom))((_, _) => fail("late builder"))
    f.primary.run()
    await(failed.failed) should be theSameInstanceAs boom
    f.cleanup.run()
    f.out.commands.collect { case Abort(token) => token.page.generation } shouldBe Vector(1L, 2L, 3L)
  }

  it should "recheck local authority after admission and never submit a queued commit after shutdown" in {
    val f = new Fixture
    val closing = new f.Repository {
      override def admit(command: Command) = {
        val id = super.admit(command)
        f.lease.close()
        id
      }
    }
    val render = f.open(closing)
    val result = f.rendered(render)
    f.primary.run()
    await(result) shouldBe Left(Rejection.Lost)
    f.lease.metrics.staleOperations shouldBe 0L
    await(f.rendered(render)) shouldBe Left(Rejection.Lost)
    f.lease.metrics.staleOperations shouldBe 1L
    closing.commits shouldBe empty
    f.cleanup.size shouldBe 0
  }

  it should "keep a lost reserve reply tied to the same id and abort after both attempts fail" in {
    val f = new Fixture
    val error = new IllegalStateException("no reply")
    val lost = new f.Repository {
      override def commit(id: OperationId): Result = { super.commit(id); throw error }
    }
    val result = f.rendered(f.open(lost))
    f.primary.run()
    await(result.failed) should be theSameInstanceAs error
    f.cleanup.run()
    lost.commits shouldBe Vector.fill(2)(lost.commits.head)
    StorageCounts.read(f.lease.metrics) shouldBe StorageCounts(uncertain = 2)
    f.out.cancellations shouldBe Vector(lost.commits.head)
    f.out.commands shouldBe Vector(Abort(lost.resolve(lost.commits.head).asInstanceOf[Reserved].render))
    f.freshPage("page").generation shouldBe 2L
  }

  it should "skip the commit retry if the render expired while the first reply was lost" in {
    val f = new Fixture
    val lost = new f.Repository {
      override def commit(id: OperationId): Result = {
        super.commit(id)
        f.time = 40
        f.lease.current // Observe expiry before the first attempt reports its failure.
        throw new IllegalStateException("no reply")
      }
    }
    val result = f.rendered(f.open(lost))
    f.primary.run()
    await(result) shouldBe Left(Rejection.Expired)
    lost.commits.size shouldBe 1
    f.cleanup.run()
    f.out.cancellations shouldBe lost.commits
    f.freshPage("page").generation shouldBe 2L
  }

  it should "use the known token if settlement of an unanswered publication also fails" in {
    val f = new Fixture
    val late = new f.Repository {
      override def commit(id: OperationId): Result = {
        if (commands.last.isInstanceOf[Publish]) {
          f.time = 40
          f.lease.current shouldBe Some(f.epoch)
          f.cleanup.run()
          f.freshPage("page").generation shouldBe 2L
        }
        super.commit(id)
      }
    }
    var attempts = 0
    val broken = new f.Repository {
      override def cancel(id: OperationId): Result = {
        attempts += 1
        throw new IllegalStateException("unavailable")
      }
    }
    f.reports.failing = true
    val result = f.rendered(f.open(late, broken))
    f.primary.complete()
    await(result) shouldBe Left(Rejection.Expired)
    attempts shouldBe 2
    late.resolve(late.commits.last) shouldBe Rejected(Rejection.Stale)
    f.lease.metrics.staleOperations shouldBe 1L
    f.lease.current shouldBe Some(f.epoch)
  }

  for (phase <- List("reserve", "publish")) {
    it should s"count a $phase refused at lease expiry once even when shutdown cancels it" in {
      val f = new Fixture
      f.storeTime = 90
      val late = new f.Repository {
        override def commit(id: OperationId): Result = {
          if (phase == "reserve" || commands.last.isInstanceOf[Publish]) f.storeTime = 100
          super.commit(id)
        }
      }
      val result = f.rendered(f.open(late))
      if (phase == "reserve") f.primary.run() else f.primary.complete()
      await(result) shouldBe Left(Rejection.Lost)
      f.lease.current shouldBe None
      late.resolve(late.commits.last) shouldBe Rejected(Rejection.Lost)
      StorageCounts.read(f.lease.metrics) shouldBe StorageCounts(stale = 1)
      f.cleanup.run()
      f.out.cancellations shouldBe Vector(late.commits.last)
      StorageCounts.read(f.lease.metrics) shouldBe StorageCounts(stale = 1)
    }
  }

  it should "count each reservation refused by a full store on the same service" in {
    val f = new Fixture
    (1 to limits.unclaimed).foreach(i => f.freshPage(s"full-$i"))
    val render = f.open()
    for (expected <- List(1L, 2L)) {
      val result = f.rendered(render)
      f.primary.run()
      await(result) shouldBe Left(Rejection.Capacity)
      StorageCounts.read(f.lease.metrics) shouldBe StorageCounts(capacity = expected)
    }
    f.in.commits.distinct should have size 2
    f.lease.close()
  }

  for (cancelFirst <- List(false, true)) {
    it should s"count a full store once when the render deadline races its reply (cancel first=$cancelFirst)" in {
      val f = new Fixture
      (1 to limits.unclaimed).foreach(i => f.freshPage(s"full-$i"))
      val slow = new f.Repository {
        override def commit(id: OperationId): Result = {
          val receipt = super.commit(id)
          f.time = 40
          f.lease.current // Close the render before its worker sees the reply.
          if (cancelFirst) f.cleanup.run()
          receipt
        }
      }
      val result = f.rendered(f.open(slow))
      f.primary.run()
      await(result) shouldBe Left(Rejection.Expired)
      slow.resolve(slow.commits.head) shouldBe Rejected(Rejection.Capacity)
      StorageCounts.read(f.lease.metrics) shouldBe StorageCounts(capacity = 1)
      if (!cancelFirst) f.cleanup.run()
      f.out.cancellations shouldBe slow.commits
      StorageCounts.read(f.lease.metrics) shouldBe StorageCounts(capacity = 1)
      f.lease.close()
    }
  }

  for (fromCleanup <- List(false, true)) {
    it should s"honor lease loss after timeout even if only cancellation sees the receipt (cleanup=$fromCleanup)" in {
      val f = new Fixture
      f.storeTime = 90 // Admission stays valid until 115, past the lease deadline at 100.
      val delayed = new f.Repository {
        override def commit(id: OperationId): Result = {
          f.storeTime = 100
          val receipt = super.commit(id)
          f.time = 40
          f.lease.current shouldBe Some(f.epoch)
          if (fromCleanup) throw new IllegalStateException("reply lost")
          receipt
        }
      }
      val result = f.rendered(f.open(delayed))
      f.primary.run()
      delayed.resolve(delayed.commits.head) shouldBe Rejected(Rejection.Lost)
      await(result) shouldBe Left(Rejection.Expired)
      f.lease.current shouldBe (if (fromCleanup) Some(f.epoch) else None)
      f.cleanup.run()
      f.out.cancellations shouldBe delayed.commits
      f.lease.current shouldBe None
      StorageCounts.read(f.lease.metrics) shouldBe StorageCounts(stale = 1, uncertain = if (fromCleanup) 1 else 0)
    }
  }

  it should "retry a transient admission and read once without repeating the loader" in {
    val f = new Fixture
    var admissions = 0
    var reads = 0
    val transient = new f.Repository {
      override def admit(command: Command) = {
        admissions += 1
        val id = super.admit(command)
        if (admissions == 1) throw new Interruption
        id
      }
      override def renderRejection(token: RenderToken, published: Boolean) = {
        reads += 1
        if (reads == 2) throw new Interruption
        super.renderRejection(token, published)
      }
    }
    val loaded = Promise[Unit]()
    val result = f.open(transient).renderLoaded(pageKey, fresh)({
      loaded.success(())
      Future.successful(1.toByte)
    })((page, _) => Future.successful(page))
    f.primary.complete()
    await(result).isRight shouldBe true
    admissions shouldBe 3
    transient.commits.size shouldBe 2
    reads shouldBe 5
    transient.resolve(OperationId(f.epoch.store, f.epoch.epoch + 1)) shouldBe Pending
  }

  "Periodic cleanup" should "sweep one bounded batch per tick without running a rejected or overlapping sweep" in {
    val f = new Fixture
    f.open(batch = 1)
    f.freshPage("a")
    f.freshPage("b")
    f.storeTime = 10
    f.cleanup.refuse = true
    f.tick()
    f.lease.metrics.capacityRefusals shouldBe 1L
    f.cleanup.refuse = false
    f.tick()
    f.tick()
    f.cleanup.size shouldBe 2
    f.cleanup.run()
    f.out.scans shouldBe empty
    f.cleanup.run()
    f.out.scans shouldBe Vector(1)
    f.lease.metrics.expirations shouldBe 1L
    await(f.db.expiredCandidates(2)).size shouldBe 1
    f.tick()
    f.cleanup.run()
    f.lease.metrics.expirations shouldBe 2L
    await(f.db.expiredCandidates(2)) shouldBe empty
  }

  it should "credit only the host that expired the listed rows first" in {
    val f = new Fixture
    val raced = new f.Repository {
      override def expiredCandidates(limit: Int): List[ExpiryCandidate] = {
        val hints = super.expiredCandidates(limit)
        await(f.store.sweep[Future](limit))
        hints
      }
    }
    f.open(retire = raced)
    f.freshPage("a")
    f.freshPage("b")
    f.storeTime = fresh.value
    f.tick()
    f.cleanup.run()
    raced.commits.map(raced.resolve) shouldBe Vector.fill(2)(Rejected(Rejection.Stale))
    StorageCounts.read(f.store.metrics) shouldBe StorageCounts(expirations = 2)
    StorageCounts.read(f.lease.metrics) shouldBe StorageCounts()
  }

  for ((failure, answer, expected) <- List(
    ("refused admission", None, StorageCounts(capacity = 1)),
    ("refused commit", Some(Rejected(Rejection.Capacity)), StorageCounts(capacity = 1)),
    ("pending commit", Some(Pending), StorageCounts(uncertain = 1)),
    ("unknown commit", Some(Unknown), StorageCounts(uncertain = 1))
  )) {
    it should s"count a cleanup failure without reporting expiry ($failure)" in {
      val f = new Fixture
      val failing = new f.Repository {
        override def admit(command: Command) =
          if (answer.isEmpty) Left(Rejection.Capacity) else super.admit(command)
        override def commit(id: OperationId): Result = answer.get
      }
      f.open(retire = failing)
      f.freshPage("a")
      f.storeTime = fresh.value
      f.tick()
      f.cleanup.run()
      await(f.db.expiredCandidates(1)).size shouldBe 1
      StorageCounts.read(f.lease.metrics) shouldBe expected
    }
  }

  it should "skip a tick during a running sweep and allow the next tick after completion" in {
    val f = new Fixture
    val duringScan = new f.Repository {
      override def expiredCandidates(limit: Int): List[ExpiryCandidate] = {
        // The worker has taken the task and freed the queue permit.
        f.tick()
        super.expiredCandidates(limit)
      }
    }
    f.open(retire = duringScan)
    f.tick()
    f.cleanup.run()
    f.cleanup.size shouldBe 0
    f.tick()
    f.cleanup.run()
    f.cleanup.size shouldBe 0
    duringScan.scans shouldBe Vector(2, 2)
  }

  it should "stop taking expiry hints when the first cleanup closes the epoch" in {
    val f = new Fixture
    val closing = new f.Repository {
      override def commit(id: OperationId): Result = {
        val answer = super.commit(id)
        f.lease.close()
        answer
      }
    }
    f.open(retire = closing)
    f.freshPage("a")
    f.freshPage("b")
    f.storeTime = 10
    f.tick()
    f.cleanup.run()
    closing.commands.size shouldBe 1
    await(f.db.expiredCandidates(2)).size shouldBe 1
  }

  it should "leave a sweep admission pending when shutdown wins before its commit" in {
    val f = new Fixture
    val closing = new f.Repository {
      override def admit(command: Command) = {
        val admitted = super.admit(command)
        f.lease.close()
        admitted
      }
    }
    f.open(retire = closing)
    f.freshPage("a")
    f.storeTime = 10
    f.tick()
    f.cleanup.run()
    closing.commands.size shouldBe 1
    closing.commits shouldBe empty
    await(f.db.expiredCandidates(1)).size shouldBe 1
  }

  it should "never clean up another namespace with the same limits" in {
    val f = new Fixture
    val peer = new Fixture
    peer.freshPage("page")
    peer.storeTime = 10
    new RemoteRender[Future](f.lease, f.in, peer.out, f.primary.executor, f.cleanup.executor,
      RemoteRender.Settings(1, Millis(40), 1), f.reports)
    f.tick()
    f.cleanup.run()
    f.lease.current shouldBe None
    peer.out.commands shouldBe empty
    await(peer.db.expiredCandidates(1)).size shouldBe 1
  }

  "Supervisor installation" should "share a lease with view ownership but keep the workers independent" in {
    val f = new Fixture
    val renders = f.open()
    def ownership(acquire: Worker, release: Worker) =
      new RemoteOwnership[Future](f.lease, f.db, f.in, f.out, acquire.executor, release.executor,
        RemoteOwnership.Settings(1, 1, Millis(40), Millis(40)))
    intercept[IllegalArgumentException](ownership(f.primary, new Worker))
    intercept[IllegalArgumentException](ownership(new Worker, f.renew))
    intercept[IllegalArgumentException](f.open())
    val acquire = new Worker
    val release = new Worker
    val views = ownership(acquire, release)
    val result = f.rendered(renders)
    f.primary.complete()
    val page = await(result).toOption.get
    val attached = views.claim(page, Retention.Discard)(v => v.cell.attachedManager.read[Byte](avocet.Id.TopLevel)(
      using _.headOption))
    acquire.run()
    await(attached) shouldBe Right(Some(1.toByte))
    release.run()
    f.lease.current shouldBe Some(f.epoch)
  }
}
