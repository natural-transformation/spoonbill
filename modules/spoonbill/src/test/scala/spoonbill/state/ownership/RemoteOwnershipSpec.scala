package spoonbill.state.ownership

import avocet.Id
import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger}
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

  private def lostBy(view: View, future: Future[?]): Unit = {
    val error = intercept[StateRepository.Rejected](await(future))
    error.reason shouldBe Rejection.Lost
    view.cell.attachedManager.lostOwner(error) shouldBe true
  }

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

  private final class Fixture(max: Int = 2, start: Long = 0L, namespace: Namespace = Namespace.Unguarded)
      extends InMemoryLease.Timer {
    val limits = Limits(Millis(100), Millis(50), Millis(40), Millis(50), 1, 4, 4, 64, 4, 16, namespace = namespace)
    var storeTime = 0L
    val db = new InMemoryStateRepository(limits, () => storeTime)
    val client = db.client[Future]
    val renew = new Worker
    val acquire = new Worker
    val release = new Worker
    @volatile var now = 0L
    @volatile var clock: () => Long = () => now
    var tick: () => Unit = () => fail("Missing tick")
    def every(period: Millis)(run: () => Unit): () => Unit = {
      tick = run
      () => tick = () => ()
    }

    class Repository extends GuardedRepository {
      def limits = Fixture.this.limits
      def observe(lease: Lease, page: PageRef) = db.observe(lease, page)
      def renderRejection(token: RenderToken, published: Boolean) = db.renderRejection(token, published)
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
      nanoTime = () => start + clock().millis.toNanos, metrics = new StorageMetrics)
    renew.run()
    val epoch = await(lease.registration)
    val settings = RemoteOwnership.Settings(max, 1, Millis(40), Millis(50))
    val reads = new Repository
    val writes = new Repository
    def open(in: Repository = reads, out: Repository = writes, effect: Effect[Future] = Effect.futureEffect,
             config: RemoteOwnership.Settings = settings, pages: StateRepository[Future] = client) =
      new RemoteOwnership[Future](lease, pages, in, out, acquire.executor, release.executor, config)(using effect)

    def fresh(name: String = "page"): PageRef = {
      val render = db.reserve(epoch, Qsid.of("device", name).viewKey).asInstanceOf[Reserved].render
      val bytes = if (namespace == Namespace.Projected) Vector.empty else Vector[Byte](1)
      db.publish(render, bytes, Millis(50)) shouldBe Published(render.page)
      render.page
    }

    def observe(views: RemoteOwnership[Future], page: PageRef): GuardedPage[Future] = {
      val pending = views.guarded(page, keep)
      acquire.run()
      await(pending).get
    }

    def run[A](pending: Future[A]): A = { acquire.run(); await(pending) }

    final class Scope(views: RemoteOwnership[Future], val page: PageRef, policy: Retention = Discard) {
      val entered = Promise[View]()
      val exit = Promise[Unit]()
      val result = views.claim(page, policy) { view => entered.success(view); exit.future }
      def view: View = await(entered.future)
      def finish(): Unit = {
        exit.success(())
        await(result) shouldBe Right(())
      }
    }
  }

  "A guarded handle" should "bind a single acquisition to the observation before authorization" in {
    val f = new Fixture(namespace = Namespace.Guarded)
    val views = f.open()
    val page = f.fresh()
    val early = f.observe(views, page)
    await(early.release())
    await(early.acquire()) shouldBe Left(Rejection.Lost)
    StorageCounts.read(f.lease.metrics) shouldBe StorageCounts(stale = 1)
    f.acquire.size shouldBe 0
    val first = f.observe(views, page)
    val delayed = f.observe(views, page)
    first.recovering shouldBe false
    val manager = f.run(first.acquire()).toOption.get
    await(first.acquire()) shouldBe Left(Rejection.Lost)
    StorageCounts.read(f.lease.metrics) shouldBe StorageCounts(stale = 2)
    await(first.confirmReconstruction()) shouldBe false
    await(manager.write[Byte](Id.TopLevel, 7)(using b => Array(b)))
    await(first.release())
    lost(manager.snapshot)
    f.release.run()
    f.run(delayed.acquire()) shouldBe Left(Rejection.Stale)

    val current = f.observe(views, page)
    val stale = f.observe(views, page)
    current.recovering shouldBe true
    val restored = f.run(current.acquire()).toOption.get
    await(restored.read[Byte](Id.TopLevel)(using _.headOption)) shouldBe Some(7.toByte)
    await(current.release())
    f.release.run()
    f.run(stale.acquire()) shouldBe Left(Rejection.Stale)
    f.lease.close()
  }

  it should "discard the exact provisional owner when release overtakes its claim reply" in {
    val f = new Fixture(namespace = Namespace.Guarded)
    val committed = Promise[Owner]()
    val resume = Promise[Unit]()
    val in = new f.Repository {
      override def commit(id: OperationId): Result = {
        val answer = super.commit(id).asInstanceOf[Claimed]
        committed.success(answer.owner)
        Await.result(resume.future, 30.seconds)
        answer
      }
    }
    val page = f.fresh()
    val guard = f.observe(f.open(in), page)
    val task = guard.acquire(reconstruct = true)
    val running = Future(f.acquire.run())(ExecutionContext.global)
    try {
      val owner = await(committed.future)
      await(guard.release())
      await(task) shouldBe Left(Rejection.Cancelled)
      f.release.run()
      f.writes.commands shouldBe Vector(Release(owner, keep))
      f.db.observe(f.epoch, page) shouldBe None
      f.fresh().generation should be > page.generation
    } finally {
      resume.success(())
      await(running)
      f.lease.close()
    }
  }

  it should "replay only the original confirmation id and verify the owner again" in {
    val f = new Fixture(namespace = Namespace.Guarded)
    val in = new f.Repository {
      override def commit(id: OperationId): Result = {
        val answer = super.commit(id)
        if (answer == Confirmed && commits.count(_ == id) == 1) throw new java.io.IOException("lost reply")
        answer
      }
    }
    val views = f.open(in)
    val page = f.fresh()
    val guard = f.observe(views, page)
    await(guard.confirmReconstruction()) shouldBe false
    val manager = f.run(guard.acquire(reconstruct = true)).toOption.get
    await(manager.write[Byte](Id.TopLevel, 8)(using b => Array(b)))
    f.run(guard.confirmReconstruction()) shouldBe true
    StorageCounts.read(f.lease.metrics) shouldBe StorageCounts(uncertain = 1)
    await(guard.confirmReconstruction()) shouldBe false
    in.commands.count(_.isInstanceOf[Confirm]) shouldBe 1
    in.commits.takeRight(2) shouldBe Vector.fill(2)(in.commits.last)
    await(guard.release())
    f.release.run()
    val recovered = f.observe(views, page)
    val after = f.run(recovered.acquire(reconstruct = true)).toOption.get
    await(after.read[Byte](Id.TopLevel)(using _.headOption)) shouldBe Some(8.toByte)
    f.run(recovered.confirmReconstruction()) shouldBe true
    await(recovered.release())
    f.release.run()
    f.lease.close()
  }

  for ((phase, reply, expected) <- List(
    ("admission", Rejected(Rejection.Capacity), StorageCounts(capacity = 1)),
    ("commit", Rejected(Rejection.Stale), StorageCounts(stale = 1)),
    ("commit", Pending, StorageCounts(uncertain = 1)),
    ("commit", Unknown, StorageCounts(uncertain = 1))
  )) {
    it should s"count a refused confirmation once at $phase ($reply)" in {
      val f = new Fixture(namespace = Namespace.Guarded)
      val in = new f.Repository {
        override def admit(command: Command) =
          if (phase == "admission" && command.isInstanceOf[Confirm]) Left(Rejection.Capacity) else super.admit(command)
        override def commit(id: OperationId) =
          if (commands.last.isInstanceOf[Confirm]) reply else super.commit(id)
      }
      val guard = f.observe(f.open(in), f.fresh())
      f.run(guard.acquire(reconstruct = true)).isRight shouldBe true
      f.run(guard.confirmReconstruction()) shouldBe false
      await(guard.release())
      f.release.run()
      StorageCounts.read(f.lease.metrics) shouldBe expected
      f.lease.close()
    }
  }

  for (phase <- List("admission", "commit", "read")) {
    "A guarded handle" should s"stop the epoch on a malformed confirmation reply at $phase" in {
      val f = new Fixture(namespace = Namespace.Guarded)
      val in = new f.Repository {
        override def admit(command: Command): Either[Rejection, OperationId] =
          if (phase == "admission" && command.isInstanceOf[Confirm]) Left(null) else super.admit(command)
        override def commit(id: OperationId): Result =
          if (phase == "commit" && commands.last.isInstanceOf[Confirm]) Rejected(null) else super.commit(id)
        override def read(owner: Owner, revision: Option[Long]): ReadResult = super.read(owner, revision) match {
          case row: ReadResult.Snapshot if phase == "read" && revision.isEmpty =>
            row.copy(revision = row.revision - 1)
          case result => result
        }
      }
      val views = f.open(in)
      val page = f.fresh()
      val first = f.observe(views, page)
      val manager = f.run(first.acquire()).toOption.get
      await(manager.write[Byte](Id.TopLevel, 7)(using b => Array(b)))
      await(first.release())
      f.release.run()
      val recovered = f.observe(views, page)
      recovered.recovering shouldBe true
      f.run(recovered.acquire(reconstruct = true)).isRight shouldBe true
      f.run(recovered.confirmReconstruction()) shouldBe false
      f.lease.current shouldBe None
      await(f.lease.termination.failed) shouldBe a[IllegalStateException]
    }
  }

  it should "refuse a confirmation receipt that outlived its exact owner" in {
    val f = new Fixture(namespace = Namespace.Guarded)
    val in = new f.Repository {
      override def commit(id: OperationId): Result = {
        val answer = super.commit(id)
        if (answer == Confirmed) f.db.release(commands.last.asInstanceOf[Confirm].owner, keep)
        answer
      }
    }
    val guard = f.observe(f.open(in), f.fresh())
    f.run(guard.acquire(reconstruct = true)).isRight shouldBe true
    f.run(guard.confirmReconstruction()) shouldBe false
    f.lease.metrics.staleOperations shouldBe 1L
    await(guard.live) shouldBe false
    await(guard.release())
    f.release.run()
    // The release confirms the owner is gone without a second refusal.
    StorageCounts.read(f.lease.metrics) shouldBe StorageCounts(stale = 1)
    f.lease.close()
  }

  it should "fence a late invalid authority failure after a confirming view has already released" in {
    val f = new Fixture(namespace = Namespace.Guarded)
    val entered = Promise[Unit]()
    val resume = Promise[Unit]()
    val problem = new CallError(invalidatesLease = true)
    val in = new f.Repository {
      override def commit(id: OperationId): Result = {
        if (commands.last.isInstanceOf[Confirm]) {
          entered.success(())
          Await.result(resume.future, 30.seconds)
          throw problem
        }
        super.commit(id)
      }
    }
    val page = f.fresh()
    val guard = f.observe(f.open(in), page)
    f.run(guard.acquire(reconstruct = true)).isRight shouldBe true
    val task = guard.confirmReconstruction()
    val running = Future(f.acquire.run())(ExecutionContext.global)
    try {
      await(entered.future)
      await(guard.release())
      await(task) shouldBe false
      f.release.run()
      f.fresh().generation should be > page.generation
    } finally {
      resume.success(())
      await(running)
    }
    await(f.lease.termination.failed) should be theSameInstanceAs problem
  }

  it should "refuse the wrong projection mode and report loss of one view without stopping its epoch" in {
    val f = new Fixture(namespace = Namespace.Guarded)
    val guard = f.observe(f.open(), f.fresh())
    await(guard.acquireProjected()) shouldBe Left(Rejection.Lost)
    val signal = Promise[Unit]()
    guard.onLoss(() => { signal.success(()); () })
    val manager = f.run(guard.acquire()).toOption.get
    f.storeTime = 100
    lost(manager.snapshot)
    await(signal.future)
    await(guard.live) shouldBe false
    await(guard.release())
    f.release.run()
    f.lease.current shouldBe Some(f.epoch)
    f.lease.close()
  }

  it should "count a full observation queue and a refused worker once each" in {
    val f = new Fixture(max = 1, namespace = Namespace.Guarded)
    val views = f.open()
    val page = f.fresh()
    val first = views.guarded(page, keep)
    val queued = f.acquire.take()
    await(views.guarded(page, keep)) shouldBe None
    f.lease.metrics.capacityRefusals shouldBe 1L
    queued.run()
    await(first).isDefined shouldBe true
    f.acquire.refuse = true
    await(views.guarded(page, keep)) shouldBe None
    f.acquire.run()
    f.lease.metrics.capacityRefusals shouldBe 2L
    f.lease.close()
    await(views.guarded(page, keep)) shouldBe None
    f.lease.metrics.capacityRefusals shouldBe 2L
  }

  it should "wake an observation on shutdown and prevent its queued store read" in {
    val f = new Fixture(namespace = Namespace.Guarded)
    val consulted = new AtomicBoolean()
    val in = new f.Repository {
      override def observe(lease: Lease, page: PageRef) = {
        consulted.set(true)
        super.observe(lease, page)
      }
    }
    val pending = f.open(in).guarded(f.fresh(), keep)
    f.lease.close()
    await(pending) shouldBe None
    f.acquire.run()
    consulted.get() shouldBe false
  }

  it should "preserve a projected component transition ahead of a delayed baseline" in {
    val f = new Fixture(namespace = Namespace.Projected)
    val guard = f.observe(f.open(), f.fresh())
    val manager = f.run(guard.acquireProjected()).toOption.get
    val child = Id("1_2")
    await(manager.writeComponent[Int](child, 1)(using _ => fail("serialized baseline")))
    await(manager.read[Int](child)(using _ => fail("decoded baseline"))) shouldBe Some(1)
    await(manager.write[Int](child, 2)(using _ => fail("serialized transition")))
    await(manager.writeComponent[Int](child, 1)(using _ => fail("serialized delayed baseline")))
    await(manager.read[Int](child)(using _ => fail("decoded transition"))) shouldBe Some(2)
    await(guard.release())
    f.release.run()
    f.lease.close()
  }

  it should "discard a confirmed marker when a projected component delete is denied" in {
    val f = new Fixture(namespace = Namespace.Projected)
    val page = f.fresh()
    val guard = f.observe(f.open(), page)
    val manager = f.run(guard.acquireProjected()).toOption.get
    await(manager.write[Int](Id.TopLevel, 7)(using _ => fail("serialized projected state")))
    f.run(guard.confirmReconstruction()) shouldBe true
    given spoonbill.state.StateDeserializer[Int] = _ => fail("decoded projected state")
    val denied = new spoonbill.server.SessionAccessDenied
    val guarded = new spoonbill.state.GuardedStateManager[Future, Int](
      manager, _ => Future.unit, persist = Some(_ => Future.unit),
      onPersistenceFailure = Some(error => guard.release().flatMap(_ => Future.failed(error))(ExecutionContext.parasitic)),
      authorizeComponentDelete = Some(_ => Future.failed(denied))
    )
    val done = Promise[Unit]()
    guarded.componentEdits.get.enqueue(guarded.deleteComponent(Id("1_2")), deleting = true)(r => done.complete(r.toTry))
    await(done.future.failed) should be theSameInstanceAs denied
    await(guarded.closeAndDrain())
    await(guard.release())
    f.release.run()
    f.writes.commands.collect { case Release(_, policy) => policy } shouldBe Vector(Discard)
    f.fresh().generation should be > page.generation
    f.lease.close()
  }

  it should "discard a projected marker when the guard releases before confirmation dispatch" in {
    val f = new Fixture(namespace = Namespace.Projected)
    val page = f.fresh()
    val guard = f.observe(f.open(), page)
    await(guard.acquire()) shouldBe Left(Rejection.Lost)
    val manager = f.run(guard.acquireProjected()).toOption.get
    await(manager.write[Byte](Id.TopLevel, 5)(using _ => fail("serialized projected state")))
    await(manager.read[Byte](Id.TopLevel)(using _ => fail("decoded projected state"))) shouldBe Some(5.toByte)
    val confirmation = guard.confirmReconstruction()
    await(guard.release())
    await(confirmation) shouldBe false
    lost(manager.snapshot)
    f.acquire.run()
    f.reads.commands.exists(_.isInstanceOf[Confirm]) shouldBe false
    f.release.run()
    f.fresh().generation should be > page.generation
    f.lease.close()
  }

  "A remote attachment" should "leave the fresh page untouched if setup timed out before admission" in {
    val f = new Fixture()
    val views = f.open()
    val page = f.fresh()
    val setup = new PageStore.Setup[Future] {
      def begin(cancel: () => Future[Unit]): Boolean = false
      def lost(): Unit = fail("unexpected loss")
    }
    try {
      val result = views.attach(page, setup)(_ => fail("expired setup ran"))
      f.acquire.size shouldBe 0
      await(result) shouldBe Left(Rejection.Cancelled)
      f.db.acquire(Claim(f.epoch, page, Discard)) shouldBe a[Claimed]
    } finally f.lease.close()
  }

  it should "wake a cancelled attach while both the claim reply and the cleanup worker are held" in {
    val f = new Fixture()
    val cancel = Promise[() => Future[Unit]]()
    val setup = new PageStore.Setup[Future] {
      def begin(stop: () => Future[Unit]): Boolean = cancel.trySuccess(stop)
      def lost(): Unit = fail("unexpected loss")
    }
    val committed = Promise[Owner]()
    val resume = Promise[Unit]()
    val in = new f.Repository {
      override def commit(id: OperationId): Result = {
        val answer = super.commit(id).asInstanceOf[Claimed]
        committed.success(answer.owner)
        Await.result(resume.future, 30.seconds)
        answer
      }
    }
    val out = new f.Repository {
      private var first = true
      override def cancel(id: OperationId) =
        if (first) { first = false; Pending } else super.cancel(id)
    }
    val result = f.open(in, out).attach(f.fresh(), setup)(_ => fail("late reply entered setup"))
    val running = Future(f.acquire.run())(ExecutionContext.global)
    try {
      val owner = await(committed.future)
      await(await(cancel.future)())
      f.release.size shouldBe 1
      await(result) shouldBe Left(Rejection.Cancelled)
      f.db.active(owner) shouldBe true
      f.release.run()
      StorageCounts.read(f.lease.metrics) shouldBe StorageCounts(uncertain = 1)
      f.tick()
      f.release.run()
      out.commands shouldBe Vector(Release(owner, Discard))
      f.db.active(owner) shouldBe false
    } finally {
      resume.success(())
      await(running)
      f.lease.close()
    }
  }

  for (order <- List("cancel first", "commit first", "commit reply lost")) {
    it should s"count the stale claim of a cancelled attach once ($order)" in {
      val f = new Fixture()
      val page = f.fresh()
      f.storeTime = 50
      await(f.db.sweep[Future](1)) shouldBe 1
      f.fresh().generation should be > page.generation
      val cancelSetup = Promise[() => Future[Unit]]()
      val setup = new PageStore.Setup[Future] {
        def begin(stop: () => Future[Unit]): Boolean = cancelSetup.trySuccess(stop)
        def lost(): Unit = fail("unexpected loss")
      }
      var beforeReply = 0L
      val in = new f.Repository {
        override def commit(id: OperationId): Result = {
          val receipt = super.commit(id)
          await(await(cancelSetup.future)())
          if (order == "commit reply lost") throw new java.io.IOException("no reply")
          if (order == "cancel first") f.release.run()
          beforeReply = f.lease.metrics.staleOperations
          receipt
        }
      }
      val result = f.open(in).attach(page, setup)(_ => fail("stale claim entered setup"))
      f.acquire.run()
      await(result) shouldBe Left(Rejection.Cancelled)
      in.resolve(in.commits.head) shouldBe Rejected(Rejection.Stale)
      beforeReply shouldBe (if (order == "cancel first") 1L else 0L)
      if (order != "cancel first") f.release.run()
      StorageCounts.read(f.lease.metrics) shouldBe StorageCounts(stale = 1,
        uncertain = if (order == "commit reply lost") 1 else 0)
      f.lease.close()
    }
  }

  it should "count each claim of a replaced page on the same service" in {
    val f = new Fixture()
    val page = f.fresh()
    f.storeTime = 50
    await(f.db.sweep[Future](1)) shouldBe 1
    f.fresh().generation should be > page.generation
    val views = f.open()
    for (expected <- List(1L, 2L)) {
      f.run(views.claim(page, Discard)(_ => fail("stale claim entered setup"))) shouldBe Left(Rejection.Stale)
      StorageCounts.read(f.lease.metrics) shouldBe StorageCounts(stale = expected)
    }
    f.reads.commits.distinct should have size 2
    f.lease.close()
  }

  it should "count a claim refused for lease loss and fence the epoch" in {
    val f = new Fixture()
    f.storeTime = 90
    val late = new f.Repository {
      override def commit(id: OperationId): Result = {
        f.storeTime = 100
        super.commit(id)
      }
    }
    val scope = new f.Scope(f.open(late), f.fresh())
    f.acquire.run()
    late.resolve(late.commits.head) shouldBe Rejected(Rejection.Lost)
    await(scope.result) shouldBe Left(Rejection.Lost)
    lost(f.lease.termination)
    f.lease.current shouldBe None
    StorageCounts.read(f.lease.metrics) shouldBe StorageCounts(stale = 1)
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

  for (reason <- List(Rejection.Lost, Rejection.Stale, Rejection.Capacity); automatic <- List(false, true)) {
    "A reconciled edit" should s"count a $reason receipt once (automatic=$automatic)" in {
      val f = new Fixture()
      val pages = new StateRepository[Future] {
        export f.client.{limits, admit, read, resolve, expiredCandidates}
        def commit(id: OperationId): Future[Result] = Future.successful(Pending)
        def cancel(id: OperationId): Future[Result] = Future.successful(Rejected(reason))
      }
      if (automatic) {
        val scope = new f.Scope(f.open(pages = pages), f.fresh())
        f.acquire.run()
        val edit = scope.view.cell.manager.delete(Id.TopLevel)
        intercept[StateRepository.Rejected](await(edit)).reason shouldBe reason
        scope.finish()
        f.release.run()
      } else {
        val claim = f.db.acquire(Claim(f.epoch, f.fresh(), Discard)).asInstanceOf[Claimed]
        val cell = new RemoteStateManager[Future](pages, claim, 1, Some(f.lease))
        val pending = intercept[RemoteStateManager.Uncertain](await(cell.manager.delete(Id.TopLevel)))
        await(cell.reconcile(pending.operation)) shouldBe Rejected(reason)
      }
      StorageCounts.read(f.lease.metrics) shouldBe (if (reason == Rejection.Capacity)
        StorageCounts(uncertain = 1, capacity = 1) else StorageCounts(uncertain = 1, stale = 1))
      f.lease.close()
    }
  }

  for (outcome <- List(Rejected(Rejection.Lost), Unknown)) {
    "A late component load" should s"recognize its retired owner after a $outcome receipt on a live lease" in {
      val f = new Fixture()
      val pages = new StateRepository[Future] {
        export f.client.{limits, admit, read, resolve, expiredCandidates}
        def commit(id: OperationId): Future[Result] = Future.successful(Pending)
        def cancel(id: OperationId): Future[Result] = Future.successful(outcome)
      }
      val scope = new f.Scope(f.open(pages = pages), f.fresh())
      f.acquire.run()
      val view = scope.view
      val manager = view.cell.attachedManager
      lostBy(view, manager.write[Byte](Id.TopLevel, 2)(using b => Array(b)))
      view.live shouldBe false
      f.lease.current shouldBe Some(f.epoch)
      // The queue now refuses the loader before it can reach the manager.
      val late = Promise[Unit]()
      manager.componentEdits.get.enqueue(fail("ran a retired load"), deleting = false)(r => late.complete(r.toTry))
      lostBy(view, late.future)
      scope.finish()
      f.release.run()
      f.lease.close()
    }
  }

  for (applied <- List(true, false)) {
    "An ambiguous edit" should s"resume a snapshot and submit the waiting edit separately (applied=$applied)" in {
      val f = new Fixture()
      val original = Promise[OperationId]()
      val resolving = Promise[OperationId]()
      val reply = Promise[Result]()
      val pages = new StateRepository[Future] {
        export f.client.{limits, admit, read, resolve, expiredCandidates}
        def commit(id: OperationId): Future[Result] = {
          if (original.trySuccess(id) || await(original.future) == id) {
            if (applied) await(f.client.commit(id)) shouldBe Changed(2)
            Future.failed(new java.io.IOException("no reply"))
          } else f.client.commit(id)
        }
        def cancel(id: OperationId): Future[Result] = { resolving.success(id); reply.future }
      }
      val scope = new f.Scope(f.open(pages = pages), f.fresh())
      f.acquire.run()
      val cell = scope.view.cell
      val edit = cell.manager.write[Byte](Id.TopLevel, 2)(using b => Array(b))
      val id = await(resolving.future)
      id shouldBe await(original.future)
      val render = cell.attachedManager.snapshot
      val queued = cell.manager.write[Byte](Id("1_2"), 3)(using b => Array(b))
      List(edit, render, queued).foreach(_.isCompleted shouldBe false)
      intercept[StateRepository.Rejected](await(cell.manager.delete(Id.TopLevel))).reason shouldBe Rejection.Capacity
      f.lease.metrics.capacityRefusals shouldBe 1L
      f.lease.metrics.uncertainOutcomes shouldBe 1L
      reply.success(await(f.client.cancel(id)))
      if (applied) await(edit)
      else intercept[StateRepository.Rejected](await(edit)).reason shouldBe Rejection.Cancelled
      await(render).apply[Byte](Id.TopLevel)(using _.headOption) shouldBe Some(if (applied) 2.toByte else 1.toByte)
      await(queued)
      f.lease.metrics.uncertainOutcomes shouldBe 1L
      await(cell.manager.read[Byte](Id("1_2"))(using _.headOption)) shouldBe Some(3.toByte)
      scope.finish()
      f.release.run()
      f.lease.close()
    }
  }

  for (phase <- List("delete", "receipt", "overflow", "lost read")) {
    "An unconfirmed component" should s"release just its view on $phase failure, ignoring a late reply" in {
      val f = new Fixture(start = Long.MaxValue - 10.millis.toNanos)
      val entered = Promise[Unit]()
      val resume = Promise[Result]()
      val pages = new StateRepository[Future] {
        export f.client.{limits, admit, resolve, expiredCandidates}
        def read(owner: Owner, revision: Option[Long]) =
          if (phase == "lost read") Future.successful(ReadResult.Lost) else f.client.read(owner, revision)
        def commit(id: OperationId): Future[Result] =
          if (phase == "receipt") Future.failed(new java.io.IOException("no reply"))
          else { entered.success(()); resume.future }
        def cancel(id: OperationId): Future[Result] = { entered.success(()); resume.future }
      }
      val views = f.open(config = f.settings.copy(maxComponentEdits = 1), pages = pages)
      val bad = new f.Scope(views, f.fresh())
      val healthy = new f.Scope(views, f.fresh("healthy"))
      f.acquire.run()
      f.acquire.run()
      // Both offers are delivered asynchronously. Finish the healthy handoff
      // before advancing the clock beyond the acquisition deadline.
      val healthyView = healthy.view
      val manager = bad.view.cell.attachedManager
      val drain = manager.componentEdits.get
      val stopped = Promise[Throwable]()
      drain.observe(() => fail("unexpected refresh"), error => { stopped.success(error); () })
      def cleanup(): Future[Unit] = {
        val result = Promise[Unit]()
        drain.enqueue(manager.deleteComponent(Id("1_2")), deleting = true)(r => result.complete(r.toTry))
        result.future
      }
      val pending = phase match {
        case "lost read" => manager.snapshot
        case "receipt" => manager.delete(Id("1_2"))
        case _ => cleanup()
      }
      if (phase != "lost read") {
        await(entered.future)
        f.now = 49
        bad.view.live shouldBe true
        if (phase == "overflow")
          intercept[StateRepository.Rejected](await(cleanup())).reason shouldBe Rejection.Capacity
        else {
          f.now = 50
          if (phase == "receipt") f.tick()
        }
      }
      bad.view.live shouldBe false
      val cause = await(stopped.future)
      if (phase == "delete" || phase == "receipt") cause shouldBe a[TimeoutException]
      if (phase == "receipt") lostBy(bad.view, pending) else await(pending.failed)
      if (phase == "receipt") f.lease.metrics.staleOperations shouldBe 1L
      if (phase == "overflow") StorageCounts.read(f.lease.metrics) shouldBe StorageCounts(capacity = 1, pending = 1)
      f.release.run()
      f.writes.commands shouldBe Vector(Release(bad.view.cell.owner, Discard))
      resume.success(Changed(2))
      healthyView.live shouldBe true
      f.lease.current shouldBe Some(f.epoch)
      bad.finish()
      healthy.finish()
      f.release.run()
      f.lease.close()
    }
  }

  "An early finalizer" should "request one refresh and deny a late success for the same receipt" in {
    val f = new Fixture()
    val finalizeEdit = Promise[() => Future[Unit]]()
    val armed = new AtomicBoolean()
    val effect = new Effect[Future] {
      export Effect.futureEffect.{blocking, delay, fail, flatMap, fork, fromTry, map, never, promise, promiseF, pure,
        recover, recoverF, run, runAsync, sequence, start, toFuture, uncancelable, unit}
      override def guarantee[A](task: Future[A])(finalizer: => Future[Unit]): Future[A] = {
        if (armed.compareAndSet(true, false)) finalizeEdit.success(() => finalizer)
        task
      }
    }
    val answer = Promise[Result]()
    val lookup = Promise[OperationId]()
    val pages = new StateRepository[Future] {
      export f.client.{limits, admit, read, resolve, expiredCandidates}
      def commit(id: OperationId): Future[Result] = {
        await(f.client.commit(id)) shouldBe Changed(2)
        Future.failed(new java.io.IOException("no reply"))
      }
      def cancel(id: OperationId): Future[Result] = { lookup.success(id); answer.future }
    }
    val scope = new f.Scope(f.open(effect = effect, pages = pages), f.fresh())
    f.acquire.run()
    val manager = scope.view.cell.attachedManager
    val refreshed = Promise[Unit]()
    manager.componentEdits.get.observe(() => refreshed.success(()), error => refreshed.failure(error))
    armed.set(true)
    val write = manager.write[Byte](Id.TopLevel, 2)(using b => Array(b))
    val id = await(lookup.future)
    await(await(finalizeEdit.future)())
    refreshed.isCompleted shouldBe false
    answer.success(await(f.client.cancel(id)))
    intercept[StateRepository.Rejected](await(write)).reason shouldBe Rejection.Cancelled
    await(refreshed.future)
    await(manager.read[Byte](Id.TopLevel)(using _.headOption)) shouldBe Some(2.toByte)
    val released = scope.view.release(Discard)
    f.release.run()
    await(released)
    scope.finish()
    f.lease.close()
  }

  private def deliverOn(worker: Worker): Effect[Future] =
    new Effect[Future] {
      export Effect.futureEffect.{blocking, delay, fail, flatMap, fork, fromTry, map, never, promiseF, pure,
        recover, recoverF, run, runAsync, sequence, start, toFuture, uncancelable, unit}
      def promise[A](register: Effect.Promise[A] => Unit): Future[A] =
        Effect.futureEffect.promise[A](resume => register(answer => worker.executor.execute(() => resume(answer))))
    }

  "A reconciled write" should "count retirement after settlement but before delivery once" in {
    val f = new Fixture()
    val replies = new Worker
    val pages = new StateRepository[Future] {
      export f.client.{limits, admit, read, resolve, expiredCandidates, cancel}
      def commit(id: OperationId): Future[Result] = {
        await(f.client.commit(id)) shouldBe Changed(2)
        Future.failed(new java.io.IOException("no reply"))
      }
    }
    val scope = new f.Scope(f.open(effect = deliverOn(replies), pages = pages), f.fresh())
    f.acquire.run()
    replies.run() // Claim.
    val edit = scope.view.cell.manager.write[Byte](Id.TopLevel, 2)(using b => Array(b))
    replies.run() // Edit turn.
    val receipt = replies.take()
    scope.finish()
    f.release.run()
    StorageCounts.read(f.lease.metrics) shouldBe StorageCounts(uncertain = 1)
    receipt.run()
    lostBy(scope.view, edit)
    StorageCounts.read(f.lease.metrics) shouldBe StorageCounts(uncertain = 1, stale = 1)
    f.lease.close()
  }

  private def observedBy(observers: Worker): Effect[Future] =
    new Effect[Future] {
      export Effect.futureEffect.{blocking, delay, fail, flatMap, fork, fromTry, map, never, promise, promiseF, pure,
        recover, recoverF, run, sequence, start, toFuture, uncancelable, unit}
      def runAsync[A](task: Future[A])(callback: Effect.Promise[A]): Unit =
        task.onComplete(result => callback(result.toEither))(observers.executor)
    }

  "A receipt lookup" should "retry on a tick and stop charging time when the cell accepts the answer" in {
    val f = new Fixture()
    // Pause just the runAsync observer. The cell publishes a valid receipt
    // and wakes its waiters before the effect runtime returns control.
    val observers = new Worker
    val effect = observedBy(observers)
    val ids = new java.util.concurrent.ConcurrentLinkedQueue[OperationId]()
    val pages = new StateRepository[Future] {
      export f.client.{limits, admit, read, resolve, expiredCandidates}
      def commit(id: OperationId): Future[Result] = {
        await(f.client.commit(id)) shouldBe Changed(2)
        Future.failed(new java.io.IOException("no reply"))
      }
      def cancel(id: OperationId): Future[Result] = {
        ids.add(id)
        if (ids.size() == 1) Future.failed(new CallError()) else f.client.cancel(id)
      }
    }
    val scope = new f.Scope(f.open(effect = effect, pages = pages), f.fresh())
    f.acquire.run()
    val cell = scope.view.cell
    val write = cell.manager.write[Byte](Id.TopLevel, 2)(using b => Array(b))
    observers.run()
    val id = cell.uncertain.get
    intercept[StateRepository.Rejected](await(cell.reconcile(id))).reason shouldBe Rejection.Stale
    f.lease.metrics.staleOperations shouldBe 1L
    ids.size() shouldBe 1
    f.now = 15
    f.tick()
    f.renew.run()
    val callback = observers.take()
    await(write)
    cell.uncertain shouldBe None
    f.now = 50
    scope.view.live shouldBe true
    ids.toArray.toList shouldBe List(id, id)
    callback.run()
    scope.finish()
    f.release.run()
    f.lease.close()
  }

  for (ending <- List("release", "shutdown")) {
    "A component drain" should s"count a new edit refused after $ending exactly once" in {
      val f = new Fixture()
      val scope = new f.Scope(f.open(), f.fresh())
      f.acquire.run()
      val drain = scope.view.cell.attachedManager.componentEdits.get
      val started = Promise[Unit]()
      val held = Promise[Unit]()
      val waiting = Promise[Unit]()
      drain.enqueue({ started.success(()); held.future }, deleting = false)(r => waiting.complete(r.toTry))
      await(started.future)
      if (ending == "shutdown") f.lease.close()
      scope.finish()
      if (ending == "release") f.release.run()
      lostBy(scope.view, waiting.future)
      held.success(())
      f.lease.metrics.staleOperations shouldBe 0L
      val result = Promise[Unit]()
      drain.enqueue(fail("ran a retired edit"), deleting = false)(r => result.complete(r.toTry))
      lostBy(scope.view, result.future)
      f.lease.metrics.staleOperations shouldBe 1L
      f.lease.close()
    }
  }

  "A component baseline" should "allow a later load after a codec failure and recheck the guard on each job" in {
    val f = new Fixture()
    val scope = new f.Scope(f.open(config = f.settings.copy(maxQueued = 0)), f.fresh())
    f.acquire.run()
    var checked = 0
    given spoonbill.state.StateDeserializer[Byte] = _.headOption
    val guarded = new spoonbill.state.GuardedStateManager[Future, Byte](scope.view.cell.attachedManager, _ => {
      checked += 1
      Future.unit
    })
    val child = Id("1_2")
    // Even a serializer throwing the same error as a busy store cannot
    // ask the component drain to rerun application code.
    val failed = new StateRepository.Rejected(Rejection.Capacity)
    def submit(edit: => Future[Unit], deleting: Boolean): Future[Unit] = {
      val result = Promise[Unit]()
      guarded.componentEdits.get.enqueue(edit, deleting)(r => result.complete(r.toTry))
      result.future
    }
    await(submit(guarded.writeComponent[Byte](child, 2)(using _ => throw failed), false).failed) shouldBe failed
    await(submit(guarded.writeComponent[Byte](child, 3)(using b => Array(b)), false))
    await(submit(guarded.deleteComponent(child), true))
    checked shouldBe 3
    scope.view.live shouldBe true
    await(guarded.closeAndDrain())
    scope.finish()
    f.release.run()
    f.lease.close()
  }

  for (scenario <- List("retry", "newer write", "deadline")) {
    it should s"keep its first encoding and respect a competing write or expiry ($scenario)" in {
      val f = new Fixture()
      val observers = new Worker
      val child = Id("1_2")
      var attempts = 0
      val pages = new StateRepository[Future] {
        export f.client.{limits, commit, cancel, read, resolve, expiredCandidates}
        def admit(command: Command) = command match {
          case Write(_, _, `child`, bytes) if bytes == Vector[Byte](2) =>
            attempts += 1
            if (attempts == 1) Future.successful(Left(Rejection.Capacity))
            else f.client.admit(command)
          case _ => f.client.admit(command)
        }
      }
      val scope = new f.Scope(f.open(effect = observedBy(observers), pages = pages), f.fresh())
      f.acquire.run()
      val manager = scope.view.cell.attachedManager
      val components = new spoonbill.internal.ComponentOwnership[Future](manager,
        new spoonbill.internal.TimerTestSupport.Reports, ExecutionContext.global)
      var encodings = 0
      val buffer = Array[Byte](2)
      val baseline = components.writeLoaded[Byte](child, 2)(using _ => { encodings += 1; buffer })
      observers.run()
      baseline.isCompleted shouldBe false
      attempts shouldBe 1
      buffer(0) = 4
      if (scenario == "newer write") await(manager.write[Byte](child, 3)(using b => Array(b)))
      f.now = if (scenario == "deadline") 50 else 15
      f.tick()
      f.renew.run()
      if (scenario == "deadline") {
        intercept[StateRepository.Rejected](await(baseline)).reason shouldBe Rejection.Capacity
        val later = components.writeLoaded[Byte](child, 5)(using b => Array(b))
        observers.run()
        await(later)
      } else {
        observers.run()
        await(baseline)
      }
      val expected = if (scenario == "deadline") 5 else if (scenario == "newer write") 3 else 2
      await(manager.read[Byte](child)(using _.headOption)) shouldBe Some(expected.toByte)
      attempts shouldBe (if (scenario == "retry") 2 else 1)
      encodings shouldBe 1
      scope.view.live shouldBe true
      scope.finish()
      f.release.run()
      f.lease.close()
    }
  }

  for (denied <- List(false, true)) {
    "A guarded delete" should s"check authority again after an expired command (denied=$denied)" in {
      val f = new Fixture()
      val observers = new Worker
      val first = Promise[OperationId]()
      var admissions = 0
      val pages = new StateRepository[Future] {
        export f.client.{limits, cancel, read, resolve, expiredCandidates}
        def admit(command: Command) = {
          admissions += 1
          f.client.admit(command)
        }
        def commit(id: OperationId) = {
          if (first.trySuccess(id)) f.storeTime = f.limits.commitWithin.value
          f.client.commit(id)
        }
      }
      val scope = new f.Scope(f.open(effect = observedBy(observers), pages = pages), f.fresh(), keep)
      f.acquire.run()
      val owner = scope.view.cell.owner
      var checks = 0
      given spoonbill.state.StateDeserializer[Byte] = _.headOption
      val guarded = new spoonbill.state.GuardedStateManager[Future, Byte](scope.view.cell.attachedManager, _ => {
        checks += 1
        if (denied && checks > 1) Future.failed(new spoonbill.server.SessionAccessDenied) else Future.unit
      })
      val done = Promise[Unit]()
      guarded.componentEdits.get.enqueue(guarded.deleteComponent(Id("1_2")), deleting = true)(r => done.complete(r.toTry))
      observers.run()
      await(f.client.resolve(await(first.future))) shouldBe Rejected(Rejection.Expired)
      done.isCompleted shouldBe false
      f.now = 15
      f.tick()
      observers.run()
      checks shouldBe 2
      if (denied) {
        await(done.future.failed) shouldBe a[spoonbill.server.SessionAccessDenied]
        scope.view.live shouldBe false
        admissions shouldBe 1
      } else {
        await(done.future)
        scope.view.live shouldBe true
        admissions shouldBe 2
      }
      scope.finish()
      f.release.run()
      f.writes.commands shouldBe Vector(Release(owner, if (denied) Discard else keep))
      f.lease.close()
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

  it should "reject a foreign page before dispatching any work" in {
    val f = new Fixture()
    val page = f.fresh().copy(store = StoreId(new java.util.UUID(0, 0)))
    await(f.open().claim(page, Discard)(_ => fail("foreign page"))) shouldBe Left(Rejection.Stale)
    f.lease.metrics.staleOperations shouldBe 1L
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
      f.tick() // A renewal is queued, but the ownership call stops the epoch first.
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
      f.lease.metrics.renewalFailures shouldBe 0L
      broken.commands should have size 1
    }
  }

  for (phase <- List("read", "admission", "commit", "receipt"); synchronous <- List(true, false)) {
    "A page repository" should s"stop every view on invalid authority at $phase (synchronous=$synchronous)" in {
      val f = new Fixture()
      val error = new CallError(invalidatesLease = true)
      val entered = Promise[Unit]()
      val reply = Promise[Nothing]()
      val failures = new AtomicInteger()
      val commits = new AtomicInteger()
      def broken(): Future[Nothing] = {
        failures.incrementAndGet()
        if (synchronous) throw error
        entered.trySuccess(())
        reply.future
      }
      val pages = new StateRepository[Future] {
        export f.client.{limits, resolve, expiredCandidates}
        def read(owner: Owner, revision: Option[Long]) =
          if (phase == "read") broken() else f.client.read(owner, revision)
        def admit(command: Command) =
          if (phase == "admission") broken() else f.client.admit(command)
        def commit(id: OperationId): Future[Result] = {
          commits.incrementAndGet()
          await(f.client.commit(id)) shouldBe Changed(2)
          if (phase == "commit") broken() else Future.failed(new java.io.IOException("no reply"))
        }
        def cancel(id: OperationId) = broken()
      }
      val observers = new Worker
      val views = f.open(pages = pages, effect = observedBy(observers))
      val writer = new f.Scope(views, f.fresh())
      val other = new f.Scope(views, f.fresh("other"))
      f.acquire.run()
      f.acquire.run()
      other.view.live shouldBe true
      val edit = writer.view.cell.attachedManager.write[Byte](Id.TopLevel, 2)(using b => Array(b))
      if (!synchronous) {
        await(entered.future)
        other.view.live shouldBe true
        reply.failure(error)
      }
      // The receipt observer can be arbitrarily late. The cell must fence
      // the epoch before waking the writer or delivering that callback.
      if (phase == "receipt") {
        val observer = observers.take()
        other.view.live shouldBe false
        observer.run()
        lost(edit)
      } else await(edit.failed) should be theSameInstanceAs error
      writer.view.live shouldBe false
      other.view.live shouldBe false
      lost(other.view.cell.manager.snapshot)
      await(f.lease.termination.failed) should be theSameInstanceAs error
      failures.get() shouldBe 1
      commits.get() shouldBe (if (phase == "receipt") 2 else if (phase == "commit") 1 else 0)
      writer.finish()
      other.finish()
    }
  }

  it should "keep the epoch live when a codec throws the same failure as an invalid store" in {
    val f = new Fixture()
    val scope = new f.Scope(f.open(), f.fresh())
    f.acquire.run()
    val manager = scope.view.cell.attachedManager
    val error = new CallError(invalidatesLease = true)
    await(manager.read[Byte](Id.TopLevel)(using _ => throw error).failed) should be theSameInstanceAs error
    await(manager.write[Byte](Id.TopLevel, 2)(using _ => throw error).failed) should be theSameInstanceAs error
    StorageCounts.read(f.lease.metrics) shouldBe StorageCounts()
    val oversized = manager.write[Byte](Id.TopLevel, 2)(using _ => new Array[Byte](f.limits.bytesPerPage + 1))
    intercept[StateRepository.Rejected](await(oversized)).reason shouldBe Rejection.Capacity
    StorageCounts.read(f.lease.metrics) shouldBe StorageCounts(capacity = 1)
    await(manager.read[Byte](Id.TopLevel)(using _.headOption)) shouldBe Some(1.toByte)
    scope.view.live shouldBe true
    scope.finish()
    f.release.run()
    f.lease.close()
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

  it should "count a lost verification reply after setup expiry has released the owner" in {
    val f = new Fixture()
    val in = new f.Repository {
      override def read(owner: Owner, revision: Option[Long]) = {
        f.now = 40
        f.lease.current shouldBe Some(f.epoch)
        f.release.run()
        super.read(owner, revision)
      }
    }
    val scope = new f.Scope(f.open(in), f.fresh())
    f.acquire.run()
    await(scope.result) shouldBe Left(Rejection.Expired)
    StorageCounts.read(f.lease.metrics) shouldBe StorageCounts(stale = 1)
    f.lease.close()
  }

  for (phase <- List("before take", "claim", "guard")) {
    it should s"count the lost view once when the lease expires during handoff ($phase)" in {
      val guarded = phase == "guard"
      val f = new Fixture(namespace = if (guarded) Namespace.Guarded else Namespace.Unguarded)
      val replies = new Worker
      val views = f.open(effect = deliverOn(replies))
      val page = f.fresh()
      val task = if (guarded) {
        val handle = views.guarded(page, keep)
        f.acquire.run()
        replies.run()
        await(handle).get.acquire()
      } else views.claim(page, keep)(_ => fail("late handoff entered setup"))
      f.acquire.run()
      // The first two lease checks register the cell and accept the offer.
      // Expire before either check, or on the last check before use.
      var liveChecks = if (phase == "before take") 0 else 2
      f.clock = () => if (liveChecks == 0) 95L else { liveChecks -= 1; 0L }
      replies.run()
      await(task) shouldBe Left(Rejection.Lost)
      StorageCounts.read(f.lease.metrics) shouldBe StorageCounts(stale = 1, renewalsFailed = 1)
      f.lease.close()
    }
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
    f.lease.metrics.capacityRefusals shouldBe 1L
    f.acquire.refuse = false
    val scope = new f.Scope(views, page)
    f.acquire.run()
    f.reads.commands shouldBe empty
    f.acquire.run()
    f.release.refuse = true
    val released = scope.view.release(Discard)
    f.release.run()
    f.writes.commands shouldBe empty
    f.lease.metrics.capacityRefusals shouldBe 2L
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
    f.lease.metrics.capacityRefusals shouldBe 1L
    f.lease.metrics.pendingReleases shouldBe 1L
    val done = second.view.release(Discard)
    f.lease.metrics.pendingReleases shouldBe 2L
    f.release.run()
    await(done)
    f.lease.metrics.pendingReleases shouldBe 1L
    waiting.isCompleted shouldBe false
    f.release.size shouldBe 0
    attempts shouldBe 2
    f.now = 15
    f.tick()
    f.release.run()
    await(waiting)
    out.commands shouldBe Vector(Release(second.view.cell.owner, Discard), Release(first.view.cell.owner, keep))
    f.lease.metrics.pendingReleases shouldBe 0L
    first.finish()
    second.finish()
    f.lease.close()
  }

  it should "count two capacity refusals for distinct release ids on the same view" in {
    val f = new Fixture()
    val out = new f.Repository {
      override def commit(id: OperationId): Result =
        if (commits.size < 2) {
          commits :+= id
          Rejected(Rejection.Capacity)
        } else super.commit(id)
    }
    val scope = new f.Scope(f.open(out = out), f.fresh())
    f.acquire.run()
    val released = scope.view.release(Discard)
    f.release.run()
    for (time <- List(15L, 30L)) {
      f.now = time
      f.tick()
      f.release.run()
    }
    await(released)
    out.commits.distinct should have size 3
    StorageCounts.read(f.lease.metrics) shouldBe StorageCounts(capacity = 2)
    scope.finish()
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
    f.lease.metrics.uncertainOutcomes shouldBe 4L
    f.lease.metrics.pendingReleases shouldBe 1L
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
    f.lease.metrics.renewalFailures shouldBe 0L
    f.release.run()
    out.commits should have size 4
    scope.finish()
    f.lease.metrics.pendingReleases shouldBe 0L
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
    StorageCounts.read(f.lease.metrics) shouldBe StorageCounts(stale = 1)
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
      StorageCounts.read(f.lease.metrics) shouldBe StorageCounts(capacity = 1)
      if (f.renew.size > 0) f.renew.run()
      if (f.acquire.size > 0) f.acquire.run()
      StorageCounts.read(f.lease.metrics) shouldBe StorageCounts(capacity = 1)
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
      StorageCounts.read(f.lease.metrics) shouldBe StorageCounts(capacity = 1)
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
      StorageCounts.read(f.lease.metrics) shouldBe StorageCounts()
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
