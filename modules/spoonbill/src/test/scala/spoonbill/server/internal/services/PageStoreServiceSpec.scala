package spoonbill.server.internal.services

import avocet.dsl.*
import avocet.dsl.html.*
import java.util.UUID
import java.util.concurrent.RejectedExecutionException
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.concurrent.{ExecutionContext, Future, Promise}
import scala.concurrent.duration.*
import spoonbill.{Extension, Qsid}
import spoonbill.core.security.{DeviceId, SessionId}
import spoonbill.data.Bytes
import spoonbill.effect.{Effect, Queue, Scheduler, Stream}
import spoonbill.internal.TimerTestSupport.{Reports, Worker}
import spoonbill.server.{
  buildSpoonbillService, SessionMode, SpoonbillService, SpoonbillServiceConfig, WebSocketRequest, WebSocketResponse
}
import spoonbill.state.{IdGenerator, StateDeserializer, StateStorage}
import spoonbill.state.javaSerialization.*
import spoonbill.state.ownership.{InMemoryLease, InMemoryPageStore, InMemoryStateRepository, PageStore, PageStoreClock}
import spoonbill.state.ownership.StorageProtocol.*
import spoonbill.web.{PathAndQuery, Request}

final class PageStoreServiceSpec extends AnyFlatSpec with Matchers {
  import LongPollingFixture.{await, read, ManualTime}

  private given Effect[Future] = Effect.futureEffect
  private val qsid = Qsid.of("device", "session")
  private val ids = new IdGenerator[Future] {
    def generateDeviceId()(implicit F: Effect[Future]): Future[DeviceId] = F.pure(qsid.deviceId)
    def generateSessionId()(implicit F: Effect[Future]): Future[SessionId] = F.pure(qsid.sessionId)
  }
  private val browser = "34b15d4d-a152-44b2-a0db-be6b4b1f0042"
  private val cursor  = s"page=$browser&seen=0"
  private val field   = "__spoonbill_render"
  private val cookie  = Some("deviceId=device")
  private val fileInput = new spoonbill.Context.ElementId(Some("upload"))
  private val retryPoll = LongPollingFixture.Answer(503, None, None, "", Some("no-cache"))

  /** One service renders, another claims the same stored page with an independent lease. */
  private final class Pair {
    private val worker  = new Worker
    var stopped         = false
    private val executor = new ExecutionContext {
      def execute(task: Runnable): Unit = {
        if (stopped) throw new RejectedExecutionException("application executor stopped")
        worker.execute(task)
      }
      def reportFailure(error: Throwable): Unit = worker.reportFailure(error)
    }
    val time            = new ManualTime(worker)
    private val reports = new Reports
    val clock = new PageStoreClock(
      Limits(Millis(10000), Millis(30000), Millis(1000), Millis(5000), 2, 4, 4, 64, 8, 4096)
    )
    var lastDeadline: () => Future[Unit] = () => fail("No setup deadline")
    val deadlines = new SessionsService.RequiredTiming[Future] {
      def scheduleOnce(delay: FiniteDuration)(job: => Future[Unit]): Future[Scheduler.JobHandler[Future, Unit]] = {
        lastDeadline = () => job
        time.poll.scheduleOnce(delay)(job)
      }
    }
    val renderTimer  = new clock.Timer
    val receiveTimer = new clock.Timer
    private def open(timer: clock.Timer) = InMemoryPageStore.open[Future](
      clock.store, InMemoryLease.Settings(Millis(5000), 4), timer, reporter = reports,
      shutdownExecutor = ExecutionContext.parasitic
    ).toOption.get
    private val source = open(renderTimer)
    val target         = open(receiveTimer)
    var setup          = () => Future.unit
    var teardown       = () => Future.unit
    var loadState      = () => Future.successful(7)
    val access         = Promise[spoonbill.Context.BaseAccess[Future, Int, Unit]]()
    var states         = Vector.empty[Int]
    var destroyed      = Vector.empty[Int]
    private def config(load: Boolean) = SpoonbillServiceConfig[Future, Int, Unit](
      idGenerator = ids,
      stateLoader = (_, _) => if (load) loadState() else fail("An attach must use the rendered state"),
      document = state => Html(body(p(s"count $state"), input(`type` := "file", fileInput))),
      reporter = reports,
      sessionIdleTimeout = 30.seconds,
      extensions = List(Extension[Future, Int, Unit]("view") { view =>
        access.trySuccess(view)
        setup().map(_ => Extension.Handlers[Future, Int, Unit](
          onState = state => { states :+= state; Future.unit },
          onDestroy = state => { destroyed :+= state; teardown() }
        ))(worker)
      })
    )(executor)
    val receiveConfig = config(load = false)
    val renderer = buildSpoonbillService(config(load = true), Some(source), Some(time.idle), Some(deadlines))
    val receiver = buildSpoonbillService(receiveConfig, Some(target), Some(time.idle), Some(deadlines))

    /** Preserve the actual store checks and allow the view to lose its
      * authority at one specific observation during the HTTP request.
      */
    def checkedReceiver(liveNow: () => Boolean): SpoonbillService[Future] = {
      val pages = new PageStore[Future] {
        export target.{renderLoaded, onShutdown, removeShutdownListener, isReady, close}
        def attach(page: PageRef, setup: PageStore.Setup[Future])(
          use: PageStore.View[Future] => Future[Unit]
        ): Future[Either[Rejection, Unit]] = target.attach(page, setup) { view =>
          use(new PageStore.View[Future] {
            export view.{manager, attachedManager}
            def live: Future[Boolean] = if (liveNow()) view.live else Future.successful(false)
          })
        }
      }
      buildSpoonbillService(receiveConfig, Some(pages), Some(time.idle), Some(deadlines))
    }

