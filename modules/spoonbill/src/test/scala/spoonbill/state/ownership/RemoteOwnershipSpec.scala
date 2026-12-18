package spoonbill.state.ownership

import avocet.Id
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.{LinkedBlockingQueue, RejectedExecutionException, TimeUnit, TimeoutException}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.concurrent.{Await, ExecutionContext, Future, Promise}
import scala.concurrent.duration.*
import spoonbill.Qsid
import spoonbill.effect.Effect
import StorageProtocol.*
import StorageProtocol.Command.*
import StorageProtocol.Result.*
import StorageProtocol.Retention.*

final class RemoteOwnershipSpec extends AnyFlatSpec with Matchers {
  private val keep: Retention.KeepFor = KeepFor(Millis(50))
  private type View = RemoteOwnership.View[Future]
  private def await[A](future: Future[A]): A = Await.result(future, 5.seconds)
  private def lost(future: Future[?]): Unit =
    intercept[StateRepository.Rejected](await(future)).reason shouldBe Rejection.Lost

  private final class CallError(override val invalidatesLease: Boolean = false)
      extends RuntimeException with StateRepository.CallFailure {
    def retryableBeforeSubmission: Boolean = true
  }

  private final class Worker {
    private val pending = new LinkedBlockingQueue[Runnable]()
    var refuse = false
    var beforeRefusal: () => Unit = () => ()
    val executor = ExecutionContext.fromExecutor { task =>
      pending.add(task)
      // A refused dispatch cannot get a second life from a delayed runnable.
      if (refuse) {
        beforeRefusal()
        throw new RejectedExecutionException()
      }
    }
    def size: Int = pending.size()
    def take(): Runnable = Option(pending.poll(5, TimeUnit.SECONDS)).getOrElse(fail("No worker task"))
    def run(): Unit = take().run()
  }

  private final class Fixture(max: Int = 2, start: Long = 0L) extends InMemoryLease.Timer {
    val limits = Limits(Millis(100), Millis(50), Millis(40), Millis(50), 1, 4, 4, 64, 4, 16)
    var storeTime = 0L
    val db = new InMemoryStateRepository(limits, () => storeTime)
    val client = db.client[Future]
    val renew = new Worker
    val acquire = new Worker
    val release = new Worker
    @volatile var now = 0L
    var tick: () => Unit = () => fail("Missing tick")
    def every(period: Millis)(run: () => Unit): () => Unit = {
      tick = run
      () => tick = () => ()
    }

    class Repository extends StateRepository[[A] =>> A] {
      def limits = Fixture.this.limits
      var commands = Vector.empty[Command]
      var commits = Vector.empty[OperationId]
      def admit(command: Command) = {
        commands :+= command
        await(client.admit(command))
      }
      def commit(id: OperationId): Result = {
        commits :+= id
        await(client.commit(id))
      }
      def cancel(id: OperationId) = await(client.cancel(id))
      def resolve(id: OperationId) = await(client.resolve(id))
      def read(owner: Owner, revision: Option[Long]): ReadResult = await(client.read(owner, revision))
      def expiredCandidates(limit: Int) = await(client.expiredCandidates(limit))
    }

    var afterRenew: () => Unit = () => ()
    val control = new Repository {
      override def commit(id: OperationId) = {
        val result = super.commit(id)
        if (result == Renewed) afterRenew()
        result
      }
    }
    val lease = RemoteLease.start(control, RemoteLease.Settings(Millis(15), Millis(5)), this, renew.executor,
      nanoTime = () => start + now.millis.toNanos)
    renew.run()
    val epoch = await(lease.registration)
    val settings = RemoteOwnership.Settings(max, 1, Millis(40), Millis(50))
    val reads = new Repository
    val writes = new Repository
    def open(in: Repository = reads, out: Repository = writes, effect: Effect[Future] = Effect.futureEffect,
             config: RemoteOwnership.Settings = settings) =
      new RemoteOwnership[Future](lease, client, in, out, acquire.executor, release.executor, config)(using effect)

