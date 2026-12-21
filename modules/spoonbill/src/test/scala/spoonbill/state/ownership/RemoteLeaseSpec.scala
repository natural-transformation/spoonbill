package spoonbill.state.ownership

import avocet.Id
import java.util.UUID
import java.util.concurrent.{CountDownLatch, Executors, RejectedExecutionException, TimeUnit}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.collection.mutable.Queue
import scala.concurrent.{Await, ExecutionContext, Future, Promise}
import scala.concurrent.duration.*
import spoonbill.Qsid
import spoonbill.state.StateDeserializer
import StorageProtocol.*
import StorageProtocol.Command.*
import StorageProtocol.Result.*

class RemoteLeaseSpec extends AnyFlatSpec with Matchers {
  private val settings = RemoteLease.Settings(Millis(30), Millis(10))
  private val stable = InstanceId(new UUID(0, 1))
  private given StateDeserializer[Byte] = _.headOption

  private def await[A](future: Future[A]): A = Await.result(future, 5.seconds)
  private def refused(future: Future[?], reason: Rejection = Rejection.Lost): Unit =
    intercept[StateRepository.Rejected](await(future)).reason shouldBe reason

  private final class CallError(val retryableBeforeSubmission: Boolean, override val invalidatesLease: Boolean = false)
      extends RuntimeException with StateRepository.CallFailure

  // Keep the worker queue, delivery, store time and local time independent.
  private class Fixture extends StateRepository[[A] =>> A] with InMemoryLease.Timer {
    val limits = Limits(Millis(100), Millis(5), Millis(10), Millis(20), 2, 2, 2, 32, 3, 5)
    var now = 0L
    var storeTime = 0L
    val db = new InMemoryStateRepository(limits, () => storeTime).client[Future]
    val tasks = Queue.empty[Runnable]
    val worker = ExecutionContext.fromExecutor(task => tasks.enqueue(task))
    var fire: () => Unit = () => fail("Timer not installed")
    var cancellations = 0
    var admissions = List.empty[Command]
    var commits = List.empty[OperationId]

    def every(period: Millis)(tick: () => Unit): () => Unit = {
      period shouldBe settings.period
      fire = tick
      fire()
      () => cancellations += 1
    }
    def sample(): Long = now.millis.toNanos
    def start(instance: InstanceId = stable): RemoteLease =
      RemoteLease.start(this, settings, this, worker, instance, () => sample(), new StorageMetrics)
    def run(): Unit = tasks.dequeue().run()
    def open(): RemoteLease = {
      val handle = start()
      run()
      handle.current shouldBe Some(await(handle.registration))
      handle
    }

    def admit(command: Command): Either[Rejection, OperationId] = {
      admissions = admissions :+ command
      await(db.admit(command))
    }
    def commit(id: OperationId): Result = {
      commits = commits :+ id
      await(db.commit(id))
    }
    def resolve(id: OperationId): Result = await(db.resolve(id))
    def cancel(id: OperationId): Result = await(db.cancel(id))
    def read(owner: Owner, revision: Option[Long]): ReadResult = await(db.read(owner, revision))
    def expiredCandidates(limit: Int): List[ExpiryCandidate] = await(db.expiredCandidates(limit))

    def claim(lease: Lease, name: String = "page"): Claimed = {
      def send(command: Command) = await(db.commit(await(db.admit(command)).toOption.get))
      val token = send(Reserve(lease, Qsid.of("device", name).viewKey)).asInstanceOf[Reserved].render
      send(Publish(token, Vector[Byte](1), Millis(5))) shouldBe Published(token.page)
      send(Claim(lease, token.page, Retention.Discard)).asInstanceOf[Claimed]
    }
  }

  "Remote registration" should "validate the period and margin before installing the timer" in {
    val f = new Fixture
    settings.copy(period = Millis(44)).budget(f.limits.leaseFor) shouldBe 90.millis.toNanos
    for (period <- List(45L, 46L, 90L, 100L)) {
      intercept[IllegalArgumentException] {
        RemoteLease.start(f, settings.copy(period = Millis(period)), f, f.worker)
      }
    }
    intercept[IllegalArgumentException](settings.budget(Millis(Long.MaxValue / 4)))
    f.tasks shouldBe empty
    f.cancellations shouldBe 0
  }

  it should "charge queue time, refuse a late admission and cancel the timer once" in {
    for (delayed <- List(false, true)) {
      val f = new Fixture {
        override def admit(command: Command) = {
          val result = super.admit(command)
          now = 90
          result
        }
      }
      val h = f.start()
      h.current shouldBe None
      f.fire()
      f.tasks.size shouldBe 1
      if (delayed) f.now = 90
      f.run()
      refused(h.registration)
      refused(h.termination)
      f.admissions.size shouldBe (if (delayed) 0 else 1)
      f.commits shouldBe empty
      h.close()
      f.fire()
      f.tasks shouldBe empty
      f.cancellations shouldBe 1
    }
  }

