package spoonbill.server.internal.services

import avocet.dsl.*
import avocet.dsl.html.*
import java.util.UUID
import java.util.concurrent.{LinkedBlockingQueue, RejectedExecutionException, ScheduledThreadPoolExecutor, TimeUnit, TimeoutException}
import java.util.concurrent.atomic.AtomicInteger
import org.scalatest.concurrent.Eventually
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.scalatest.time.{Seconds, Span}
import scala.concurrent.{Await, ExecutionContext, Future, Promise}
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*
import scala.util.Using
import spoonbill.{Component, Context, Extension, Qsid}
import spoonbill.effect.{Effect, Queue, Scheduler}
import spoonbill.internal.TimerTestSupport.{Reports, Worker}
import spoonbill.server.{PageStorage, SessionMode, SpoonbillServiceConfig}
import spoonbill.state.StateStorage
import spoonbill.state.javaSerialization.*
import spoonbill.state.ownership.{InMemoryLease, InMemoryPageStore, LeaseRetirement, PageStore, RemotePageStore, RemoteServiceFixture, StateRepository}
import spoonbill.state.ownership.StorageProtocol.*
import spoonbill.web.{PathAndQuery, Request}

final class RemotePageServiceSpec extends AnyFlatSpec with Matchers with Eventually {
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

  private final class Notifications extends ExecutionContext {
    private val pending = new LinkedBlockingQueue[Runnable]()
    @volatile var stopped = false
    def execute(task: Runnable): Unit = {
      if (stopped) throw new RejectedExecutionException("worker stopped")
      pending.add(task)
      ()
    }
    def reportFailure(error: Throwable): Unit = throw error
    def take(): Runnable = Option(pending.poll(10, TimeUnit.SECONDS)).getOrElse(fail("No task"))
    def one(): Unit = take().run()
    def drain(): Unit = while (!pending.isEmpty) pending.remove().run()
    def deliver(): Unit = { one(); drain() }
  }

  private def sessions(app: SpoonbillServiceConfig[Future, Int, Unit], pages: PageStore[Future],
                       time: LongPollingFixture.ManualTime) = {
    val deadline = new SessionsService.RequiredTiming[Future] {
      def scheduleOnce(delay: FiniteDuration)(job: => Future[Unit]): Future[Scheduler.JobHandler[Future, Unit]] =
        time.poll.scheduleOnce(delay)(job)
    }
    new SessionsService(app, new PageService(app), Some(deadline), Some(time.idle), pageStore = Some(pages))
  }

  private final class Attach(
    f: RemoteServiceFixture,
    clients: RemotePageStore.Clients[Future],
    workers: RemotePageStore.Workers,
    notifications: ExecutionContext = ExecutionContext.global
  ) {
    val reports = new Reports
    val pages = f.keep(RemotePageStore.open(clients, workers, f.settings, f.timer, reports,
      nanoTime = () => f.now.millis.toNanos, notifications = notifications)(identity))
    val lease = await(pages.registration)
    def render(id: Qsid) = await(pages.renderLoaded(id.viewKey, Millis(30000))(Future.successful(7))(
      (ref, _) => Future.successful(ref))).toOption.get
    val page = render(qsid)
    private val worker = new Worker
    private val time = new LongPollingFixture.ManualTime(worker)
    val builds = new AtomicInteger()
    private val base = config
    private val app = base.copy(reporter = reports, extensions = List(Extension.pure[Future, Int, Unit]("view") { _ =>
      builds.incrementAndGet()
      Extension.Handlers[Future, Int, Unit]()
    }))(base.executionContext)
    val service = sessions(app, pages, time)
    val input = Queue[Future, String]()
    val result = service.createAppIfNeeded(qsid, head, input.stream, PollAdmissionMachine.Transport.Poll,
      Some(UUID.randomUUID()), Some(Queue[Future, Unit]().stream), Some(page))
    def sibling(): PageRef = {
      val id = Qsid.of("device", "sibling")
      val ref = render(id)
      await(service.createAppIfNeeded(id, head, Queue[Future, String]().stream, PollAdmissionMachine.Transport.Poll,
        Some(UUID.randomUUID()), Some(Queue[Future, Unit]().stream), Some(ref))) shouldBe a[SessionStart.Owned[?]]
      ref
    }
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
    val reports = new Reports
    val base = config
    val host = f.keep(ManagedPageService.openRemote(base.copy(reporter = reports)(base.executionContext),
      f.clients, f.workers.copy(control = refusing), f.settings, f.timer,
      retire = Some(_ => fail("No epoch to retire"))))
    await(host.registration.failed) should be theSameInstanceAs error
    await(host.termination.failed) should be theSameInstanceAs error
    eventually(timeout(Span(5, Seconds))) {
      reports.errors shouldBe Vector("Remote page service stopped" -> error)
    }
  }