    def run[A](task: Future[A]): A = { worker.drain(); await(task) }

    def replaceLeases(): Unit = {
      clock.now += 10000
      renderTimer.fire()
      receiveTimer.fire()
      run(target.active) shouldBe true
    }

    def pollPath(page: PageRef, seen: Int = 0): String =
      s"/bridge/long-polling/session/subscribe?page=$browser&seen=$seen&${query(page)}"

    def poll(page: PageRef) = get(receiver, pollPath(page))

    def pendingPoll(page: PageRef, drain: Boolean = true, seen: Int = 0) = {
      val path = PathAndQuery.fromString(pollPath(page, seen))
      val result = receiver.http(Request(Request.Method.Get, path, Nil, None, Stream.empty, cookie))
      if (drain) worker.drain()
      result
    }

    def requestPage() = renderer.http(Request(Request.Method.Get, PathAndQuery.Root, Nil, None, Stream.empty))

    def loadPage(): PageRef = {
      val response = run(requestPage())
      response.header("Set-Cookie").get should startWith("deviceId=device;")
      val html = read(response).body
      html should include("sid:'session'")
      html should include("count 7")
      val wire = "render:'([^']+)'".r.findFirstMatchIn(html).getOrElse(fail("Missing render reference")).group(1)
      RenderReference.read(qsid, PathAndQuery.Root.withParam(field, wire)) match {
        case RenderReference.Bound(page) => page
        case _                           => fail("Invalid render reference")
      }
    }

    def encodedReceiver(encode: String => Future[Bytes]): SpoonbillService[Future] = {
      val base = receiveConfig
      val codec = spoonbill.server.DeflateCompressionService[Future](
        bytes => Future.successful(bytes.asUtf8String), encode
      )
      val custom = base.copy(
        webSocketCompressionEnabled = true, compressionSupport = Some(codec)
      )(base.executionContext)
      buildSpoonbillService(custom, Some(target), Some(time.idle), Some(deadlines))
    }

    def socket[A](
      server: SpoonbillService[Future],
      query: String,
      input: Queue[Future, Bytes] = Queue[Future, Bytes](),
      protocol: String = "json"
    )(check: WebSocketResponse[Future] => A): A = {
      val path     = PathAndQuery.fromString(s"/bridge/web-socket/session?$query")
      val request  = Request(Request.Method.Get, path, Nil, None, input.stream, cookie)
      val response = run(server.ws(WebSocketRequest(request, Seq(protocol))))
      try check(response)
      finally {
        run(response.release())
        run(input.cancelSignal)
      }
    }

    def pull(response: WebSocketResponse[Future]): String =
      run(response.output.pull()).getOrElse(fail("Socket ended unexpectedly")).asUtf8String

    def reject(server: SpoonbillService[Future], query: String): Unit = socket(server, query) { response =>
      response shouldBe a[WebSocketResponse.SendThenClose[?]]
      pull(response) shouldBe "[1]"
      run(response.output.pull()) shouldBe None
    }

    def get(server: SpoonbillService[Future], path: String) = {
      val address = PathAndQuery.fromString(path)
      read(run(server.http(Request(Request.Method.Get, address, Nil, None, Stream.empty, cookie))))
    }

    def close(): Unit =
      try target.close()
      finally {
        source.close()
        worker.drain()
      }
  }

  private def query(ref: PageRef) = s"$field=${RenderReference.encode(qsid, ref)}"

  private def withPair(check: Pair => Unit): Unit =
    spoonbill.SystemPropertyFixture.withSystemProperty("spoonbill.dev", "false") {
      val pair = new Pair
      try check(pair) finally pair.close()
    }

  private def withPage(check: (Pair, String, String, String) => Unit): Unit = withPair { pair =>
    val page = pair.loadPage()
    val stale   = page.copy(generation = page.generation + 1)
    val foreign = page.copy(store = StoreId(new UUID(0, 0)))
    check(pair, query(page), query(stale), query(foreign))
    pair.states shouldBe Vector(7)
    pair.destroyed shouldBe empty
    pair.time.advance(31.seconds)
    pair.destroyed shouldBe Vector(7)
  }

  "An owned service" should "refuse separate state storage and guarded sessions" in withPair { pair =>
    val base = pair.receiveConfig
    val storage = StateStorage.ephemeral[Future, Int]()
    val guarded = new GuardedPageFixture(None).sessions.config
    intercept[IllegalArgumentException] {
      buildSpoonbillService(base, Some(pair.target), suppliedStorage = Some(storage))
    }
    intercept[IllegalArgumentException] { buildSpoonbillService(guarded, Some(pair.target)) }
  }