  it should "resolve both lost replies under their original ids without restarting either budget" in {
    val f = new Fixture {
      override def commit(id: OperationId): Result = {
        val replay = commits.contains(id)
        val answer = super.commit(id)
        if (!replay) {
          now += 10
          throw new IllegalStateException("lost reply")
        }
        answer
      }
    }
    val h = f.open()
    val lease = await(h.registration)
    f.now = 30
    f.fire()
    f.fire()
    f.tasks.size shouldBe 1
    f.run()
    f.admissions shouldBe List(Register(stable), Renew(lease))
    val ids = f.commits.distinct
    ids.size shouldBe 2
    f.commits shouldBe ids.flatMap(id => List(id, id))
    h.metrics.uncertainOutcomes shouldBe 2L
    h.metrics.renewalFailures shouldBe 0L
    f.now = 119
    h.current shouldBe Some(lease)
    f.now = 120
    h.current shouldBe None
    refused(h.termination)
  }

  it should "separate a locally closed epoch from a fresh restart and a later named replacement" in {
    val f = new Fixture
    val first = f.open()
    first.close()
    await(first.termination)
    val conflict = f.start()
    f.run()
    refused(conflict.registration, Rejection.AlreadyActive)
    val fresh = f.start(InstanceId(new UUID(0, 2)))
    f.run()
    await(fresh.registration).instance should not be stable
    fresh.close()
    f.storeTime = 100
    val next = f.open()
    await(next.registration) should not be await(first.registration)
    first.current shouldBe None
    next.close()
  }

  it should "stop without waiting for a blocked registration and ignore its late success" in {
    val entered = new CountDownLatch(1)
    val resume = new CountDownLatch(1)
    val f = new Fixture {
      override def commit(id: OperationId): Result = {
        val result = super.commit(id)
        entered.countDown()
        require(resume.await(15, TimeUnit.SECONDS))
        result
      }
    }
    val worker = ExecutionContext.fromExecutorService(Executors.newSingleThreadExecutor())
    val h = f.start()
    try {
      val blocked = Future(f.run())(worker)
      entered.await(5, TimeUnit.SECONDS) shouldBe true
      h.close()
      await(h.termination)
      refused(h.registration)
      resume.countDown()
      await(blocked)
      h.current shouldBe None
      f.fire()
      f.tasks shouldBe empty
    } finally {
      resume.countDown()
      worker.shutdownNow()
    }
  }

  it should "preserve a worker refusal through timer cleanup failure" in {
    val failure = new RejectedExecutionException("full")
    val cleanup = new IllegalStateException("cleanup")
    val f = new Fixture {
      override def every(period: Millis)(tick: () => Unit) = () => throw cleanup
    }
    val h = RemoteLease.start(f, settings, f, ExecutionContext.fromExecutor(_ => throw failure))
    intercept[RejectedExecutionException](await(h.registration)) shouldBe failure
    intercept[RejectedExecutionException](await(h.termination)).getSuppressed.toList shouldBe List(cleanup)
    f.admissions shouldBe empty
  }

  "Remote renewal" should "check the previous budget on a successful reply even without a timer tick" in {
    val f = new Fixture {
      override def commit(id: OperationId): Result = {
        val result = super.commit(id)
        if (result == Renewed) now = 90
        result
      }
    }
    val h = f.open()
    f.now = 30
    f.fire()
    f.run()
    refused(h.termination)
    h.current shouldBe None
    f.fire()
    f.tasks shouldBe empty
  }

  it should "keep the old grant on failed admissions and retry immediately only for transient failures" in {
    for (transient <- List(false, true)) {
      val attempts = Queue.empty[Command]
      val f = new Fixture {
        override def admit(command: Command) = {
          attempts.enqueue(command)
          if (now == 30) throw new CallError(transient)
          super.admit(command)
        }
      }
      val h = f.open()
      val lease = await(h.registration)
      f.now = 30
      f.fire()
      f.run()
      attempts.toList shouldBe (Register(stable) :: List.fill(if (transient) 2 else 1)(Renew(lease)))
      h.metrics.renewalFailures shouldBe 1L
      h.current shouldBe Some(lease)
      f.now = 60
      f.fire()
      f.run()
      f.now = 90
      h.current shouldBe Some(lease)
      f.now = 150
      h.current shouldBe None
      val expired = intercept[StateRepository.Rejected](await(h.termination))
      h.metrics.renewalFailures shouldBe 2L
      expired.reason shouldBe Rejection.Lost
      expired.getCause shouldBe null
      expired.getSuppressed shouldBe empty
    }
  }

