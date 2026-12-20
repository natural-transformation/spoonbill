package spoonbill.state.ownership

import avocet.Id
import java.util.concurrent.Executors
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.concurrent.{Await, ExecutionContext, Future, Promise}
import scala.concurrent.duration.*
import spoonbill.Qsid
import spoonbill.effect.{Effect, Reporter}
import StorageProtocol.*
import StorageProtocol.Command.*
import StorageProtocol.Result.*

/** Run the same ownership boundaries with each runtime's native cancellation. */
abstract class RemoteOwnershipCancellationChecks[F[_]] extends AnyFlatSpec with Matchers {
  protected given effect: Effect[F]
  protected def start(task: F[Unit]): F[F[Unit]]

  private def await[A](future: Future[A]): A = Await.result(future, 30.seconds)
  private def runTask[A](task: F[A]): A = await(effect.toFuture(task))
  private def worker() = ExecutionContext.fromExecutorService(Executors.newSingleThreadExecutor())

  private class BlockingRepository(store: InMemoryStateRepository) extends GuardedRepository {
    private val backend = store.client[Future]
    def observe(lease: Lease, page: PageRef) = store.observe(lease, page)
    def limits = store.limits
    def admit(command: Command) = await(backend.admit(command))
    def cancel(id: OperationId) = await(backend.cancel(id))
    def resolve(id: OperationId) = await(backend.resolve(id))
    def read(owner: Owner, revision: Option[Long]) = await(backend.read(owner, revision))
    def expiredCandidates(limit: Int) = await(backend.expiredCandidates(limit))
    def commit(id: OperationId): Result = await(backend.commit(id))
    def renderRejection(token: RenderToken, published: Boolean) = store.renderRejection(token, published)
  }