  it should "reload on an unreadable first root and never substitute the initial value for an unreadable edit" in
    withPair { pair =>
      var acceptEdit = false
      given StateDeserializer[Int] = bytes =>
        spoonbill.state.javaSerialization.deserializer[Int].deserialize(bytes).filter(n => n == 7 || acceptEdit)
      val service = buildSpoonbillService(pair.receiveConfig, Some(pair.target), Some(pair.time.idle), Some(pair.deadlines))
      val unreadable = pair.run(pair.target.render(qsid.viewKey, 8, Millis(30000))(Future.successful)).toOption.get
      pair.get(service, pair.pollPath(unreadable)).body shouldBe "[1]"
      pair.access.isCompleted shouldBe false
      val page = pair.loadPage()
      pair.get(service, pair.pollPath(page)).frame shouldBe Some(1L)
      val access = pair.run(pair.access.future)
      pair.run(access.state) shouldBe 7
      intercept[InMemoryStateRepository.UnreadableComponentState](pair.run(access.transitionForce(_ + 1)))
      intercept[InMemoryStateRepository.UnreadableComponentState](pair.run(access.state))
      acceptEdit = true
      pair.run(access.state) shouldBe 8
    }

  it should "cancel the bound when the effect runtime cannot start a child" in withPair { pair =>
    val error = new IllegalStateException("child could not start")
    given Effect[Future] = Effect.future(Effect.FutureInstrumentation(beforeStart = () => throw error))
    val service = new SessionsService(pair.receiveConfig, new PageService(pair.receiveConfig),
      requiredTiming = Some(pair.deadlines), pageStore = Some(pair.target))
    pair.run(service.required(Future.unit).failed) should be theSameInstanceAs error
    pair.time.activeTimers shouldBe 0
  }

  it should "close a failed construction and give the next host the only lease slot" in withPair { pair =>
    val config = pair.receiveConfig
    val store = InMemoryStateRepository(pair.clock.store.limits.copy(instances = 1))
    val settings = InMemoryLease.Settings(Millis(5000), 4)
    val error = new IllegalStateException("timer cancellation failed")
    var installs = 0
    var cancellations = 0
    val timer = new InMemoryLease.Timer {
      def every(period: Millis)(tick: () => Unit): () => Unit = {
        installs += 1
        () => {
          cancellations += 1
          if (cancellations == 1) throw error
        }
      }
    }
    intercept[IllegalArgumentException] {
      ManagedPageService.open(config.copy(reporter = null)(config.executionContext), store, settings, timer)
    }
    installs shouldBe 0
    val invalid = config.copy(sessionIdleTimeout = Duration.Zero)(config.executionContext)
    val failure = intercept[IllegalArgumentException](ManagedPageService.open(invalid, store, settings, timer))
    failure.getSuppressed.toList shouldBe List(error)
    val host = ManagedPageService.open(config, store, settings, timer)
    try {
      intercept[InMemoryStateRepository.Rejected] {
        ManagedPageService.open(config, store, settings, timer)
      }.reason shouldBe Rejection.Capacity
    } finally host.close()
    host.close()
    ManagedPageService.open(config, store, settings, timer).close()
    installs shouldBe 4
    cancellations shouldBe installs
  }

  it should "retire a published view if its launch reports failure after dispatch" in withPair { pair =>
    val page = pair.loadPage()
    val error = new IllegalStateException("launch failed")
    var afterLaunch: () => Unit = () => ()
    given Effect[Future] = Effect.future(Effect.FutureInstrumentation(afterStart = _ => afterLaunch()))
    val config = pair.receiveConfig
    val input = Queue[Future, String]()
    val activity = Queue[Future, Unit]()
    val service = new SessionsService(config, new PageService(config), Some(pair.deadlines), Some(pair.time.idle),
      pageStore = Some(pair.target))
    afterLaunch = () => {
      afterLaunch = () => ()
      pair.run(Future.unit)
      service.ownedApps.contains(page) shouldBe true
      throw error
    }
    val started = service.createAppIfNeeded(qsid, Request(Request.Method.Get, PathAndQuery.Root, Nil, None, ()),
      input.stream, PollAdmissionMachine.Transport.Poll, Some(UUID.fromString(browser)), Some(activity.stream), Some(page))
    pair.run(started.failed) should be theSameInstanceAs error
    pair.run(input.cancelSignal)
    service.ownedApps shouldBe empty
    pair.time.activeTimers shouldBe 0
    pair.loadPage().generation should be > page.generation
  }

  it should "cancel a late idle handle even if shutdown already destroyed the view" in withPair { pair =>
    import pair.*
    type Timer = Scheduler.JobHandler[Future, Unit]
    val installed = Promise[Timer]()
    val late = Promise[Timer]()
    val delayed = new SessionsService.IdleTiming[Future] {
      def unsafeScheduleOnce(delay: FiniteDuration)(job: => Future[Unit]): Timer = fail("Unexpected synchronous timer")
      def scheduleOnce(delay: FiniteDuration)(job: => Future[Unit]): Future[Timer] = {
        installed.completeWith(time.idle.scheduleOnce(delay)(job))
        late.future
      }
    }
    val server = buildSpoonbillService(receiveConfig, Some(target), Some(delayed), Some(deadlines))
    get(server, pollPath(loadPage())).frame shouldBe Some(1L)
    val timer = pair.run(installed.future)
    target.close()
    pair.run(Future.unit)
    destroyed shouldBe Vector(7)
    time.activeTimers shouldBe 1
    late.success(timer)
    pair.run(Future.unit)
    time.activeTimers shouldBe 0
  }