  it should "cancel public startup before the registration worker runs" in withFixture { f =>
    val control = new Worker
    val workers = f.workers.copy(control = control)
    val retirements = new AtomicInteger()
    val identified = new f.Repository with LeaseRetirement {
      override def storeId = f.client.storeId
      def retire(lease: Lease): Unit = { retirements.incrementAndGet(); () }
    }
    val clients = RemotePageStore.Clients[Future](identified, identified, identified, identified, identified, f.client)
    val unidentified = new f.Repository { override def storeId = None }
    intercept[IllegalArgumentException] {
      PageStorage.remote[Future, Int](clients.copy(cleanup = unidentified), workers, f.settings)
    }
    val storage = PageStorage.remote[Future, Int](clients, workers, f.settings)
    val timer = new ScheduledThreadPoolExecutor(1)
    timer.setRemoveOnCancelPolicy(true)
    try {
      val host = f.keep(storage.open(config, timer))
      control.pending shouldBe 1
      host.started.isCompleted shouldBe false
      host.isReady shouldBe false
      host.close()
      await(host.termination)
      intercept[StateRepository.Rejected](await(host.started)).reason shouldBe Rejection.Lost
      control.drain()
      retirements.get() shouldBe 0
      host.isReady shouldBe false
      timer.getQueue.isEmpty shouldBe true
      timer.isShutdown shouldBe false
    } finally timer.shutdownNow()
  }

  private final class RetiringHost(f: RemoteServiceFixture, failures: List[Throwable] = Nil) {
    val control = new Notifications
    val deadline = Promise[(Long, Runnable)]()
    val attempts = new LinkedBlockingQueue[Lease]()
    private val grant = Promise[Lease]()
    // Keep renewal dormant and let the test deliver the one-shot deadline.
    val timer = new ScheduledThreadPoolExecutor(1) {
      override def scheduleWithFixedDelay(task: Runnable, initial: Long, delay: Long, unit: TimeUnit) =
        super.scheduleWithFixedDelay(task, 1, 1, TimeUnit.DAYS)
      override def schedule(task: Runnable, delay: Long, unit: TimeUnit) = {
        deadline.success(unit.toMillis(delay) -> task)
        super.schedule(task, 1, TimeUnit.DAYS)
      }
    }
    timer.setRemoveOnCancelPolicy(true)
    f.keep(new AutoCloseable { def close(): Unit = { timer.shutdownNow(); () } })
    private val backend = new f.Repository with LeaseRetirement {
      override def storeId = f.client.storeId
      override def commit(id: OperationId): Result = {
        val result = super.commit(id)
        result match {
          case Result.Registered(lease) => grant.success(lease)
          case _ => ()
        }
        result
      }
      def retire(lease: Lease): Unit = {
        attempts.add(lease)
        failures.lift(attempts.size() - 1).foreach(error => throw error)
      }
    }
    private val other = new f.Repository { override def storeId = f.client.storeId }
    private val clients = RemotePageStore.Clients[Future](backend, other, other, other, other, f.client)
    private val storage = PageStorage.remote[Future, Int](clients, f.workers.copy(control = control), f.settings)
    val reports = new Reports
    private val base = config
    val host = f.keep(storage.open(base.copy(reporter = reports)(base.executionContext), timer))
    control.one()
    await(host.started)
    val lease = await(grant.future)

