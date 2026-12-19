package spoonbill.server.internal.services

import avocet.dsl.*
import avocet.dsl.html.*
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.concurrent.{Await, ExecutionContext, Future, Promise}
import scala.concurrent.duration.*
import spoonbill.{Extension, Qsid}
import spoonbill.effect.{Queue, Scheduler}
import spoonbill.internal.TimerTestSupport.{Reports, Worker}
import spoonbill.server.{SessionMode, SpoonbillServiceConfig}
import spoonbill.state.StateStorage
import spoonbill.state.javaSerialization.*
import spoonbill.state.ownership.{InMemoryLease, RemotePageStore, RemoteServiceFixture, StateRepository}
import spoonbill.state.ownership.StorageProtocol.*
import spoonbill.web.{PathAndQuery, Request}

final class RemotePageServiceSpec extends AnyFlatSpec with Matchers {
  private def await[A](future: Future[A]): A = Await.result(future, 10.seconds)
  private def withFixture(test: RemoteServiceFixture => Unit): Unit = {
    val f = new RemoteServiceFixture
    try test(f) finally f.close()
  }

  private def config = SpoonbillServiceConfig[Future, Int, Unit](
    stateLoader = (_, _) => Future.successful(7),
    document = state => Html(body(p(s"count $state"))),
    reporter = new Reports
  )(ExecutionContext.global)

  private val qsid = Qsid.of("device", "session")
  private val head = Request(Request.Method.Get, PathAndQuery.Root, Nil, None, ())

  private final class Attach(
    f: RemoteServiceFixture,
    clients: RemotePageStore.Clients[Future],
    workers: RemotePageStore.Workers
  ) {
    val pages = f.keep(RemotePageStore.open(clients, workers, f.settings, f.timer, new Reports,
      nanoTime = () => f.now.millis.toNanos)(identity))
    val lease = await(pages.registration)
    val page = await(pages.renderLoaded(qsid.viewKey, Millis(30000))(Future.successful(7))(
      (ref, _) => Future.successful(ref))).toOption.get
    private val worker = new Worker
    private val time = new LongPollingFixture.ManualTime(worker)
    private val deadline = new SessionsService.RequiredTiming[Future] {
      def scheduleOnce(delay: FiniteDuration)(job: => Future[Unit]): Future[Scheduler.JobHandler[Future, Unit]] =
        time.poll.scheduleOnce(delay)(job)
    }
    val builds = new AtomicInteger()
    private val base = config
    private val app = base.copy(extensions = List(Extension.pure[Future, Int, Unit]("view") { _ =>
      builds.incrementAndGet()
      Extension.Handlers[Future, Int, Unit]()
    }))(base.executionContext)
    val service = new SessionsService(app, new PageService(app), Some(deadline), Some(time.idle), pageStore = Some(pages))
    val input = Queue[Future, String]()
    val result = service.createAppIfNeeded(qsid, head, input.stream, PollAdmissionMachine.Transport.Poll,
      Some(UUID.randomUUID()), Some(Queue[Future, Unit]().stream), Some(page))
    def expire(): Unit = {
      result.isCompleted shouldBe false
      time.advance(10.seconds)
      checkReload()
    }
    def checkReload(): Unit = {
      await(result) shouldBe SessionStart.Reload[Future]()
      service.ownedApps shouldBe empty
      builds.get() shouldBe 0
    }

    def claimAgain(): Result = {
      val id = await(f.client.admit(Command.Claim(lease, page, Retention.Discard))).toOption.get
      await(f.client.commit(id))
    }
  }

  "A remote host" should "finish construction before attempting registration" in withFixture { f =>
    val control = new Worker
    val workers = f.workers.copy(control = control)
    val base = config
    val invalid = base.copy(sessionMode = SessionMode.Legacy(Some(StateStorage.ephemeral[Future, Int]())))(
      base.executionContext)
    val stops = new AtomicInteger()
    val timer = new InMemoryLease.Timer {
      def every(period: Millis)(tick: () => Unit): () => Unit = () => { stops.incrementAndGet(); () }
    }
    for (mode <- List(invalid, new GuardedPageFixture(None).sessions.config)) {
      intercept[IllegalArgumentException] {
        ManagedPageService.openRemote(mode, f.clients, workers, f.settings, timer)
      }
    }
    val cleanup = new IllegalStateException("timer cancellation failed")
    val throwing = new InMemoryLease.Timer {
      def every(period: Millis)(tick: () => Unit): () => Unit = () => { stops.incrementAndGet(); throw cleanup }
    }
    val error = intercept[IllegalArgumentException] {
      ManagedPageService.openRemote(base, f.clients, workers.copy(acquire = workers.render), f.settings, throwing)
    }
    error.getSuppressed.toList shouldBe List(cleanup)
    control.pending shouldBe 0
    stops.get() shouldBe 3
  }