  it should "ask a waiting poll to retry, retire without idle time and fence the closed host" in withPair { pair =>
    import pair.*
    val old = loadPage()
    poll(old).frame shouldBe Some(1L)
    val pending = pendingPoll(old, seen = 1)
    pending.isCompleted shouldBe false
    target.close()
    target.close()
    receiveTimer.fire()
    pair.run(target.active) shouldBe false
    read(pair.run(pending)) shouldBe retryPoll
    destroyed shouldBe Vector(7)
    time.activeTimers shouldBe 0
    val next = loadPage()
    poll(next) shouldBe retryPoll
    get(renderer, pollPath(next)).frame shouldBe Some(1L)
    time.advance(31.seconds)
    destroyed shouldBe Vector(7, 7)
  }

  it should "end a socket waiting for output before a blocked destructor returns" in withPair { pair =>
    import pair.*
    val gate = Promise[Unit]()
    teardown = () => gate.future
    socket(receiver, s"$cursor&resume=1&${query(loadPage())}") { live =>
      pull(live) shouldBe "@0"
      pull(live) should startWith("1:0:")
      val pending = live.output.pull()
      pair.run(Future.unit)
      pending.isCompleted shouldBe false
      target.close()
      pair.run(pending) shouldBe None
      destroyed shouldBe Vector(7)
      val fresh = loadPage()
      gate.success(())
      get(renderer, pollPath(fresh)).frame shouldBe Some(1L)
    }
  }

  it should "refuse a queued claim on shutdown before its worker runs" in withPair { pair =>
    import pair.*
    val page = loadPage()
    val first = pendingPoll(page, drain = false)
    first.isCompleted shouldBe false
    target.close()
    read(await(first)) shouldBe retryPoll
    time.activeTimers shouldBe 0
    get(renderer, pollPath(page)).frame shouldBe Some(1L)
    states shouldBe Vector(7)
  }

  it should "refuse a suspended setup and destroy its late result once" in withPair { pair =>
    import pair.*
    val gate = Promise[Unit]()
    setup = () => gate.future
    val first = pendingPoll(loadPage())
    access.isCompleted shouldBe true
    first.isCompleted shouldBe false
    target.close()
    read(pair.run(first)) shouldBe retryPoll
    val next = loadPage()
    setup = () => Future.unit
    val frame = get(renderer, pollPath(next))
    frame.frame shouldBe Some(1L)
    gate.success(())
    get(renderer, pollPath(next)) shouldBe frame
    states shouldBe Vector(7)
    destroyed shouldBe Vector(7)
  }

  it should "retire views of both the lost and current leases even if one teardown stalls" in withPair { pair =>
    import pair.*
    val gate = Promise[Unit]()
    teardown = () => gate.future
    poll(loadPage()).frame shouldBe Some(1L)
    replaceLeases()
    poll(loadPage()).frame shouldBe Some(1L)
    destroyed shouldBe empty
    target.close()
    pair.run(Future.unit)
    destroyed shouldBe Vector(7, 7)
    loadPage()
    gate.success(())
    time.advance(31.seconds)
    time.activeTimers shouldBe 0
    destroyed shouldBe Vector(7, 7)
  }

  it should "release the page if the idle watch cannot start" in withPair { pair =>
    val rejected = new SessionsService.IdleTiming[Future] {
      def unsafeScheduleOnce(delay: FiniteDuration)(job: => Future[Unit]): Scheduler.JobHandler[Future, Unit] =
        fail("Unexpected synchronous idle timer")
      def scheduleOnce(delay: FiniteDuration)(job: => Future[Unit]): Future[Scheduler.JobHandler[Future, Unit]] =
        Future.failed(new RejectedExecutionException("idle scheduler stopped"))
    }
    val server = buildSpoonbillService(pair.receiveConfig, Some(pair.target), Some(rejected), Some(pair.deadlines))
    val old = pair.loadPage()
    val path = PathAndQuery.fromString(pair.pollPath(old))
    pair.run(server.http(Request(Request.Method.Get, path, Nil, None, Stream.empty, cookie)))
    pair.destroyed shouldBe Vector(7)
    pair.poll(pair.loadPage()).frame shouldBe Some(1L)
  }

  "An unguarded page" should "bind only its own first socket and replay on the owning service" in withPage {
    (pair, render, stale, foreign) =>
      import pair.*
      intercept[InMemoryStateRepository.Rejected](loadPage()).reason shouldBe Rejection.Conflict
      val first = s"$cursor&resume=1"
      reject(receiver, render) // No plain socket, even with the right generation.
      reject(receiver, first)
      reject(receiver, s"$cursor&resume=2&$render")
      reject(receiver, s"page=$browser&seen=1&resume=1&$render")
      for (invalid <- List(stale, foreign, s"$field=bad", s"$render&$render"))
        reject(receiver, s"$first&$invalid")
      states shouldBe empty
      val frame = socket(receiver, s"$first&$render") { live =>
        live shouldBe a[WebSocketResponse.Duplex[?]]
        pull(live) shouldBe "@0"
        reject(renderer, s"$first&$render")
        reject(receiver, s"$cursor&resume=2&$stale")
        pull(live)
      }
      frame should startWith("1:0:")
      reject(renderer, s"$cursor&resume=2&$render")
      socket(receiver, s"$cursor&resume=2&$render") { resumed =>
        pull(resumed) shouldBe "@0"
        pull(resumed) shouldBe frame
      }
  }