  "A cancelled poll" should "leave the remote view live until idle and release its exact owner before teardown" in {
    import avocet.dsl.*
    import avocet.dsl.html.{start as _, *}
    import java.util.concurrent.{LinkedBlockingQueue, TimeUnit}
    import spoonbill.Extension
    import spoonbill.data.Bytes
    import spoonbill.effect.{Scheduler, Stream}
    import spoonbill.server.{buildSpoonbillService, SpoonbillServiceConfig}
    import spoonbill.server.internal.services.{RenderReference, SessionsService}
    import spoonbill.state.javaSerialization.*
    import spoonbill.web.{PathAndQuery, Request}

    val limits = Limits(Millis(100), Millis(50), Millis(20), Millis(30), 1, 1, 1, 32, 4, 4096,
      renewals = 12, releases = 6)
    val db = new InMemoryStateRepository(limits, () => 0L)
    val backend = new BlockingRepository(db)
    val release = Promise[Result]()
    val teardown = Promise[Int]()
    val finish = Promise[Unit]()
    val releases = new BlockingRepository(db) {
      override def commit(id: OperationId): Result = {
        val result = super.commit(id)
        release.success(result)
        result
      }
    }
    val timer = new InMemoryLease.Timer {
      def every(period: Millis)(tick: () => Unit): () => Unit = () => ()
    }
    val arms = new LinkedBlockingQueue[() => F[Unit]]()
    def nextArm() = Option(arms.poll(30, TimeUnit.SECONDS)).getOrElse(fail("No idle timer"))
    val idle = new SessionsService.IdleTiming[F] {
      def unsafeScheduleOnce(delay: FiniteDuration)(job: => F[Unit]): Scheduler.JobHandler[F, Unit] =
        fail("Unexpected synchronous idle timer")
      def scheduleOnce(delay: FiniteDuration)(job: => F[Unit]): F[Scheduler.JobHandler[F, Unit]] = effect.delay {
        arms.add(() => job)
        new Scheduler.JobHandler[F, Unit] {
          def unsafeCancel(): Unit = ()
          def cancel() = effect.unit
          def result = effect.never[Unit]
        }
      }
    }
    val config = SpoonbillServiceConfig[F, Int, Unit](
      stateLoader = (_, _) => fail("Unexpected loader"),
      document = state => Html(body(p(s"count $state"))),
      extensions = List(Extension.pure[F, Int, Unit]("view") { _ =>
        Extension.Handlers[F, Int, Unit](onDestroy = state => effect.promise { complete =>
          teardown.success(state)
          finish.future.onComplete(answer => complete(answer.toEither))(ExecutionContext.global)
        })
      })
    )(ExecutionContext.global)
    val qsid = Qsid.of("device", "session")
    val executors = List.fill(5)(worker())
    val workers = RemotePageStore.Workers(executors(0), executors(1), executors(2), executors(3), executors(4))
    val clients = RemotePageStore.Clients[F](backend, backend, backend, backend, releases, db.client[F])
    val settings = RemotePageStore.Settings(RemoteLease.Settings(Millis(5), Millis(5)),
      RemoteRender.Settings(1, Millis(40), 1), RemoteOwnership.Settings(1, 1, Millis(40), Millis(40)))
    val pages = RemotePageStore.open(clients, workers, settings, timer, config.reporter, nanoTime = () => 0L)(identity)
    try {
      val lease = await(pages.registration)
      val service = buildSpoonbillService(config, Some(pages), Some(idle))
      val page = runTask(pages.renderLoaded(qsid.viewKey, Millis(50))(effect.pure(7))(
        (ref, _) => effect.pure(ref))).toOption.get
      def poll(seen: Int) = {
        val uri = PathAndQuery.fromString(
          s"/bridge/long-polling/session/subscribe?page=34b15d4d-a152-44b2-a0db-be6b4b1f0042&seen=$seen"
        ).withParam(RenderReference.Parameter, RenderReference.encode(qsid, page))
        service.http(Request(Request.Method.Get, uri, Nil, None, Stream.empty, Some("deviceId=device")))
      }
      val first = runTask(poll(0))
      first.header("spoonbill-frame") shouldBe Some("1")
      runTask(first.body.fold(Bytes.empty)(_ ++ _))
      nextArm()
      nextArm()
      val interrupt = runTask(start(effect.map(poll(1))(_ => ())))
      val expire = nextArm()
      runTask(interrupt)
      db.acquire(Claim(lease, page, Retention.Discard)) shouldBe Rejected(Rejection.AlreadyOwned)
      release.isCompleted shouldBe false
      teardown.isCompleted shouldBe false

      runTask(expire())
      await(teardown.future) shouldBe 7
      await(release.future) shouldBe Released
      db.acquire(Claim(lease, page, Retention.Discard)) shouldBe Rejected(Rejection.Missing)
      pages.termination.isCompleted shouldBe false
    } finally {
      finish.trySuccess(())
      pages.close()
      executors.foreach(_.shutdown())
    }
  }