    def fresh(name: String = "page"): PageRef = {
      val render = db.reserve(epoch, Qsid.of("device", name).viewKey).asInstanceOf[Reserved].render
      db.publish(epoch, render, Vector[Byte](1), Millis(50)) shouldBe Published(render.page)
      render.page
    }

    final class Scope(views: RemoteOwnership[Future], val page: PageRef) {
      val entered = Promise[View]()
      val exit = Promise[Unit]()
      val result = views.claim(page, Discard) { view => entered.success(view); exit.future }
      def view: View = await(entered.future)
      def finish(): Unit = {
        exit.success(())
        await(result) shouldBe Right(())
      }
    }
  }

  "Ownership budgets" should "allow two ticks and fit inside each receipt window" in {
    val f = new Fixture()
    // Period 15, receipt window 40 + 50. Invalid settings must not install a supervisor.
    for (duration <- List(Millis(30), Millis(91))) {
      intercept[IllegalArgumentException](f.open(config = f.settings.copy(acquireWithin = duration)))
      intercept[IllegalArgumentException](f.open(config = f.settings.copy(releaseWithin = duration)))
    }
    f.open(config = f.settings.copy(acquireWithin = Millis(31), releaseWithin = Millis(90)))
    f.lease.close()
  }

  "Admission" should "reserve capacity through release and ignore a late default finalizer" in {
    val f = new Fixture(1)
    val views = f.open()
    intercept[IllegalArgumentException](f.open())
    intercept[IllegalArgumentException](f.settings.copy(releaseWithin = Millis(Long.MaxValue / 4)))
    val old = new f.Scope(views, f.fresh())
    val other = f.fresh("other")
    def full(): Unit =
      await(views.claim(other, Discard)(_ => fail("over capacity"))) shouldBe Left(Rejection.Capacity)
    full()
    f.acquire.run()
    await(views.claim(old.page, Discard)(_ => fail("second manager"))) shouldBe Left(Rejection.AlreadyOwned)
    await(old.view.cell.manager.write[Byte](Id("1_2"), 3)(using value => Array(value)))
    val released = old.view.release(keep)
    old.view.release(Discard) should be theSameInstanceAs released
    lost(old.view.cell.manager.snapshot)
    full()
    f.reads.commands should have size 1
    f.release.run()
    await(released)
    val next = views.recover(old.page, Discard, RecoveryScope.RootOnly) { view =>
      old.finish()
      f.db.active(view.cell.owner) shouldBe true
      view.cell.manager.read[Byte](Id("1_2"))(using _.headOption)
    }
    f.acquire.run()
    await(next) shouldBe Right(None)
    f.release.run()
    f.writes.commands should have size 2
    f.lease.close()
  }

  it should "reject a foreign page before dispatching any work" in {
    val f = new Fixture()
    val page = f.fresh().copy(store = StoreId(new java.util.UUID(0, 0)))
    await(f.open().claim(page, Discard)(_ => fail("foreign page"))) shouldBe Left(Rejection.Stale)
    f.acquire.size shouldBe 0
    f.lease.current shouldBe Some(f.epoch)
    f.lease.close()
  }

  it should "retry transient claim admission and verification with a single commit" in {
    val f = new Fixture()
    val lostAdmission = Promise[OperationId]()
    var checks = Vector.empty[(Owner, Option[Long])]
    val in = new f.Repository {
      override def admit(command: Command) = {
        val answer = super.admit(command)
        if (lostAdmission.trySuccess(answer.toOption.get)) throw new CallError()
        answer
      }
      override def read(owner: Owner, revision: Option[Long]) = {
        checks :+= (owner -> revision)
        if (checks.size == 1) throw new CallError()
        super.read(owner, revision)
      }
    }
    val scope = new f.Scope(f.open(in), f.fresh())
    f.acquire.run()
    val owner = scope.view.cell.owner
    in.commands shouldBe Vector.fill(2)(Claim(f.epoch, scope.page, Discard))
    in.resolve(await(lostAdmission.future)) shouldBe Pending
    in.commits shouldBe Vector(OperationId(owner.page.store, owner.acquisition))
    checks shouldBe Vector.fill(2)(owner -> Some(1L))
    scope.finish()
    f.release.run()
    f.lease.close()
  }