  it should "check the generation on first poll, replay, message and file transfer" in withPage {
    (pair, render, stale, foreign) =>
      import pair.*
      val subscribe = s"/bridge/long-polling/session/subscribe?$cursor"
      val publish   = s"/bridge/long-polling/session/publish?$cursor"
      val download  = "/bridge/session/file/4/download"
      get(receiver, subscribe).body shouldBe "[1]"
      for (invalid <- List(stale, foreign, s"$field="))
        get(receiver, s"$subscribe&$invalid").body shouldBe "[1]"
      val first = get(receiver, s"$subscribe&$render")
      first.frame shouldBe Some(1L)
      get(renderer, s"$subscribe&$render").body shouldBe "[1]"
      get(receiver, s"$subscribe&$stale").body shouldBe "[1]"
      val rejected = Queue[Future, Bytes]()
      val wrong = PathAndQuery.fromString(s"$publish&$stale")
      val attempt = Request(Request.Method.Post, wrong, Nil, None, rejected.stream, cookie)
      pair.run(receiver.http(attempt)).status.code shouldBe 410
      pair.run(rejected.cancelSignal)
      get(receiver, s"$subscribe&$render") shouldBe first
      val heartbeat = pair.run(Stream(Bytes.wrap("""[6,"0"]""".getBytes("UTF-8"))).mat[Future]())
      val path = PathAndQuery.fromString(s"$publish&$render")
      pair.run(receiver.http(Request(Request.Method.Post, path, Nil, None, heartbeat, cookie))).status.code shouldBe 200
      get(receiver, s"/bridge/long-polling/session/subscribe?page=$browser&seen=1&$render").body shouldBe "[16]"
      get(receiver, download).status shouldBe 410
      get(receiver, s"$download?$stale").status shouldBe 410
      // Only a matching transfer can ask the live app about this unknown descriptor.
      get(receiver, s"$download?$render").status shouldBe 404
  }

  it should "keep the claim across renewal and release it before a blocked destroy callback" in withPair { pair =>
    import pair.*
    val first = loadPage()
    val frame = poll(first)
    clock.now = 9000
    receiveTimer.fire()
    renderTimer.fire()
    clock.now = 10000
    poll(first) shouldBe frame
    intercept[InMemoryStateRepository.Rejected](loadPage()).reason shouldBe Rejection.Conflict
    val gate = Promise[Unit]()
    teardown = () => gate.future
    time.advance(30.seconds)
    destroyed shouldBe Vector(7)
    val next = loadPage()
    val nextFrame = poll(next)
    nextFrame.frame shouldBe Some(1L)
    gate.success(())
    poll(first).body shouldBe "[1]"
    poll(next) shouldBe nextFrame
    states shouldBe Vector(7, 7)
  }

  it should "fence replay and in-flight inputs after a replacement reuses the same session key" in withPair { pair =>
    import pair.*
    val first = loadPage()
    poll(first).frame shouldBe Some(1L)
    val paths = List(
      s"/bridge/session/file/2/info?${query(first)}",
      s"/bridge/long-polling/session/publish?$cursor&${query(first)}"
    )
    val pending = paths.map { path =>
      val body = Queue[Future, Bytes]()
      val req = Request(Request.Method.Post, PathAndQuery.fromString(path), Nil, None, body.stream, cookie)
      val response = receiver.http(req)
      response.isCompleted shouldBe false
      body -> response
    }
    replaceLeases()
    val next = loadPage()
    val fresh = poll(next)
    fresh.frame shouldBe Some(1L)
    for ((body, result) <- pending) {
      pair.run(body.close())
      pair.run(result).status.code shouldBe 410
    }
    poll(first).body shouldBe "[1]"
    poll(next) shouldBe fresh
    get(receiver, s"/bridge/session/file/4/download?${query(first)}").status shouldBe 410
  }

  it should "stop handing out frames from a socket when only the replacement epoch is live" in withPair { pair =>
    import pair.*
    val old = query(loadPage())
    socket(receiver, s"$cursor&resume=1&$old") { live =>
      pull(live) shouldBe "@0"
      replaceLeases()
      val next = query(loadPage())
      socket(receiver, s"$cursor&resume=1&$next") { current =>
        pull(current) shouldBe "@0"
        pair.run(live.output.pull()) shouldBe None
        reject(receiver, s"$cursor&resume=2&$old")
        pull(current) should startWith("1:0:")
      }
    }
  }

  it should "discard a failed setup and allow a fresh render without restoring by key" in withPair { pair =>
    import pair.*
    val old = loadPage()
    val error = new IllegalStateException("failed setup")
    setup = () => Future.failed(error)
    pair.run(pendingPoll(old).failed) should be theSameInstanceAs error
    setup = () => Future.unit
    poll(old).body shouldBe "[1]"
    poll(loadPage()).frame shouldBe Some(1L)
    states shouldBe Vector(7)
  }

  it should "bound setup independently and ignore its late completion" in withPair { pair =>
    import pair.*
    val old = loadPage()
    val gate = Promise[Unit]()
    setup = () => gate.future
    val first = pendingPoll(old, drain = false)
    val expireSetup = lastDeadline
    pair.run(Future.unit)
    access.isCompleted shouldBe true
    first.isCompleted shouldBe false
    // Fire only the attach deadline. The extension's own bound is still pending.
    pair.run(expireSetup())
    read(pair.run(first)).body shouldBe "[1]"
    gate.isCompleted shouldBe false
    setup = () => Future.unit
    val next = loadPage()
    val frame = poll(next)
    frame.frame shouldBe Some(1L)
    gate.success(())
    poll(next) shouldBe frame
    states shouldBe Vector(7)
    destroyed shouldBe Vector(7)
  }