    def reportedOnce(error: Throwable): Unit = eventually(timeout(Span(5, Seconds))) {
      reports.errors shouldBe Vector("Remote lease retirement failed" -> error)
    }
  }

  it should "fence requests immediately and retire the confirmed epoch once across concurrent closes" in withFixture { f =>
    import spoonbill.data.Bytes
    import spoonbill.effect.Stream

    val h = new RetiringHost(f)
    val first = Future(h.host.close())(f.workers.acquire)
    h.host.close()
    await(first)
    val retire = h.control.take()
    h.host.isReady shouldBe false
    val request = Request(Request.Method.Get, PathAndQuery.Root, Nil, None, Stream.empty[Future, Bytes])
    intercept[StateRepository.Rejected](await(h.host.service.http(request))).reason shouldBe Rejection.Lost
    h.attempts.isEmpty shouldBe true
    h.host.termination.isCompleted shouldBe false
    retire.run()
    await(h.host.termination)
    h.host.close()
    h.control.drain()
    h.attempts.asScala.toList shouldBe List(h.lease)
    h.timer.getQueue.isEmpty shouldBe true
  }

  for (success <- List(true, false)) {
    it should s"retry only the same retirement and expose its result through termination (success=$success)" in withFixture { f =>
      val last = new IllegalStateException("retirement failed")
      val failures = new IllegalStateException("lost reply") :: Option.unless(success)(last).toList
      val h = new RetiringHost(f, failures)
      h.host.close()
      h.control.one()
      if (success) {
        await(h.host.termination)
        h.reports.errors shouldBe empty
      } else {
        await(h.host.termination.failed) should be theSameInstanceAs last
        h.reportedOnce(last)
      }
      h.attempts.asScala.toList shouldBe List(h.lease, h.lease)
      h.timer.getQueue.isEmpty shouldBe true
    }
  }

  it should "time out a queued retirement without sending it when the control worker resumes" in withFixture { f =>
    val h = new RetiringHost(f)
    h.host.close()
    val queued = h.control.take()
    val (delay, expire) = await(h.deadline.future)
    delay shouldBe f.settings.ownership.releaseWithin.value
    h.host.termination.isCompleted shouldBe false
    expire.run()
    val error = await(h.host.termination.failed)
    error shouldBe a[TimeoutException]
    queued.run()
    h.attempts.isEmpty shouldBe true
    h.reportedOnce(error)
  }

  for (stop <- List("timer", "control worker")) {
    it should s"report one retirement failure when the $stop rejects dispatch even if reporting throws" in withFixture { f =>
      val h = new RetiringHost(f)
      h.reports.failing = true
      if (stop == "timer") h.timer.shutdown() else h.control.stopped = true
      h.host.close()
      h.host.close()
      val error = await(h.host.termination.failed)
      error shouldBe a[RejectedExecutionException]
      h.attempts.isEmpty shouldBe true
      h.reportedOnce(error)
    }
  }

  it should "check the current deadline even after successful startup without a timer tick" in withFixture { f =>
    val host = f.open(config)
    await(host.started)
    host.isReady shouldBe true
    f.now = f.client.limits.leaseFor.value - f.settings.lease.margin.value
    host.isReady shouldBe false
    intercept[StateRepository.Rejected](await(host.termination)).reason shouldBe Rejection.Lost
    await(host.started)
  }