  for (phase <- List("claim", "release")) {
    "A failure that invalidates the lease" should s"stop the epoch immediately during $phase" in {
      val f = new Fixture()
      val error = new CallError(invalidatesLease = true)
      val broken = new f.Repository {
        override def admit(command: Command) = {
          commands :+= command
          throw error
        }
      }
      val views = if (phase == "claim") f.open(in = broken) else f.open(out = broken)
      val scope = new f.Scope(views, f.fresh())
      f.acquire.run()
      if (phase == "claim") await(scope.result) shouldBe Left(Rejection.Lost)
      else {
        val released = scope.view.release(Discard)
        f.release.run()
        lost(released)
        scope.finish()
      }
      await(f.lease.termination.failed) shouldBe error
      f.lease.current shouldBe None
      broken.commands should have size 1
    }
  }

  "Admission" should "keep a single manager and original operation ids across lost replies and ticks" in {
    val f = new Fixture()
    var attempts = Vector.empty[OperationId]
    class LostReplies extends f.Repository {
      override def commit(id: OperationId): Result = {
        val result = super.commit(id)
        attempts :+= id
        if (attempts.count(_ == id) <= 2) throw new IllegalStateException("reply lost")
        result
      }
    }
    val in = new LostReplies
    val out = new LostReplies {
      override def read(owner: Owner, revision: Option[Long]) = fail("Verification must use acquisition")
    }
    val scope = new f.Scope(f.open(in, out), f.fresh())
    f.acquire.run()
    scope.entered.isCompleted shouldBe false
    f.now = 20
    f.tick()
    f.renew.run()
    f.release.size shouldBe 1
    f.release.run()
    scope.entered.isCompleted shouldBe false
    f.acquire.run()
    val closed = scope.view.release(keep)
    f.release.run()
    closed.isCompleted shouldBe false
    f.now = 40
    f.tick()
    f.renew.run()
    f.release.run()
    await(closed)
    val acquisition = in.commits.head
    val release = out.commits.last
    release should not be acquisition
    in.commands shouldBe Vector(Claim(f.epoch, scope.page, Discard))
    out.commands shouldBe Vector(Release(scope.view.cell.owner, keep))
    in.commits shouldBe Vector.fill(2)(acquisition)
    out.commits shouldBe acquisition +: Vector.fill(3)(release)
    // A confirmed storage release stops the clock even if use never returns.
    f.now = 95
    f.lease.current shouldBe Some(f.epoch)
    scope.finish()
    f.lease.close()
  }

  it should "take a refused replay on a returning cleanup worker before the next tick" in {
    val f = new Fixture()
    val in = new f.Repository {
      override def commit(id: OperationId): Result = {
        val result = super.commit(id)
        if (commits.size > 1) throw new IllegalStateException("lost claim reply")
        result
      }
    }
    val views = f.open(in)
    val first = new f.Scope(views, f.fresh())
    f.acquire.run()
    val release = first.view.release(Discard)
    val second = new f.Scope(views, f.fresh("second"))
    f.acquire.run()
    val id = in.commits.last
    f.release.refuse = true
    f.now = 15
    f.tick()
    f.release.refuse = false
    f.release.run() // The first release frees a worker for the replay.
    await(release)
    f.writes.commits.last shouldBe id
    f.release.run() // The refused runnable cannot repeat the replay.
    f.writes.commits.count(_ == id) shouldBe 1
    f.acquire.run()
    second.view.cell.owner.acquisition shouldBe id.value
    first.finish()
    second.finish()
    f.release.run()
    f.lease.close()
  }