  it should "destroy the view and cancel its deadlines when the application executor rejects work" in withPair { pair =>
    import pair.*
    val page = loadPage()
    poll(page).frame shouldBe Some(1L)
    states shouldBe Vector(7)
    stopped = true
    time.advance(30.seconds)
    destroyed shouldBe Vector(7)
    time.activeTimers shouldBe 0
    pair.run(target.claim(page, Retention.Discard)(_ => Future.unit)) shouldBe Left(Rejection.Missing)
  }

  it should "start the setup deadline before dispatch and preserve an unclaimed page if it expires in the queue" in
    withPair { pair =>
      import pair.*
      val page = loadPage()
      val first = pendingPoll(page, drain = false)
      val expire = lastDeadline
      first.isCompleted shouldBe false
      await(expire())
      first.isCompleted shouldBe true
      read(pair.run(first)).body shouldBe "[1]"
      states shouldBe empty
      poll(page).frame shouldBe Some(1L)
    }

  it should "reserve before loading and refuse a response started in a lost epoch" in withPair { pair =>
    import pair.*
    val gate = Promise[Int]()
    loadState = () => gate.future
    val pending = requestPage()
    pending.isCompleted shouldBe false
    loadState = () => fail("A competing render must not enter the loader")
    intercept[InMemoryStateRepository.Rejected](loadPage()).reason shouldBe Rejection.Conflict
    replaceLeases()
    gate.success(7)
    intercept[InMemoryStateRepository.Rejected](pair.run(pending)).reason shouldBe Rejection.Lost
    loadState = () => Future.successful(7)
    poll(loadPage()).frame shouldBe Some(1L)
  }

  it should "refuse a cached frame at expiry and defer reload until the lease is replaced" in withPair { pair =>
    import pair.*
    val old = loadPage()
    poll(old).frame shouldBe Some(1L)
    val selected = pair.run(pendingPoll(old))
    clock.now = 10000
    poll(old) shouldBe retryPoll
    pair.run(selected.body.pull().failed) shouldBe SessionsService.MissingLocalView
    loadState = () => fail("No admission while expired")
    intercept[InMemoryStateRepository.Rejected](loadPage()).reason shouldBe Rejection.Lost
    replaceLeases()
    poll(old).body shouldBe "[1]"
  }

  it should "retire the view on an acknowledgement after expiry without needing an output pull" in withPair { pair =>
    import pair.*
    val incoming = Queue[Future, Bytes]()
    socket(receiver, s"$cursor&resume=1&${query(loadPage())}", incoming) { live =>
      pull(live) shouldBe "@0"
      pull(live) should startWith("1:0:")
      clock.now = 10000
      destroyed shouldBe empty
      pair.run(incoming.enqueue(Bytes.wrap("@1".getBytes("UTF-8"))))
      destroyed shouldBe Vector(7)
    }
  }

  it should "drop an encoded frame if its socket was replaced or its lease expired during encoding" in {
    for (takeover <- List(true, false)) withPair { pair =>
      import pair.*
      val render = query(loadPage())
      val entered = Promise[String]()
      val encoded = Promise[Bytes]()
      val server = encodedReceiver { message =>
        if (message == "@0") Future.successful(Bytes.wrap(message.getBytes("UTF-8")))
        else { entered.success(message); encoded.future }
      }
      socket(server, s"$cursor&resume=1&$render", protocol = "json-deflate") { first =>
        pull(first) shouldBe "@0"
        val pending = first.output.pull()
        val frame = pair.run(entered.future)
        frame should startWith("1:0:")
        pending.isCompleted shouldBe false
        def finishEncoding(): Unit = {
          encoded.success(Bytes.wrap(frame.getBytes("UTF-8")))
          pair.run(pending) shouldBe None
        }
        if (takeover) socket(server, s"$cursor&resume=2&$render") { next =>
          pull(next) shouldBe "@0"
          finishEncoding()
          pull(next) shouldBe frame
          destroyed shouldBe empty
        } else {
          replaceLeases()
          finishEncoding()
          destroyed shouldBe Vector(7)
        }
      }
    }
  }

  it should "reject an in-flight upload chunk and settle the HTTP request when the owner expires" in withPair { pair =>
    import pair.*
    val page = loadPage()
    poll(page).frame shouldBe Some(1L)
    val file = spoonbill.Context.FileHandler("report", 2L)(fileInput)
    val requested = await(access.future).downloadFileAsStream(file)
    val path = s"/bridge/long-polling/session/subscribe?page=$browser&seen=1&${query(page)}"
    val command = get(receiver, path).body
    command should startWith("[13,")
    val descriptor = "\"([^\"]+)\"".r.findAllMatchIn(command).drop(1).next().group(1)
    val url = PathAndQuery.fromString(s"/bridge/session/file/$descriptor?${query(page)}")
    val body = Queue[Future, Bytes]()
    val response = receiver.http(Request(Request.Method.Post, url, Nil, None, body.stream, cookie))
    val chunks = pair.run(requested)
    pair.run(body.enqueue(Bytes.wrap(Array[Byte](1))))
    pair.run(chunks.pull()).get.asArray.toList shouldBe List(1.toByte)
    val pending = chunks.pull()
    pending.isCompleted shouldBe false
    response.isCompleted shouldBe false
    replaceLeases()
    pair.run(body.enqueue(Bytes.wrap(Array[Byte](2))))
    pair.run(pending.failed) shouldBe SessionsService.MissingLocalView
    val refused = pair.run(response)
    refused.status.code shouldBe 410
    refused.contentLength shouldBe Some(0L)
    pair.run(body.cancelSignal)
  }