  for (phase <- List("before the reserve reply", "during load", "during build",
                     "before the publish commit", "before the publish reply")) {
    "Cancelling a remote render" should s"settle the exact reservation $phase" in {
      val policy = Limits(Millis(100), Millis(50), Millis(20), Millis(30), 1, 1, 1, 16, 1, 16)
      val store = new InMemoryStateRepository(policy, () => 0L)
      val pageKey = Qsid.of("device", "page").viewKey
      val reserved = Promise[RenderToken]()
      val publishing = Promise[OperationId]()
      val paused = Promise[Unit]()
      val resume = Promise[Unit]()
      val cancelled = Promise[(OperationId, Result)]()
      val aborted = Promise[Unit]()
      val loaded = Promise[Unit]()
      val built = Promise[Unit]()
      val delivered = Promise[Unit]()

      def hold(): Unit = {
        paused.success(())
        Await.result(resume.future, 90.seconds)
      }
      val primary = new BlockingRepository(store) {
        override def admit(command: Command) = {
          val ticket = super.admit(command)
          if (command.isInstanceOf[Publish]) ticket.foreach(publishing.success)
          ticket
        }
        override def commit(id: OperationId): Result = {
          if (phase == "before the publish commit" && publishing.isCompleted) hold()
          val result = super.commit(id)
          result match {
            case Reserved(token) =>
              reserved.success(token)
              if (phase == "before the reserve reply") hold()
            case Published(_) if phase == "before the publish reply" => hold()
            case _ => ()
          }
          result
        }
      }
      val cleanup = new BlockingRepository(store) {
        override def cancel(id: OperationId) = {
          val result = super.cancel(id)
          cancelled.success(id -> result)
          result
        }
        override def commit(id: OperationId): Result = {
          val result = super.commit(id)
          if (result == Released) aborted.success(())
          result
        }
      }
      val control = worker()
      val rendering = worker()
      val retiring = worker()
      val timer = new InMemoryLease.Timer {
        def every(period: Millis)(tick: () => Unit): () => Unit = () => ()
      }
      val lease = RemoteLease.start(new BlockingRepository(store), RemoteLease.Settings(Millis(5), Millis(5)),
        timer, control, nanoTime = () => 0L)
      try {
        val epoch = await(lease.registration)
        val renders = new RemoteRender[F](lease, primary, cleanup, rendering, retiring,
          RemoteRender.Settings(2, Millis(40), 2), Reporter.PrintReporter)
        def stage[A](name: String, entered: Promise[Unit], value: A): F[A] = {
          entered.success(())
          if (phase == name) { paused.success(()); effect.never[A] }
          else effect.pure(value)
        }
        val request = renders.renderLoaded[Byte, PageRef](pageKey, Millis(5))(
          stage("during load", loaded, 1.toByte)
        )((page, _) => stage("during build", built, page))(using value => Array(value))
        val interrupt = runTask(start(effect.map(request) { _ => delivered.success(()); () }))
        await(paused.future)
        val original = await(reserved.future)
        runTask(interrupt)

        // Settle without the blocked worker. Its late answer must leave
        // the successor intact or preserve an already committed publication.
        val published = phase == "before the publish reply"
        if (phase == "before the reserve reply")
          await(cancelled.future) shouldBe (original.reservation -> Reserved(original))
        val submitted = published || phase == "before the publish commit"
        if (submitted) {
          val expected = if (published) Published(original.page) else Rejected(Rejection.Cancelled)
          await(cancelled.future) shouldBe (await(publishing.future) -> expected)
        }
        val page = if (published) original.page else {
          await(aborted.future)
          val next = store.reserve(epoch, pageKey).asInstanceOf[Reserved].render
          store.publish(next, Vector[Byte](2), Millis(5)) shouldBe Published(next.page)
          next.page
        }
        resume.success(())
        await(Future(())(rendering))
        await(Future(())(retiring))
        val claim = store.acquire(Claim(epoch, page, Retention.Discard)).asInstanceOf[Claimed]
        val bytes = if (published) Vector[Byte](1) else Vector[Byte](2)
        cleanup.read(claim.owner, None) shouldBe ReadResult.Snapshot(claim.revision, Map(Id.TopLevel -> bytes))
        loaded.isCompleted shouldBe (phase != "before the reserve reply")
        built.isCompleted shouldBe (submitted || phase == "during build")
        publishing.isCompleted shouldBe submitted
        delivered.isCompleted shouldBe false
        lease.current shouldBe Some(epoch)
      } finally {
        resume.trySuccess(())
        lease.close()
        List(control, rendering, retiring).foreach(_.shutdownNow())
      }
    }
  }