  it should "retry a refused verification on acquisition after cleanup resolved the claim" in {
    val f = new Fixture()
    val in = new f.Repository {
      override def commit(id: OperationId) = {
        super.commit(id)
        throw new IllegalStateException("lost claim reply")
      }
    }
    val scope = new f.Scope(f.open(in), f.fresh())
    f.acquire.run()
    f.now = 15
    f.tick()
    f.acquire.refuse = true
    f.release.run()
    f.writes.commits shouldBe Vector(in.commits.head)
    f.acquire.refuse = false
    f.acquire.run() // The refused runnable is inert even if the executor retained it.
    scope.entered.isCompleted shouldBe false
    f.now = 30
    f.tick()
    f.acquire.run()
    scope.view.cell.owner.acquisition shouldBe in.commits.head.value
    in.commits should have size 2
    f.writes.commits should have size 1
    scope.finish()
    f.release.run()
    f.lease.close()
  }

  it should "recheck the token before handing a historical receipt to setup" in {
    val f = new Fixture()
    val stale = new f.Repository {
      override def commit(id: OperationId): Result = {
        val claim = super.commit(id).asInstanceOf[Claimed]
        f.db.release(claim.owner, keep)
        claim
      }
    }
    val scope = new f.Scope(f.open(stale), f.fresh())
    f.acquire.run()
    await(scope.result) shouldBe Left(Rejection.Lost)
    scope.entered.isCompleted shouldBe false
    f.release.size shouldBe 0
    f.lease.current shouldBe Some(f.epoch)
    f.lease.close()
  }

  it should "release the exact token on failed verification or a thrown setup" in {
    for (verify <- List(true, false)) {
      val f = new Fixture()
      val failure = new IllegalStateException("failed")
      val in = new f.Repository {
        override def read(owner: Owner, revision: Option[Long]) =
          if (verify) throw failure else super.read(owner, revision)
      }
      val page = f.fresh()
      val task = f.open(in).claim[Unit](page, keep)(_ => throw failure)
      f.acquire.run()
      intercept[IllegalStateException](await(task)) shouldBe failure
      f.release.run()
      f.db.acquire(Recover(f.epoch, page, Discard)) shouldBe a[Claimed]
      f.lease.close()
    }
  }

  "Dispatch refusal" should "return capacity before admission and retry cleanup on a later tick" in {
    val f = new Fixture(1)
    val views = f.open()
    val page = f.fresh()
    f.acquire.refuse = true
    await(views.claim(page, Discard)(_ => fail("refused"))) shouldBe Left(Rejection.Capacity)
    f.acquire.refuse = false
    val scope = new f.Scope(views, page)
    f.acquire.run()
    f.reads.commands shouldBe empty
    f.acquire.run()
    f.release.refuse = true
    val released = scope.view.release(Discard)
    f.release.run()
    f.writes.commands shouldBe empty
    f.release.refuse = false
    f.now = 20
    f.tick()
    f.release.run()
    await(released)
    scope.finish()
    f.lease.close()
    f.renew.run()
    f.control.commands should have size 1
  }

  for (racing <- List(false, true)) {
    it should s"resume a refused release when a cleanup worker returns (racing=$racing)" in {
      val f = new Fixture()
      val views = f.open()
      val first = new f.Scope(views, f.fresh())
      val second = new f.Scope(views, f.fresh("second"))
      f.acquire.run()
      f.acquire.run()
      val a = first.view.release(Discard)
      f.release.refuse = true
      if (racing) f.release.beforeRefusal = () => {
        f.release.refuse = false
        f.release.run() // First worker returns just before the refusal is recorded.
      }
      val b = second.view.release(keep)
      f.release.refuse = false
      f.release.run()
      f.release.run()
      f.release.size shouldBe 0
      await(a)
      await(b)
      f.writes.commands shouldBe Vector(Release(first.view.cell.owner, Discard), Release(second.view.cell.owner, keep))
      f.writes.commits should have size 2
      first.finish()
      second.finish()
      f.lease.close()
    }
  }