  for (size <- List(None, Some(2L))) {
    it should s"keep a download with size $size available for GET after HEAD cleanup" in withPair { pair =>
      import pair.*
      val page = loadPage()
      poll(page).frame shouldBe Some(1L)
      val chunks = pair.run(Stream(Bytes.wrap(Array[Byte](1, 2))).mat[Future]())
      pair.run(await(access.future).uploadFile("report", chunks, size, "text/plain"))
      val command = get(receiver, pollPath(page, seen = 1)).body
      command should startWith("[15,")
      val descriptor = "\"([^\"]+)\"".r.findFirstMatchIn(command).get.group(1)
      val url = PathAndQuery.fromString(s"/bridge/session/file/$descriptor/download?${query(page)}")
      def request(method: Request.Method) =
        pair.run(receiver.http(Request(method, url, Nil, None, Stream.empty, cookie)))

      val head = request(Request.Method.Head)
      head.status.code shouldBe 200
      head.contentLength shouldBe size
      head.header("Content-Type") shouldBe Some("text/plain")
      pair.run(head.body.cancel())
      val response = request(Request.Method.Get)
      response.status.code shouldBe 200
      response.contentLength shouldBe size
      pair.run(response.body.pull()).get.asArray.toList shouldBe List(1.toByte, 2.toByte)
      pair.run(response.body.pull()) shouldBe None
      request(Request.Method.Get).status.code shouldBe 404
    }
  }

  for (snapshot <- List(false, true)) {
    it should s"keep the selected file and its framing together through HEAD and a later GET (snapshot=$snapshot)" in withPair { pair =>
      import pair.*
      import java.nio.file.Files
      import spoonbill.effect.io.FileIO
      val page = loadPage()
      poll(page).frame shouldBe Some(1L)
      val path = Files.createTempFile("page-download", ".txt")
      try {
        Files.writeString(path, "old")
        val file = await(if (snapshot) FileIO.snapshot[Future](path, 3) else FileIO.download[Future](path))
        val expected = Option.when(snapshot)(3L)
        val route = spoonbill.server.HttpResponse.file[Future](file)
        route.contentLength shouldBe expected
        pair.run(await(access.future).uploadFile("report", file, "text/plain"))
        val command = get(receiver, pollPath(page, seen = 1)).body
        val descriptor = "\"([^\"]+)\"".r.findFirstMatchIn(command).get.group(1)
        val url = PathAndQuery.fromString(s"/bridge/session/file/$descriptor/download?${query(page)}")
        def request(method: Request.Method) =
          pair.run(receiver.http(Request(method, url, Nil, None, Stream.empty, cookie)))

        Files.writeString(path, "a longer replacement")
        val head = request(Request.Method.Head)
        head.contentLength shouldBe expected
        pair.run(head.body.cancel())
        val response = request(Request.Method.Get)
        response.contentLength shouldBe expected
        for (stream <- List(route.body, response.body)) {
          if (snapshot) {
            pair.run(stream.pull()).get.asUtf8String shouldBe "old"
            pair.run(stream.pull()) shouldBe None
          } else {
            pair.run(stream.pull().failed) shouldBe a[spoonbill.effect.StreamOpeningException]
            pair.run(stream.cancel())
          }
        }
        request(Request.Method.Get).status.code shouldBe 404
      } finally Files.deleteIfExists(path)
    }
  }

  it should "give an unsized response to one authorized GET and keep HEAD independent while serving" in withPair { pair =>
    import pair.*
    val page = loadPage()
    poll(page).frame shouldBe Some(1L)
    val chunks = Queue[Future, Bytes]()
    pair.run(await(access.future).uploadFile("report", chunks.stream, None, "text/plain"))
    val command = get(receiver, pollPath(page, seen = 1)).body
    val descriptor = "\"([^\"]+)\"".r.findFirstMatchIn(command).get.group(1)
    val path = s"/bridge/session/file/$descriptor/download"
    val url = PathAndQuery.fromString(s"$path?${query(page)}")
    def request(method: Request.Method) =
      receiver.http(Request(method, url, Nil, None, Stream.empty, cookie))

    // Neither a missing render reference nor another method may consume it.
    val missing = Request(Request.Method.Get, PathAndQuery.fromString(path), Nil, None, Stream.empty[Future, Bytes], cookie)
    pair.run(receiver.http(missing)).status.code shouldBe 410
    val rejected = Queue[Future, Bytes]()
    pair.run(receiver.http(Request(Request.Method.Post, url, Nil, None, rejected.stream, cookie))).status.code shouldBe 404
    pair.run(rejected.cancelSignal)

    val one = request(Request.Method.Get)
    val two = request(Request.Method.Get)
    val responses = List(pair.run(one), pair.run(two))
    responses.map(_.status.code).sorted shouldBe List(200, 404)
    val body = responses.find(_.status.code == 200).get.body
    val head = pair.run(request(Request.Method.Head))
    head.status.code shouldBe 200
    head.header("Content-Type") shouldBe Some("text/plain")
    pair.run(head.body.pull()) shouldBe None
    pair.run(head.body.cancel())
    for (n <- 1 to 3) {
      val read = body.pull()
      pair.run(chunks.offer(Bytes.wrap(Array(n.toByte))))
      pair.run(read).get.asArray.toList shouldBe List(n.toByte)
    }
    pair.run(body.cancel())
    pair.run(chunks.cancelSignal)
    pair.run(request(Request.Method.Get)).status.code shouldBe 404
    pair.run(request(Request.Method.Head)).status.code shouldBe 404
  }