  for (during <- List("acquisition", "confirmation")) {
    "Cancelling a guarded setup" should s"settle the original owner while its $during reply is blocked" in {
      val limits = Limits(Millis(100), Millis(5), Millis(20), Millis(30), 1, 1, 1, 16, 1, 16,
        namespace = Namespace.Guarded)
      val store = new InMemoryStateRepository(limits, () => 0L)
      val committed = Promise[Unit]()
      val resume = Promise[Unit]()
      val released = Promise[Unit]()
      val control = worker()
      val acquisitions = worker()
      val releases = worker()
      val repository = new BlockingRepository(store) {
        override def commit(id: OperationId): Result = {
          val result = super.commit(id)
          if (result == Released) released.success(())
          if ((during == "acquisition" && result.isInstanceOf[Claimed]) ||
              (during == "confirmation" && result == Confirmed)) {
            committed.success(())
            Await.result(resume.future, 90.seconds)
          }
          result
        }
      }
      val timer = new InMemoryLease.Timer {
        def every(period: Millis)(tick: () => Unit): () => Unit = () => ()
      }
      val lease = RemoteLease.start(repository, RemoteLease.Settings(Millis(5), Millis(5)), timer, control,
        nanoTime = () => 0L)
      try {
        val epoch = await(lease.registration)
        val token = store.reserve(epoch, Qsid.of("device", "page").viewKey).asInstanceOf[Reserved].render
        store.publish(token, Vector[Byte](1), Millis(5)) shouldBe Published(token.page)
        val views = new RemoteOwnership[F](lease, store.client[F], repository, repository, acquisitions, releases,
          RemoteOwnership.Settings(1, 1, Millis(20), Millis(20)))
        val guard = runTask(views.guarded(token.page, Retention.KeepFor(Millis(5)))).get
        val setup = effect.flatMap(guard.acquire(reconstruct = true)) {
          case Right(_) => effect.map(guard.confirmReconstruction())(_ => ())
          case Left(reason) => effect.fail[Unit](new StateRepository.Rejected(reason))
        }
        val interrupt = runTask(start(effect.guarantee(setup)(guard.release())))
        await(committed.future)
        runTask(interrupt)
        await(released.future)
        runTask(guard.live) shouldBe false
        resume.success(())
        await(Future(())(acquisitions))
        if (during == "acquisition")
          store.reserve(epoch, token.page.key) shouldBe a[Reserved]
        else repository.observe(epoch, token.page) shouldBe Some(GuardedSource.Recovery(1))
      } finally {
        resume.trySuccess(())
        lease.close()
        List(control, acquisitions, releases).foreach(_.shutdownNow())
      }
    }
  }

  private final class InterruptedEdit(pages: StateRepository[F]) extends StateRepository[F] {
    export pages.{limits, admit, read, resolve, expiredCandidates}
    private val held = Promise[(OperationId, Result, Effect.Promise[Result])]()
    private val reconciled = Promise[(OperationId, Result)]()

    def commit(id: OperationId): F[Result] = effect.flatMap(pages.commit(id)) { receipt =>
      if (held.isCompleted) effect.pure(receipt)
      else effect.promise[Result](resume => { held.success((id, receipt, resume)); () })
    }

    def cancel(id: OperationId): F[Result] = effect.map(pages.cancel(id)) { receipt =>
      reconciled.success(id -> receipt)
      receipt
    }

    def check(view: RemoteOwnership.View[F]): Unit = {
      val manager = view.cell.attachedManager
      val refresh = Promise[Unit]()
      manager.componentEdits.get.observe(() => refresh.success(()), error => refresh.failure(error))
      def write(value: Byte) = manager.write(Id.TopLevel, value)(using byte => Array(byte))
      def current = runTask(manager.snapshot).apply[Byte](Id.TopLevel)(using _.headOption)
      val interrupt = runTask(start(write(2)))
      val (id, receipt, resume) = await(held.future)
      try {
        receipt shouldBe Changed(2L)
        reconciled.isCompleted shouldBe false
        // Only the writer is cancelled. No caller catches Uncertain or requests reconciliation.
        runTask(interrupt)
        await(reconciled.future) shouldBe (id -> receipt)
        current shouldBe Some(2.toByte)
        await(refresh.future)
        runTask(write(3))
      } finally resume(Right(receipt))
      current shouldBe Some(3.toByte)
      view.live shouldBe true
    }
  }