  "Release" should "wait for a tick on store capacity even when another release completes" in {
    val f = new Fixture()
    var attempts = 0
    val out = new f.Repository {
      override def admit(command: Command) = {
        attempts += 1
        if (attempts == 1) Left(Rejection.Capacity) else super.admit(command)
      }
    }
    val views = f.open(out = out)
    val first = new f.Scope(views, f.fresh())
    val second = new f.Scope(views, f.fresh("second"))
    f.acquire.run()
    f.acquire.run()
    val waiting = first.view.release(keep)
    f.release.run()
    val done = second.view.release(Discard)
    f.release.run()
    await(done)
    waiting.isCompleted shouldBe false
    f.release.size shouldBe 0
    attempts shouldBe 2
    f.now = 15
    f.tick()
    f.release.run()
    await(waiting)
    out.commands shouldBe Vector(Release(second.view.cell.owner, Discard), Release(first.view.cell.owner, keep))
    first.finish()
    second.finish()
    f.lease.close()
  }

  it should "keep its original deadline and latest failure through retries and clock wrap" in {
    val f = new Fixture(start = Long.MaxValue - 10.millis.toNanos)
    val failure = new IllegalStateException("reply lost")
    val out = new f.Repository {
      override def commit(id: OperationId): Result = {
        super.commit(id)
        throw failure
      }
    }
    val scope = new f.Scope(f.open(out = out), f.fresh())
    f.acquire.run()
    scope.view.cell.retire()
    scope.view.live shouldBe false
    val released = scope.view.release(keep)
    f.release.run()
    for (time <- List(20L, 40L)) {
      f.now = time
      f.tick()
      f.renew.run()
      // Leave the last retry queued through expiry.
      if (time == 20) f.release.run()
    }
    out.commands should have size 1
    out.commits should have size 4
    f.now = 49
    f.lease.current shouldBe Some(f.epoch)
    f.now = 50
    f.lease.current shouldBe None
    lost(released)
    val error = intercept[StateRepository.Rejected](await(f.lease.termination))
    error.reason shouldBe Rejection.Lost
    error.getCause shouldBe a[TimeoutException]
    error.getCause.getMessage should include("release")
    error.getCause.getCause shouldBe failure
    f.release.run()
    out.commits should have size 4
    scope.finish()
  }

  for (reason <- List("Capacity", "Pending", "Unknown", "dispatch", "late failure")) {
    it should s"explain the last unresolved release at expiry ($reason)" in {
      val f = new Fixture()
      val failure = new IllegalStateException("failed at the deadline")
      val out = new f.Repository {
        override def admit(command: Command) =
          if (reason == "Capacity") Left(Rejection.Capacity) else super.admit(command)
        override def commit(id: OperationId) = reason match {
          case "Unknown" => Unknown
          case "Pending" => Pending
          case "late failure" => f.now = 50; throw failure
          case _ => fail("Unexpected commit")
        }
      }
      val scope = new f.Scope(f.open(out = out), f.fresh())
      f.acquire.run()
      f.release.refuse = reason == "dispatch"
      val released = scope.view.release(Discard)
      f.release.run()
      f.now = 50
      f.lease.current shouldBe None
      lost(released)
      val timeout = intercept[StateRepository.Rejected](await(f.lease.termination)).getCause
      timeout shouldBe a[TimeoutException]
      reason match {
        case "late failure" => timeout.getCause shouldBe failure
        case "dispatch"     => timeout.getCause shouldBe a[RejectedExecutionException]
        case _              => timeout.getCause.getMessage should include(reason)
      }
      scope.finish()
    }
  }

  it should "stop the epoch on a malformed result and wake every outstanding request" in {
    val f = new Fixture()
    val out = new f.Repository {
      override def commit(id: OperationId): Result = Claimed(commands.head.asInstanceOf[Release].owner, 2)
    }
    val views = f.open(out = out)
    val scope = new f.Scope(views, f.fresh())
    f.acquire.run()
    val pending = new f.Scope(views, f.fresh("pending"))
    val released = scope.view.release(Discard)
    f.release.run()
    lost(released)
    val problem = intercept[StateRepository.Rejected](await(f.lease.termination))
    problem.reason shouldBe Rejection.Lost
    problem.getCause.getMessage shouldBe "Unexpected Claimed for Release commit"
    await(pending.result) shouldBe Left(Rejection.Lost)
    f.acquire.run()
    f.reads.commits should have size 1
    scope.finish()
  }