  it should "refuse GET and HEAD on a replaced view before reading the offered file" in withPair { pair =>
    import pair.*
    val page = loadPage()
    poll(page).frame shouldBe Some(1L)
    val source = new Stream[Future, Bytes] {
      def pull(): Future[Option[Bytes]] = fail("read the stale download")
      def cancel(): Future[Unit] = Future.unit
    }
    pair.run(await(access.future).uploadFile("report", source, None))
    val command = get(receiver, pollPath(page, seen = 1)).body
    val id = "\"([^\"]+)\"".r.findFirstMatchIn(command).get.group(1)
    val url = PathAndQuery.fromString(s"/bridge/session/file/$id/download?${query(page)}")
    replaceLeases()
    for (method <- List(Request.Method.Head, Request.Method.Get))
      pair.run(receiver.http(Request(method, url, Nil, None, Stream.empty, cookie))).status.code shouldBe 410
  }

  for (method <- List(Request.Method.Get, Request.Method.Head)) {
    it should s"return 410 if the owner is lost at download selection ($method)" in withPair { pair =>
      import pair.*
      // Grant the app lookup and the route's live check. Refuse the next
      // check, made by the original frontend before it selects a source.
      var checks = 0
      var armed = false
      val service = checkedReceiver(() => {
        if (armed) checks += 1
        checks < 3
      })
      val page = loadPage()
      get(service, pollPath(page)).frame shouldBe Some(1L)
      val source = Queue[Future, Bytes]()
      pair.run(await(access.future).uploadFile("report", source.stream, None))
      val command = get(service, pollPath(page, seen = 1)).body
      val id = "\"([^\"]+)\"".r.findFirstMatchIn(command).get.group(1)
      val url = PathAndQuery.fromString(s"/bridge/session/file/$id/download?${query(page)}")
      armed = true
      val response = pair.run(service.http(Request(method, url, Nil, None, Stream.empty, cookie)))
      response.status.code shouldBe 410
      response.contentLength shouldBe Some(0L)
      checks should be >= 3
      pair.run(source.cancelSignal)
    }
  }

  it should "reject unsupported download methods even when request cancellation fails" in withPair { pair =>
    import pair.*
    val page = loadPage()
    poll(page).frame shouldBe Some(1L)
    val chunks = Queue[Future, Bytes]()
    pair.run(await(access.future).uploadFile("report", chunks.stream, None))
    val command = get(receiver, pollPath(page, seen = 1)).body
    val id = "\"([^\"]+)\"".r.findFirstMatchIn(command).get.group(1)
    val url = PathAndQuery.fromString(s"/bridge/session/file/$id/download?${query(page)}")
    for (method <- List(Request.Method.Put, Request.Method.Delete, Request.Method.Options)) {
      val broken = new Stream[Future, Bytes] {
        def pull(): Future[Option[Bytes]] = Future.successful(None)
        def cancel(): Future[Unit] = Future.failed(new IllegalStateException("cancel"))
      }
      pair.run(receiver.http(Request(method, url, Nil, None, broken, cookie))).status.code shouldBe 404
    }
    val response = pair.run(receiver.http(Request(Request.Method.Get, url, Nil, None, Stream.empty, cookie)))
    response.status.code shouldBe 200
    pair.run(response.body.cancel())
    pair.run(chunks.cancelSignal)
  }

  it should "reject a download chunk produced after the owner has expired" in withPair { pair =>
    import pair.*
    val page = loadPage()
    poll(page).frame shouldBe Some(1L)
    val chunks = Queue[Future, Bytes]()
    pair.run(await(access.future).uploadFile("report", chunks.stream, Some(1L)))
    val path = s"/bridge/long-polling/session/subscribe?page=$browser&seen=1&${query(page)}"
    val command = get(receiver, path).body
    command should startWith("[15,")
    val descriptor = "\"([^\"]+)\"".r.findFirstMatchIn(command).get.group(1)
    val url = PathAndQuery.fromString(s"/bridge/session/file/$descriptor/download?${query(page)}")
    val response = pair.run(receiver.http(Request(Request.Method.Get, url, Nil, None, Stream.empty, cookie)))
    response.status.code shouldBe 200
    val pending = response.body.pull()
    pending.isCompleted shouldBe false
    replaceLeases()
    pair.run(chunks.enqueue(Bytes.wrap(Array[Byte](1))))
    intercept[InMemoryStateRepository.Rejected](pair.run(pending)).reason shouldBe Rejection.Lost
    pair.run(chunks.cancelSignal)
  }
}