  for (phase <- List("before dispatch", "before the claim reply", "with cancellation queued",
                     "with a commit replay queued", "during view setup", "after an interrupted edit")) {
    val holdCancel = phase == "with cancellation queued"
    val holdReplay = phase == "with a commit replay queued"
    val holdReply = phase == "before the claim reply" || holdCancel
    val setup = phase == "during view setup" || phase == "after an interrupted edit"
    "Cancelling a remote view" should s"allow recovery on the same lease $phase" in {
      val policy = Limits(Millis(100), Millis(5), Millis(20), Millis(30), 1, 1, 1, 16, 1, 16)
      val store = new InMemoryStateRepository(policy, () => 0L)
      val committed = Promise[Owner]()
      val resume = Promise[Unit]()
      val entered = Promise[RemoteOwnership.View[F]]()
      val released = Promise[Unit]()
      val attempts = new java.util.concurrent.atomic.AtomicInteger()

      final class Repository extends BlockingRepository(store) {
        override def commit(id: OperationId): Result = {
          val result = super.commit(id)
          result match {
            case Claimed(owner, _) =>
              attempts.incrementAndGet()
              committed.trySuccess(owner)
              if (holdReplay) throw new IllegalStateException("lost claim reply")
              if (holdReply) Await.result(resume.future, 90.seconds)
            case Released => released.success(())
            case _        => ()
          }
          result
        }
      }

      val control = worker()
      val acquisitions = worker()
      val releases = worker()
      val fire = Promise[() => Unit]()
      val timer = new InMemoryLease.Timer {
        def every(period: Millis)(tick: () => Unit): () => Unit = {
          fire.success(tick)
          () => ()
        }
      }
      val lease = RemoteLease.start(new Repository, RemoteLease.Settings(Millis(5), Millis(5)), timer, control,
        nanoTime = () => 0L)
      try {
        val epoch = await(lease.registration)
        val token = store.reserve(epoch, Qsid.of("device", "page").viewKey).asInstanceOf[Reserved].render
        store.publish(token, Vector[Byte](1), Millis(5)) shouldBe Published(token.page)
        val queued = Promise[Runnable]()
        val paused = ExecutionContext.fromExecutor(task => queued.success(task))
        val worker = if (phase == "before dispatch") paused else acquisitions
        val cleanup = if (holdCancel || holdReplay) paused else releases
        val pages = store.client[F]
        val edit = Option.when(phase == "after an interrupted edit")(new InterruptedEdit(pages))
        val views = new RemoteOwnership[F](lease, edit.getOrElse(pages), new Repository, new Repository,
          worker, cleanup, RemoteOwnership.Settings(1, 1, Millis(20), Millis(20)))
        val request = views.claim[Unit](token.page, Retention.KeepFor(Millis(5))) { view =>
          entered.success(view)
          effect.never[Unit]
        }
        val cancel = runTask(start(effect.map(request)(_ => ())))
        if (phase == "before dispatch") {
          val abandoned = await(queued.future)
          runTask(cancel)
          // The slot is free but its abandoned task still occupies the worker queue.
          runTask(request) shouldBe Left(Rejection.Capacity)
          abandoned.run()
          committed.isCompleted shouldBe false
          entered.isCompleted shouldBe false
          store.acquire(Claim(epoch, token.page, Retention.Discard)) shouldBe a[Claimed]
        } else {
          val owner = await(committed.future)
          if (setup) await(entered.future).live shouldBe true
          edit.foreach(_.check(await(entered.future)))
          if (holdReplay) {
            await(Future(())(acquisitions))
            await(fire.future)()
            queued.isCompleted shouldBe true
          }
          runTask(cancel)
          if (holdReplay) {
            // The queued replay owns the only permit. It must skip commit
            // and let the waiting cancellation settle the same id.
            await(queued.future).run()
            attempts.get() shouldBe 2
          }
          if (holdCancel) {
            // The late claim wins while its cancellation holds the only
            // cleanup permit. Returning that worker must run release now.
            val stale = await(queued.future)
            resume.success(())
            await(Future(())(acquisitions))
            released.isCompleted shouldBe false
            stale.run()
          }
          await(released.future)
          await(Future(())(releases))
          store.active(owner) shouldBe false
          if (setup) await(entered.future).live shouldBe false

          // The old reply must not be needed to release or allowed to retire a successor.
          val next = store.acquire(Recover(epoch, token.page, Retention.Discard)).asInstanceOf[Claimed]
          resume.trySuccess(())
          await(Future(())(acquisitions))
          entered.isCompleted shouldBe setup
          store.active(next.owner) shouldBe true
        }
        lease.current shouldBe Some(epoch)
      } finally {
        resume.trySuccess(())
        lease.close()
        List(control, acquisitions, releases).foreach(_.shutdownNow())
      }
    }
  }
}