  it should "name the operation and reason of an unexpected rejection" in {
    val f = new Fixture()
    val out = new f.Repository {
      override def commit(id: OperationId): Result = Rejected(Rejection.Stale)
    }
    val scope = new f.Scope(f.open(out = out), f.fresh())
    f.acquire.run()
    val released = scope.view.release(Discard)
    f.release.run()
    lost(released)
    val error = intercept[StateRepository.Rejected](await(f.lease.termination))
    error.getCause.getMessage shouldBe "Release commit returned Rejected(Stale)"
    error.getCause.getCause.asInstanceOf[StateRepository.Rejected].reason shouldBe Rejection.Stale
    scope.finish()
  }

  for (observe <- List("tick", "manager", "worker", "renewal reply")) {
    "A queued acquisition" should s"report capacity only for the waiting claim on a $observe" in {
      val f = new Fixture()
      val views = f.open()
      val first = new f.Scope(views, f.fresh())
      f.acquire.run()
      first.view.live shouldBe true
      val pending = new f.Scope(views, f.fresh("pending"))
      f.now = 39
      f.lease.current shouldBe Some(f.epoch)
      observe match {
        case "tick" => f.now = 40; f.tick()
        case "manager" => f.now = 40; await(first.view.cell.manager.snapshot)
        case "worker" => f.now = 40; f.acquire.run()
        case "renewal reply" =>
          f.afterRenew = () => f.now = 40
          f.tick()
          f.renew.run()
      }
      await(pending.result) shouldBe Left(Rejection.Capacity)
      if (f.renew.size > 0) f.renew.run()
      if (f.acquire.size > 0) f.acquire.run()
      f.reads.commands should have size 1
      pending.entered.isCompleted shouldBe false
      first.view.live shouldBe true
      f.lease.current shouldBe Some(f.epoch)
      first.finish()
      f.release.run()
      f.lease.close()
    }
  }

  for (time <- List(25L, 39L, 40L)) {
    it should s"skip the first commit with at most one tick left after admission at $time ms" in {
      val f = new Fixture()
      val in = new f.Repository {
        override def admit(command: Command) = {
          val answer = super.admit(command)
          f.now = time
          answer
        }
      }
      val pending = new f.Scope(f.open(in), f.fresh())
      f.acquire.run()
      await(pending.result) shouldBe Left(Rejection.Capacity)
      in.commits shouldBe empty
      f.db.acquire(Claim(f.epoch, pending.page, Discard)) shouldBe a[Claimed]
      f.lease.current shouldBe Some(f.epoch)
      f.lease.close()
    }
  }

  for (pageExpired <- List(false, true)) {
    "A store expiry" should s"remain distinct from local capacity (expired page=$pageExpired)" in {
      val f = new Fixture()
      val in = new f.Repository {
        override def commit(id: OperationId): Result = {
          if (!pageExpired) f.storeTime = limits.commitWithin.value
          super.commit(id)
        }
      }
      val page = f.fresh()
      if (pageExpired) f.storeTime = 50
      val scope = new f.Scope(f.open(in), page)
      f.acquire.run()
      await(scope.result) shouldBe Left(Rejection.Expired)
      in.commits should have size 1
      val next = f.db.acquire(Claim(f.epoch, page, Discard))
      if (pageExpired) next shouldBe Rejected(Rejection.Expired)
      else next shouldBe a[Claimed]
      f.lease.close()
    }
  }

