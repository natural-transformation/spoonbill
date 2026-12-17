package spoonbill.state.ownership

import avocet.Id
import java.util.concurrent.{LinkedBlockingQueue, RejectedExecutionException, TimeUnit, TimeoutException}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.concurrent.{Await, ExecutionContext, Future, Promise}
import scala.concurrent.duration.*
import spoonbill.Qsid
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

  private final class Worker {
    private val pending = new LinkedBlockingQueue[Runnable]()
    var refuse = false
    val executor = ExecutionContext.fromExecutor { task =>
      pending.add(task)
      // A refused dispatch cannot get a second life from a delayed runnable.
      if (refuse) throw new RejectedExecutionException()
    }
    def size: Int = pending.size()
    def run(): Unit = Option(pending.poll(5, TimeUnit.SECONDS)).getOrElse(fail("No worker task")).run()
  }

  private final class Fixture(max: Int = 2, start: Long = 0L) extends InMemoryLease.Timer {
    val limits = Limits(Millis(100), Millis(50), Millis(10), Millis(20), 1, 4, 4, 64, 4, 16)
    val db = new InMemoryStateRepository(limits, () => 0L)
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
    val lease = RemoteLease.start(control, RemoteLease.Settings(Millis(20), Millis(5)), this, renew.executor,
      nanoTime = () => start + now.millis.toNanos)
    renew.run()
    val epoch = await(lease.registration)
    val settings = RemoteOwnership.Settings(max, 1, Millis(40), Millis(50))
    val reads = new Repository
    val writes = new Repository
    def open(in: Repository = reads, out: Repository = writes) =
      new RemoteOwnership[Future](lease, client, in, out, acquire.executor, release.executor, settings)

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

  it should "keep a single manager and original operation ids across lost replies and ticks" in {
    val f = new Fixture()
    class LostReplies extends f.Repository {
      override def commit(id: OperationId): Result = {
        val result = super.commit(id)
        if (commits.size <= 2) throw new IllegalStateException("reply lost")
        result
      }
    }
    val in = new LostReplies
    val out = new LostReplies
    val scope = new f.Scope(f.open(in, out), f.fresh())
    f.acquire.run()
    scope.entered.isCompleted shouldBe false
    f.now = 20
    f.tick()
    f.renew.run()
    f.acquire.run()
    val closed = scope.view.release(keep)
    f.release.run()
    closed.isCompleted shouldBe false
    f.now = 40
    f.tick()
    f.renew.run()
    f.release.run()
    await(closed)
    for (repo <- List(in, out)) {
      repo.commands should have size 1
      repo.commits shouldBe Vector.fill(3)(repo.commits.head)
    }
    // A confirmed storage release stops the clock even if use never returns.
    f.now = 95
    f.lease.current shouldBe Some(f.epoch)
    scope.finish()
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

  "Release" should "keep its original deadline and latest failure through retries and clock wrap" in {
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

  it should "stop the epoch on a malformed result and wake every outstanding request" in {
    val f = new Fixture()
    val out = new f.Repository {
      override def commit(id: OperationId): Result = Changed(2)
    }
    val views = f.open(out = out)
    val scope = new f.Scope(views, f.fresh())
    f.acquire.run()
    val pending = new f.Scope(views, f.fresh("pending"))
    val released = scope.view.release(Discard)
    f.release.run()
    lost(released)
    lost(f.lease.termination)
    await(pending.result) shouldBe Left(Rejection.Lost)
    f.acquire.run()
    f.reads.commits should have size 1
    scope.finish()
  }

  for (observe <- List("tick", "manager", "worker", "renewal reply", "claim reply")) {
    "An unresolved acquisition" should s"fence all views at its deadline on a $observe" in {
      val f = new Fixture()
      val in = new f.Repository {
        override def commit(id: OperationId) = {
          val result = super.commit(id)
          if (observe == "claim reply" && commits.size == 2) f.now = 40
          result
        }
      }
      val views = f.open(in)
      val first = new f.Scope(views, f.fresh())
      f.acquire.run()
      first.view.live shouldBe true
      val pending = new f.Scope(views, f.fresh("pending"))
      f.now = 39
      f.lease.current shouldBe Some(f.epoch)
      observe match {
        case "tick" => f.now = 40; f.tick()
        case "manager" => f.now = 40; lost(first.view.cell.manager.snapshot)
        case "worker" => f.now = 40; f.acquire.run()
        case "renewal reply" =>
          f.afterRenew = () => f.now = 40
          f.tick()
          f.renew.run()
        case "claim reply" => f.acquire.run()
      }
      lost(f.lease.termination)
      first.view.live shouldBe false
      await(pending.result) shouldBe Left(Rejection.Lost)
      if (f.acquire.size > 0) f.acquire.run()
      in.commits should have size (if (observe == "claim reply") 2 else 1)
      pending.entered.isCompleted shouldBe false
      f.renew.size shouldBe 0
      first.finish()
    }
  }
}