  it should "preserve both lost commit replies at expiry without extending the local deadline" in {
    val first = new IllegalStateException("first reply lost")
    val last = new IllegalStateException("second reply lost")
    val f = new Fixture {
      override def commit(id: OperationId): Result = {
        val result = super.commit(id)
        if (result == Renewed) throw (if (commits.size == 2) first else last)
        result
      }
    }
    val h = f.open()
    val lease = await(h.registration)
    f.now = 30
    f.fire()
    f.run()
    f.commits.size shouldBe 3
    f.commits(1) shouldBe f.commits(2)
    h.current shouldBe Some(lease)
    f.now = 90
    f.fire()
    val expired = intercept[StateRepository.Rejected](await(h.termination))
    expired.reason shouldBe Rejection.Lost
    expired.getCause shouldBe last
    expired.getSuppressed.toList shouldBe List(first)
    h.current shouldBe None
  }

  it should "report expiry when the failed call crosses the deadline and bound the failure history" in {
    val failures = List.fill(3)(new CallError(false))
    val f = new Fixture {
      override def admit(command: Command) = {
        if (now == 30) throw failures.head
        super.admit(command)
      }
      override def commit(id: OperationId): Result = {
        val result = super.commit(id)
        if (result == Renewed) {
          if (commits.size == 2) throw failures(1)
          now = 90
          throw failures.last
        }
        result
      }
    }
    val h = f.open()
    for (time <- List(30L, 60L)) {
      f.now = time
      f.fire()
      f.run()
    }
    val expired = intercept[StateRepository.Rejected](await(h.termination))
    expired.reason shouldBe Rejection.Lost
    expired.getCause shouldBe failures.last
    expired.getSuppressed.toList shouldBe List(failures(1))
  }

  it should "recover from a refused renewal dispatch on the next tick" in {
    val f = new Fixture
    val worker = ExecutionContext.fromExecutor { task =>
      if (f.now == 30) throw new RejectedExecutionException("full")
      f.worker.execute(task)
    }
    val h = RemoteLease.start(f, settings, f, worker, stable, () => f.sample(), new StorageMetrics)
    f.run()
    val lease = await(h.registration)
    f.now = 30
    f.fire()
    f.tasks shouldBe empty
    h.metrics.capacityRefusals shouldBe 1L
    h.metrics.renewalFailures shouldBe 1L
    h.current shouldBe Some(lease)
    f.now = 60
    f.fire()
    f.run()
    f.admissions shouldBe List(Register(stable), Renew(lease))
    f.now = 90
    h.current shouldBe Some(lease)
    h.close()
    await(h.termination)
  }

  for (phase <- List("admission", "commit")) {
    it should s"count a capacity refusal at renewal $phase without retiring the previous grant" in {
      val f = new Fixture {
        override def admit(command: Command) =
          if (now > 0 && phase == "admission") Left(Rejection.Capacity) else super.admit(command)
        override def commit(id: OperationId): Result =
          if (now > 0) Rejected(Rejection.Capacity) else super.commit(id)
      }
      val h = f.open()
      f.now = 30
      f.fire()
      f.run()
      h.current shouldBe Some(await(h.registration))
      StorageCounts.read(h.metrics) shouldBe StorageCounts(renewalsFailed = 1, capacity = 1)
      h.close()
    }
  }

  it should "count a broken executor separately from a full renewal queue" in {
    val f = new Fixture
    val failure = new IllegalStateException("worker stopped")
    val worker = ExecutionContext.fromExecutor { task =>
      if (f.now > 0) throw failure
      f.worker.execute(task)
    }
    val h = RemoteLease.start(f, settings, f, worker, stable, () => f.sample(), new StorageMetrics)
    f.run()
    f.now = 30
    f.fire()
    await(h.termination.failed) shouldBe failure
    StorageCounts.read(h.metrics) shouldBe StorageCounts(renewalsFailed = 1)
  }

  it should "count an interrupted renewal and restore the worker interrupt" in {
    val f = new Fixture {
      override def admit(command: Command) =
        if (now > 0) throw new InterruptedException() else super.admit(command)
    }
    val h = f.open()
    f.now = 30
    f.fire()
    val worker = ExecutionContext.fromExecutorService(Executors.newSingleThreadExecutor())
    try {
      await(Future { f.run(); Thread.interrupted() }(worker)) shouldBe true
      h.current shouldBe None
      StorageCounts.read(h.metrics) shouldBe StorageCounts(renewalsFailed = 1)
    } finally worker.shutdownNow()
  }

  it should "stop immediately when the backend invalidates its clock or namespace" in {
    val failure = new CallError(false, invalidatesLease = true)
    val f = new Fixture {
      override def admit(command: Command) =
        if (now > 0) throw failure else super.admit(command)
    }
    val h = f.open()
    f.now = 30
    f.fire()
    f.run()
    intercept[CallError](await(h.termination)) shouldBe failure
    h.current shouldBe None
    h.metrics.renewalFailures shouldBe 1L
  }