  for (observe <- List("tick", "claim reply")) {
    "A submitted acquisition" should s"fence the epoch when a $observe first observes expiry" in {
      val f = new Fixture()
      val blocked = Promise[Unit]()
      val resume = Promise[Unit]()
      val in = new f.Repository {
        override def commit(id: OperationId) = {
          val result = super.commit(id)
          if (commits.size == 2) {
            blocked.success(())
            Await.result(resume.future, 30.seconds)
          }
          result
        }
      }
      val views = f.open(in)
      val first = new f.Scope(views, f.fresh())
      f.acquire.run()
      first.view.live shouldBe true
      val pending = new f.Scope(views, f.fresh("pending"))
      f.now = 24 // One full tick plus 1 ms remains. Submission does not reset the deadline.
      val running = Future(f.acquire.run())(ExecutionContext.global)
      try {
        await(blocked.future)
        f.lease.current shouldBe Some(f.epoch)
        f.now = 40
        if (observe == "tick") f.tick() else resume.success(())
        lost(f.lease.termination)
        await(pending.result) shouldBe Left(Rejection.Lost)
        first.view.live shouldBe false
      } finally {
        resume.trySuccess(())
        await(running)
      }
      pending.entered.isCompleted shouldBe false
      f.renew.size shouldBe 0
      first.finish()
    }
  }

  it should "notice an uncertain commit behind a queued claim with the same deadline" in {
    val f = new Fixture()
    val in = new f.Repository {
      override def commit(id: OperationId) = Pending
    }
    val views = f.open(in)
    val waiting = new f.Scope(views, f.fresh())
    val queued = f.acquire.take()
    val submitted = new f.Scope(views, f.fresh("submitted"))
    f.acquire.run()
    f.now = 40
    f.tick()
    lost(f.lease.termination)
    await(waiting.result) shouldBe Left(Rejection.Lost)
    await(submitted.result) shouldBe Left(Rejection.Lost)
    queued.run()
    in.commands should have size 1
    f.renew.size shouldBe 0
  }

  "A known owner" should "retire while verification is blocked and ignore its late success after recovery" in {
    val f = new Fixture()
    val blocked = Promise[Owner]()
    val resume = Promise[Unit]()
    val in = new f.Repository {
      override def read(owner: Owner, revision: Option[Long]) = {
        val answer = super.read(owner, revision)
        blocked.success(owner)
        Await.result(resume.future, 30.seconds)
        answer
      }
    }
    val page = f.fresh()
    val task = f.open(in).claim(page, keep)(_ => fail("late verification entered setup"))
    val running = Future(f.acquire.run())(ExecutionContext.global)
    val next = try {
      val owner = await(blocked.future)
      f.now = 40
      f.tick()
      await(task) shouldBe Left(Rejection.Expired)
      f.release.run()
      f.writes.commands shouldBe Vector(Release(owner, keep))
      f.db.acquire(Recover(f.epoch, page, Discard)).asInstanceOf[Claimed]
    } finally {
      resume.success(())
      await(running)
    }
    f.db.active(next.owner) shouldBe true
    f.release.size shouldBe 0
    f.renew.run()
    f.lease.current shouldBe Some(f.epoch)
    f.lease.close()
  }

  for (observe <- List("tick", "handoff")) {
    it should s"release an untaken offer when a $observe first observes expiry" in {
      val f = new Fixture()
      val armed = new AtomicBoolean()
      val paused = Promise[Unit]()
      val resume = Promise[Unit]()
      val effect = Effect.future(Effect.FutureInstrumentation(continuation = Some(() =>
        if (armed.compareAndSet(true, false)) {
          paused.success(())
          Await.result(resume.future, 30.seconds)
        }
      )))
      val views = f.open(effect = effect)
      val page = f.fresh()
      val task = views.claim(page, keep)(_ => fail("late handoff entered setup"))
      armed.set(true)
      f.acquire.run()
      val next = try {
        await(paused.future)
        f.now = 40
        if (observe == "tick") f.tick() else resume.success(())
        f.release.run()
        f.db.acquire(Recover(f.epoch, page, Discard)).asInstanceOf[Claimed]
      } finally resume.trySuccess(())
      await(task) shouldBe Left(Rejection.Expired)
      f.db.active(next.owner) shouldBe true
      f.release.size shouldBe 0
      f.lease.current shouldBe Some(f.epoch)
      f.lease.close()
    }
  }
}