  it should "preserve a registration refusal even if the worker fails immediately" in withFixture { f =>
    val error = new IllegalStateException("registration refused")
    val refusing = ExecutionContext.fromExecutor(_ => throw error)
    val host = f.keep(ManagedPageService.openRemote(config, f.clients, f.workers.copy(control = refusing),
      f.settings, f.timer))
    await(host.registration.failed) should be theSameInstanceAs error
    await(host.termination.failed) should be theSameInstanceAs error
  }

  it should "refuse work before registration and close without waiting for the control worker" in withFixture { f =>
    val control = new Worker
    val pages = f.keep(RemotePageStore.open(f.clients, f.workers.copy(control = control), f.settings,
      f.timer, new Reports)(identity))
    def render() = pages.renderLoaded[Int, Unit](qsid.viewKey, Millis(30000))(fail("loader ran"))((_, _) => Future.unit)
    pages.registration.isCompleted shouldBe false
    await(render()) shouldBe Left(Rejection.Lost)
    pages.onShutdown(() => fail("unexpected listener")) shouldBe false
    pages.close()
    await(pages.termination)
    intercept[StateRepository.Rejected](await(pages.registration)).reason shouldBe Rejection.Lost
    control.drain()
    await(render()) shouldBe Left(Rejection.Lost)
  }

  "A setup timeout" should "cancel a queued claim and leave the fresh page available" in withFixture { f =>
    val queued = Promise[Runnable]()
    val worker = ExecutionContext.fromExecutor(task => { queued.success(task); () })
    val attach = new Attach(f, f.clients, f.workers.copy(acquire = worker))
    val task = await(queued.future)
    attach.expire()
    task.run()
    attach.claimAgain() shouldBe a[Result.Claimed]
  }

  for (applied <- List(false, true)) {
    it should s"settle a submitted claim before the worker returns (applied=$applied)" in withFixture { f =>
      val submitted = Promise[OperationId]()
      val unblock = Promise[Unit]()
      val settled = Promise[Result]()
      val acquisitions = new f.Repository {
        override def commit(id: OperationId): Result = {
          if (applied) super.commit(id) shouldBe a[Result.Claimed]
          submitted.success(id)
          await(unblock.future)
          super.commit(id)
        }
      }
      val releases = new f.Repository {
        override def cancel(id: OperationId): Result = {
          id shouldBe await(submitted.future)
          val result = super.cancel(id)
          if (!applied) settled.success(result)
          result
        }
        override def commit(id: OperationId): Result = {
          val result = super.commit(id)
          settled.success(result)
          result
        }
      }
      try {
        val attach = new Attach(f, f.clients.copy(acquisitions = acquisitions, releases = releases), f.workers)
        await(submitted.future)
        attach.expire()
        if (applied) {
          await(settled.future) shouldBe Result.Released
          attach.claimAgain() shouldBe Result.Rejected(Rejection.Missing)
        } else {
          await(settled.future) shouldBe Result.Rejected(Rejection.Cancelled)
          attach.claimAgain() shouldBe a[Result.Claimed]
        }
        attach.pages.termination.isCompleted shouldBe false
      } finally unblock.trySuccess(())
    }
  }

  for (shutdown <- List("timeout", "close", "expiry")) {
    "A blocked bootstrap read" should s"wake the waiting transport on $shutdown" in withFixture { f =>
      val started = Promise[Owner]()
      val reply = Promise[ReadResult]()
      val pages = new StateRepository[Future] {
        export f.client.{limits, admit, commit, cancel, resolve, expiredCandidates}
        def read(owner: Owner, revision: Option[Long]): Future[ReadResult] = {
          started.success(owner)
          reply.future
        }
      }
      val queued = Promise[Runnable]()
      val cleanup = ExecutionContext.fromExecutor(task => { queued.success(task); () })
      val attach = new Attach(f, f.clients.copy(pages = pages), f.workers.copy(release = cleanup))
      val owner = await(started.future)
      val snapshot = await(f.client.read(owner, None))
      shutdown match {
        case "timeout" =>
          attach.expire()
          await(queued.future).run()
          await(f.client.read(owner, None)) shouldBe ReadResult.Lost
          attach.pages.termination.isCompleted shouldBe false
        case "close" =>
          attach.pages.close()
          await(attach.pages.termination)
        case "expiry" =>
          f.now = 9500
          f.timer.fire()
          intercept[StateRepository.Rejected](await(attach.pages.termination)).reason shouldBe Rejection.Lost
      }
      attach.checkReload()
      reply.success(snapshot)
      attach.checkReload()
    }
  }
}