  it should "ask a poll to retry once the lease is lost, before termination completes" in withFixture { f =>
    import spoonbill.data.Bytes
    import spoonbill.effect.Stream

    // Hold shutdown after requests have lost authority but before any termination notification.
    val cancelling = Promise[Unit]()
    val resume = Promise[Unit]()
    val timer = new InMemoryLease.Timer {
      def every(period: Millis)(tick: () => Unit): () => Unit = {
        val cancel = f.timer.every(period)(tick)
        () => { cancel(); cancelling.success(()); await(resume.future) }
      }
    }
    val pages = f.keep(RemotePageStore.open(f.clients, f.workers, f.settings, timer, new Reports,
      nanoTime = () => f.now.millis.toNanos)(identity))
    await(pages.registration)
    val page = await(pages.renderLoaded(qsid.viewKey, Millis(30000))(Future.successful(7))(
      (ref, _) => Future.successful(ref))).toOption.get
    val server = spoonbill.server.buildSpoonbillService(config, Some(pages))
    val path = PathAndQuery.fromString(s"/bridge/long-polling/session/subscribe?page=${UUID.randomUUID()}&seen=0")
      .withParam(RenderReference.Parameter, RenderReference.encode(qsid, page))
    def poll() =
      await(server.http(Request(Request.Method.Get, path, Nil, None, Stream.empty[Future, Bytes], Some("deviceId=device"))))
    try {
      poll().header("spoonbill-frame") shouldBe Some("1")
      f.now = f.client.limits.leaseFor.value - f.settings.lease.margin.value
      val expiry = Future(f.timer.fire())(f.workers.control)
      await(cancelling.future)
      pages.termination.isCompleted shouldBe false
      poll().status.code shouldBe 503
      resume.success(())
      await(expiry)
      intercept[StateRepository.Rejected](await(pages.termination)).reason shouldBe Rejection.Lost
    } finally resume.trySuccess(())
  }

  it should "reject a shared receipt window before scheduling registration" in {
    Using.resource(new RemoteServiceFixture(renewals = 0, releases = 0)) { f =>
      val error = intercept[IllegalArgumentException](f.open(config))
      error.getMessage should include("at least 22 renewal receipts")
    }
  }

  it should "require two release receipts per view up to the host's own limit" in {
    Using.resource(new RemoteServiceFixture(releases = 7)) { f =>
      val error = intercept[IllegalArgumentException](f.open(config))
      error.getMessage should include("at least 8 release receipts")
    }
    Using.resource(new RemoteServiceFixture(releases = 6)) { f =>
      // The store allows four views, but this host only needs room for three.
      val settings = f.settings.copy(ownership = f.settings.ownership.copy(maxViews = 3))
      await(f.keep(ManagedPageService.openRemote(config, f.clients, f.workers, settings, f.timer)).registration)
    }
  }

  it should "cover every host and a queued renewal before scheduling registration" in withFixture { f =>
    def open(period: Long) = {
      val settings = f.settings.copy(lease = f.settings.lease.copy(period = Millis(period)))
      f.keep(ManagedPageService.openRemote(config, f.clients, f.workers, settings, f.timer))
    }
    // Two hosts, 24 slots. A 10 s window spans 12 ticks at 909 ms,
    // and 11 ticks at 910 ms, plus a request already in flight.
    intercept[IllegalArgumentException](open(909)).getMessage should include("at least 26 renewal receipts")
    await(open(910).registration)
  }