  it should "stop on a failed clock or reentrant close without dispatching a renewal" in {
    for (close <- List(false, true)) {
      var hook: () => Unit = () => ()
      val f = new Fixture {
        override def sample(): Long = { hook(); super.sample() }
      }
      val h = f.open()
      val failure = new IllegalStateException("clock")
      hook = () => if (close) h.close() else throw failure
      f.fire()
      h.current shouldBe None
      f.tasks shouldBe empty
      if (close) await(h.termination) else intercept[IllegalStateException](await(h.termination)) shouldBe failure
      f.cancellations shouldBe 1
    }
  }

  it should "expire while a renewal reply is blocked and refuse to replay it after the deadline" in {
    val entered = new CountDownLatch(1)
    val resume = new CountDownLatch(1)
    val f = new Fixture {
      override def commit(id: OperationId): Result = {
        val result = super.commit(id)
        if (result == Renewed) {
          entered.countDown()
          require(resume.await(15, TimeUnit.SECONDS))
          throw new IllegalStateException("lost renewal")
        }
        result
      }
    }
    val h = f.open()
    val worker = ExecutionContext.fromExecutorService(Executors.newSingleThreadExecutor())
    try {
      f.now = 30
      f.fire()
      val blocked = Future(f.run())(worker)
      entered.await(5, TimeUnit.SECONDS) shouldBe true
      f.now = 60
      f.fire()
      f.tasks shouldBe empty
      f.now = 90
      f.fire()
      refused(h.termination)
      resume.countDown()
      await(blocked)
      h.current shouldBe None
      f.commits.size shouldBe 2
      f.cancellations shouldBe 1
    } finally {
      resume.countDown()
      worker.shutdownNow()
    }
  }

  "Supervised managers" should "fence every cell and its queue on a missed tick, even if the store still allows access" in {
    val f = new Fixture
    val h = f.open()
    val lease = await(h.registration)
    val claim = f.claim(lease)
    val other = f.claim(lease, "other")
    val entered = Promise[OperationId]()
    val reply = Promise[Result]()
    val delayed = new StateRepository[Future] {
      export f.db.{admit, cancel, expiredCandidates, limits, read, resolve}
      def commit(id: OperationId): Future[Result] = {
        entered.success(id)
        reply.future
      }
    }
    val first = new RemoteStateManager[Future](delayed, claim, 1, Some(h))
    val second = new RemoteStateManager[Future](f.db, other, 1, Some(h))
    val snapshot = await(second.manager.snapshot)
    val edit = first.manager.delete(Id.TopLevel)
    val id = await(entered.future)
    val queued = first.attachedManager.delete(Id.TopLevel)
    queued.isCompleted shouldBe false
    f.now = 90
    refused(second.attachedManager.snapshot)
    refused(queued)
    refused(second.manager.delete(Id.TopLevel))
    reply.success(await(f.db.commit(id)))
    refused(edit)
    f.read(claim.owner, Some(2)) shouldBe ReadResult.Unchanged(2)
    snapshot[Byte](Id.TopLevel) shouldBe Some(1.toByte)
    f.cancellations shouldBe 1
  }

  it should "refuse projection access when the cell retired after the marker read" in {
    val f = new Fixture
    val h = f.open()
    val claim = f.claim(await(h.registration))
    val cell = new RemoteStateManager[Future](f.db, claim, 1, Some(h))
    await(cell.manager.snapshot)
    cell.retire()
    intercept[StateRepository.Rejected](h.whileTracked(cell)(fail("access after release"))).reason shouldBe Rejection.Lost
    StorageCounts.read(h.metrics) shouldBe StorageCounts(stale = 1)
    h.close()
  }

  it should "check the epoch again after a codec and before admitting its edit" in {
    val f = new Fixture
    val h = f.open()
    val claim = f.claim(await(h.registration))
    val cell = new RemoteStateManager[Future](f.db, claim, 1, Some(h))
    refused(cell.manager.write(Id.TopLevel, "slow")(using _ => { f.now = 90; Array[Byte](2) }))
    f.read(claim.owner, Some(1)) shouldBe ReadResult.Unchanged(1)
  }

  it should "refuse another live epoch's cell and check the budget before returning decoded state" in {
    val f = new Fixture
    val h = f.open()
    val other = f.start(InstanceId(new UUID(0, 3)))
    f.run()
    val claim = f.claim(await(h.registration))
    val wrong = new RemoteStateManager[Future](f.db, claim, 1, Some(other))
    refused(wrong.manager.snapshot)
    val cell = new RemoteStateManager[Future](f.db, claim, 1, Some(h))
    refused(cell.attachedManager.read[Byte](Id.TopLevel)(using bytes => { f.now = 90; bytes.headOption }))
    refused(h.termination)
    other.close()
  }
}