  it should "renew and release a live view when every ordinary receipt is occupied" in withFixture { f =>
    val released = Promise[Result]()
    val releases = new f.Repository {
      override def commit(id: OperationId): Result = {
        val result = super.commit(id)
        released.success(result)
        result
      }
    }
    val attach = new Attach(f, f.clients.copy(releases = releases), f.workers)
    val start = await(attach.result).asInstanceOf[SessionStart.Owned[Future]]
    val missing = attach.page.copy(generation = attach.page.generation + 1)
    val claim = Command.Claim(attach.lease, missing, Retention.Discard)
    // Register, reserve, publish and the first claim used four receipts.
    for (_ <- 4 until f.client.limits.ordinary) {
      val id = await(f.client.admit(claim)).toOption.get
      await(f.client.commit(id)) shouldBe Result.Rejected(Rejection.Stale)
    }
    await(f.client.admit(claim)) shouldBe Left(Rejection.Capacity)
    for (second <- 1 to 9) {
      f.now = second * 1000L
      f.clock.now = f.now
      f.timer.fire()
      await(Future(())(f.workers.control))
    }
    f.now = 9500
    f.clock.now = f.now
    val view = attach.service.ownedApps(attach.page)._1.view
    await(view.live) shouldBe true
    val edit = view.attachedManager.write(avocet.Id.TopLevel, 8)
    intercept[StateRepository.Rejected](await(edit)).reason shouldBe Rejection.Capacity
    val browser = attach.service.ownedApps(attach.page)._2.topLevelComponentInstance.browserAccess
    await(browser.transition(_ + 1))
    intercept[StateRepository.Rejected](await(browser.transitionForce(_ + 1))).reason shouldBe Rejection.Capacity
    attach.reports.errors.map(_._1) shouldBe Vector("Transition failed")
    attach.reports.errors.head._2.asInstanceOf[StateRepository.Rejected].reason shouldBe Rejection.Capacity
    await(view.attachedManager.read[Int](avocet.Id.TopLevel)) shouldBe Some(7)
    await(start.release())
    await(released.future) shouldBe Result.Released
    f.now = 10000
    f.clock.now = f.now
    attach.render(qsid).generation should be > attach.page.generation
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

  "A lost owner" should "deny delivery before retirement runs and leave a sibling writable" in withFixture { f =>
    val observed = Promise[Owner]()
    val acquisitions = new f.Repository {
      override def read(owner: Owner, revision: Option[Long]): ReadResult = {
        observed.trySuccess(owner)
        super.read(owner, revision)
      }
    }
    val callbacks = new Notifications
    val attach = new Attach(f, f.clients.copy(acquisitions = acquisitions), f.workers, callbacks)
    await(attach.result) shouldBe a[SessionStart.Owned[?]]
    val sibling = attach.sibling()
    val apps = attach.service.ownedApps
    val owner = apps(attach.page)._1
    val target = SessionPage(qsid, Some(attach.page))
    await(attach.service.getApp(target)) shouldBe Some(apps(attach.page)._2)

    val release = Command.Release(await(observed.future), Retention.Discard)
    await(f.client.commit(await(f.client.admit(release)).toOption.get)) shouldBe Result.Released
    val stale = owner.view.attachedManager.write(avocet.Id.TopLevel, 8)
    val failure = intercept[StateRepository.Rejected](await(stale))
    failure.reason shouldBe Rejection.Lost
    // Both the loss notification and application observer are still queued.
    apps.contains(attach.page) shouldBe true
    await(attach.service.getApp(target)) shouldBe None
    callbacks.deliver()
    await(attach.input.cancelSignal)
    val access = apps(sibling)._2.topLevelComponentInstance.browserAccess
    // Even a genuine refusal from another page is an application error here.
    await(access.transition(_ => throw failure))
    await(access.transitionForce(_ + 1))
    await(access.state) shouldBe 8
    attach.reports.errors should contain("Transition failed" -> failure)
    attach.pages.close()
    await(attach.pages.termination)
    callbacks.deliver()
  }

  for (expire <- List(false, true)) {
    "A managed epoch" should s"report only its own failure with two published views (expire=$expire)" in withFixture { f =>
      val callbacks = new Notifications
      val attach = new Attach(f, f.clients, f.workers, callbacks)
      await(attach.result) shouldBe a[SessionStart.Owned[?]]
      attach.sibling()
      attach.service.ownedApps.size shouldBe 2
      val browser = attach.service.ownedApps(attach.page)._2.topLevelComponentInstance.browserAccess
      val started = Promise[Unit]()
      val resume = Promise[Int]()
      var secondRan = false
      await(browser.transitionAsync { _ =>
        started.success(())
        resume.future
      })
      await(started.future)
      await(browser.transition { state => secondRan = true; state + 1 })
      val expected = if (expire) {
        f.now = 9500
        f.timer.fire()
        val error = intercept[StateRepository.Rejected](await(attach.pages.termination))
        Vector("Remote page service stopped" -> error)
      } else {
        attach.pages.close()
        await(attach.pages.termination)
        Vector.empty
      }
      // The first write and the second read must both fail. The forced
      // transition waits behind them and still returns its own refusal.
      resume.success(8)
      intercept[StateRepository.Rejected](await(browser.transitionForce(_ + 1))).reason shouldBe Rejection.Lost
      secondRan shouldBe false
      // The termination future can complete before its observer is enqueued.
      // Any per-view reports are queued before that observer.
      callbacks.deliver()
      await(attach.input.cancelSignal)
      attach.reports.errors shouldBe expected
    }
  }

  private final class PendingShutdown(f: RemoteServiceFixture, local: Boolean) {
    val callbacks = new Notifications
    val reports = new Reports
    val remote = Option.unless(local) {
      val store = f.keep(RemotePageStore.open(f.clients, f.workers, f.settings, f.timer, reports,
        nanoTime = () => f.now.millis.toNanos, notifications = callbacks)(identity))
      await(store.registration)
      store
    }
    val pages: PageStore[Future] = remote.getOrElse {
      f.keep(InMemoryPageStore.open[Future](f.clock.store, InMemoryLease.Settings(Millis(5000), 4), f.timer,
        reporter = reports, shutdownExecutor = callbacks).toOption.get)
    }
    val page = await(pages.renderLoaded(qsid.viewKey, Millis(30000))(Future.successful(7))(
      (ref, _) => Future.successful(ref))).toOption.get
  }

  for (local <- List(false, true); failed <- List(false, true)) {
    "A nested loader" should s"report only its own error after shutdown (local=$local, failed=$failed)" in withFixture { f =>
      val store = new PendingShutdown(f, local)
      import store.*
      val loading = Promise[String]()
      val observed = Promise[Unit]()
      val rendered = new AtomicInteger()
      val ctx = Context[Future, Int, Unit]
      import ctx.*
      val child = new Component[Future, String, Unit, Unit]((_: Unit) => loading.future) {
        def render(parameters: Unit, state: String): context.Node = {
          rendered.incrementAndGet()
          div(state)
        }
      }
      // Only the child uses this effect. Its pending loader completes before
      // the component lane ends. Wait until the callback has reported any
      // failure, including a refusal dispatched by the remote edit queue.
      val watched = new Effect[Future] {
        export Effect.futureEffect.{blocking, delay, fail, flatMap, fork, fromTry, map, never, promise, promiseF, pure,
          recover, recoverF, run, sequence, start, toFuture, uncancelable, unit}
        def runAsync[A](task: Future[A])(callback: Effect.Promise[A]): Unit =
          Effect.futureEffect.runAsync(task) { result =>
            callback(result)
            observed.trySuccess(())
          }
      }
      val app = config.copy(reporter = reports, document = _ => {
        given Effect[Future] = watched
        Html(body(child(())))
      })(ExecutionContext.global)
      val service = sessions(app, pages, new LongPollingFixture.ManualTime(new Worker))
      val input = Queue[Future, String]()
      await(service.createAppIfNeeded(qsid, head, input.stream, PollAdmissionMachine.Transport.Poll,
        Some(UUID.randomUUID()), Some(Queue[Future, Unit]().stream), Some(page))) shouldBe a[SessionStart.Owned[?]]
      pages.close()
      observed.isCompleted shouldBe false
      val failure = new StateRepository.Rejected(Rejection.Lost)
      if (failed) loading.failure(failure) else loading.success("late")
      await(observed.future)
      rendered.get() shouldBe 0
      callbacks.deliver()
      await(input.cancelSignal)
      reports.errors shouldBe (if (failed) Vector("Unhandled error" -> failure) else Vector.empty)
    }
  }

  for (lost <- List(true, false)) {
    "An owned poll" should s"close on failed input and report only a malformed frame (lost=$lost)" in withFixture { f =>
      val callbacks = new Notifications
      val attach = new Attach(f, f.clients, f.workers, callbacks)
      await(attach.result) shouldBe a[SessionStart.Owned[?]]
      val app = attach.service.ownedApps(attach.page)._2
      if (lost) {
        attach.pages.close()
        await(attach.pages.termination)
      }
      // Future delivers the waiting pull inline, with store notifications held.
      app.frontend.interactionIsLive shouldBe true
      await(attach.input.enqueue("not a frame"))
      app.frontend.interactionIsLive shouldBe false
      if (!lost) attach.pages.close()
      callbacks.deliver()
      await(attach.input.cancelSignal)
      if (lost) attach.reports.errors shouldBe empty
      else {
        attach.reports.errors.map(_._1) shouldBe Vector("Unhandled error")
        attach.reports.errors.last._2.getMessage shouldBe "Invalid protocol frame"
      }
    }
  }

  for {
    delivery <- List("state", "message")
    ending <- List("remote expiry", "remote close", "local expiry", "local close", "live")
  } {
    "An unguarded extension" should s"check a queued $delivery without an extra error ($ending)" in withFixture { f =>
      val store = new PendingShutdown(f, ending.startsWith("local"))
      import store.*
      val tasks = new Notifications
      var setup = false
      var delivered = Vector.empty[String]
      val extension = Extension.pure[Future, Int, Unit]("view") { _ =>
        setup = true
        Extension.Handlers[Future, Int, Unit](
          onState = _ => { delivered :+= "state"; Future.unit },
          onMessage = _ => { delivered :+= "message"; Future.unit }
        )
      }
      val app = config.copy(reporter = reports, extensions = List(extension))(tasks)
      val service = sessions(app, pages, new LongPollingFixture.ManualTime(new Worker))
      val input = Queue[Future, String]()
      val result = service.createAppIfNeeded(qsid, head, input.stream, PollAdmissionMachine.Transport.Poll,
        Some(UUID.randomUUID()), Some(Queue[Future, Unit]().stream), Some(page))
      // Stop after setup, before the first state check runs. For a message,
      // let the initial state through and publish while the owner is live.
      while (!setup) tasks.one()
      await(result) shouldBe a[SessionStart.Owned[?]]
      if (delivery == "message") {
        tasks.deliver()
        await(service.ownedApps(page)._2.topLevelComponentInstance.browserAccess.publish(()))
      }
      val before = if (delivery == "state") Vector.empty else Vector("state")
      delivered shouldBe before
      val expected = ending match {
        case "remote expiry" =>
          f.now = 9500
          f.timer.fire()
          val error = intercept[StateRepository.Rejected](await(remote.get.termination))
          Vector("Remote page service stopped" -> error)
        case "local expiry" =>
          f.clock.now = f.clock.store.limits.leaseFor.value
          f.timer.fire()
          reports.warnings should have size 1
          Vector.empty
        case "live" => Vector.empty
        case _ => pages.close(); Vector.empty
      }
      // The service's shutdown notifications cannot stop the lane first.
      tasks.deliver()
      delivered shouldBe (if (ending == "live") before :+ delivery else before)
      if (ending == "live" || ending == "local expiry") pages.close()
      callbacks.deliver()
      tasks.drain()
      await(input.cancelSignal)
      reports.errors shouldBe expected
    }
  }

  "A failed setup" should "release its owner without racing the original error with a loss signal" in withFixture { f =>
    val callbacks = new Worker
    val pages = f.keep(RemotePageStore.open(f.clients, f.workers, f.settings, f.timer, new Reports,
      notifications = callbacks)(identity))
    await(pages.registration)
    val page = await(pages.renderLoaded(qsid.viewKey, Millis(30000))(Future.successful(7))(
      (ref, _) => Future.successful(ref))).toOption.get
    val signalled = Promise[Unit]()
    val setup = new PageStore.Setup[Future] {
      def begin(cancel: () => Future[Unit]): Boolean = true
      def lost(): Unit = { signalled.trySuccess(()); () }
    }
    val error = new IllegalStateException("application setup failed")
    await(pages.attach(page, setup)(_ => Future.failed(error)).failed) should be theSameInstanceAs error
    callbacks.drain()
    signalled.isCompleted shouldBe false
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
