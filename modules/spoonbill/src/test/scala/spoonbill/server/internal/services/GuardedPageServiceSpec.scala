package spoonbill.server.internal.services

import avocet.dsl.*
import avocet.dsl.html.*
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.concurrent.{Await, Future, Promise}
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*
import spoonbill.{Component, Context, Extension, Qsid, Router}
import spoonbill.core.auth.BrowserPolicy
import spoonbill.core.security.{DeviceId, SessionId}
import spoonbill.core.security.Identifiers.ConnectionId
import spoonbill.core.security.Versions.ViewOwnershipEpoch
import spoonbill.data.Bytes
import spoonbill.effect.{Effect, Queue, Scheduler, Stream}
import spoonbill.internal.TimerTestSupport.{Reports, Worker}
import spoonbill.server.*
import spoonbill.server.internal.BadRequestException
import spoonbill.snapshot.ViewSnapshotSession
import spoonbill.state.{IdGenerator, StateDeserializer, StateManager, StateSerializer}
import spoonbill.state.javaSerialization.*
import spoonbill.state.ownership.{GuardedPage, InMemoryLease, InMemoryPageStore, InMemoryStateRepository, PageStoreClock}
import spoonbill.state.ownership.{RemotePageStore, RemoteServiceFixture, StateRepository}
import spoonbill.state.ownership.StorageProtocol.*
import spoonbill.testExecution.defaultExecutor
import spoonbill.web.{PathAndQuery, Request}

class GuardedPageServiceSpec extends AnyFlatSpec with Matchers {
  private given Effect[Future] = Effect.futureEffect
  private val qsid = Qsid.of("guarded", "page")
  private val origin = "http://localhost"
  private val ids = new IdGenerator[Future] {
    def generateDeviceId()(implicit F: Effect[Future]): Future[DeviceId] = F.pure(qsid.deviceId)
    def generateSessionId()(implicit F: Effect[Future]): Future[SessionId] = F.pure(qsid.sessionId)
  }
  private val timer = new InMemoryLease.Timer {
    def every(period: Millis)(tick: () => Unit): () => Unit = () => ()
  }
  private val settings = InMemoryLease.Settings(Millis(5000), 4)
  private val limits = Limits(Millis(120000), Millis(30000), Millis(1000), Millis(5000), 2, 4, 4, 64, 8, 65536)
  private val location = "__spoonbill_location=%2F"
  private val guardEpoch = ViewOwnershipEpoch.fromLong(42L).toOption.get
  private def await[A](future: Future[A]): A = Await.result(future, 5.seconds)

  private class Access extends SessionAccessControl[Future, Int] {
    val rendered = new ConcurrentLinkedQueue[String]()
    val adopted = new ConcurrentLinkedQueue[Int]()
    val opens, resumes, closes, acknowledgements = new AtomicInteger()
    val closed = Promise[Unit]()
    @volatile var allowHttp = true
    @volatile var allowOpen = true
    @volatile var allowState = true
    @volatile var snapshots = Option.empty[ViewSnapshotSession[Future, Int]]
    @volatile var canResume = true
    @volatile var epoch = true
    @volatile var reconstruct = false
    @volatile var opening: () => Future[Unit] = () => Future.unit
    @volatile var connecting: () => Future[Unit] = () => Future.unit
    @volatile var acknowledging: () => Future[Unit] = () => Future.unit
    def authorizeHttp(request: Request.Head, state: Int): Future[Unit] = {
      rendered.add("authorize")
      if (allowHttp) Future.unit else Future.failed(new SessionAccessDenied)
    }
    override def prepareHttp(id: Qsid, request: Request.Head, state: Int): Option[Future[Unit]] = {
      rendered.add("prepare")
      Some(Future.unit)
    }
    private def guard(recovering: Boolean) = new SessionGuard[Future, Int] {
      val applicationStateInitialization =
        if (reconstruct) ApplicationStateInitialization.Reconstructed[Future](() => {
          acknowledgements.incrementAndGet()
          acknowledging()
        })
        else ApplicationStateInitialization.Retained[Future]()
      override val ownershipEpoch = Option.when((recovering || reconstruct) && epoch)(guardEpoch)
      override val viewSnapshots = snapshots
      def authorize(state: Int): Future[Unit] =
        if (allowState) Future.unit else Future.failed(new SessionAccessDenied)
      def connected(state: Int): Future[Int] = { adopted.add(state); connecting().map(_ => state + 1) }
      def close(): Future[Unit] = { closes.incrementAndGet(); closed.trySuccess(()); Future.unit }
    }
    def open(id: Qsid, request: Request.Head, connection: ConnectionId): Future[SessionGuard[Future, Int]] = {
      opens.incrementAndGet()
      if (allowOpen) opening().map(_ => guard(recovering = false))
      else Future.failed(new SessionAccessDenied)
    }
    override def resume(id: Qsid, request: Request.Head, connection: ConnectionId): Option[Future[SessionGuard[Future, Int]]] = {
      resumes.incrementAndGet()
      Option.when(canResume)(Future.successful(guard(recovering = true)))
    }

    private val completion = AuthenticationCompletionConfig[Future](
      policy = BrowserPolicy.parse("test-binding", "test-session", Set(origin), false, 60L, None).toOption.get,
      deliver = (_, _) => Future.successful(None),
      logout = (_, _) => Future.unit
    )
    val reports = new Reports
    val config = SpoonbillServiceConfig[Future, Int, Unit](
      idGenerator = ids, reporter = reports,
      stateLoader = (_, request) => Future.successful(request.param("start").fold(7)(_.toInt)),
      router = Router[Future, Int](PartialFunction.empty, {
        case path if path.asPath.mkString == "/counter" => n => Future.successful(n * 2)
      }),
      sessionMode = SessionMode.CustomGuard(this, Some(completion)),
      document = state => { rendered.add("document"); Html(body(p(s"count $state"))) }
    )
  }

  private final class Pair(retention: Retention) extends Access {
    private val repo = new ManagedPageService.GuardedRepository(limits, retention)
    val source = repo.open(config, settings, timer)
    val peer = repo.open(config, settings, timer)

    def render(): String = {
      val request = Request(Request.Method.Get, PathAndQuery.Root, Nil, None, Stream.empty[Future, Bytes])
      val response = await(source.service.http(request))
      response.header("Cache-Control") shouldBe Some("no-store")
      val html = await(response.body.fold(Bytes.empty)(_ ++ _)).asUtf8String
      html should include("auth:true")
      html should not include "wsr:true"
      html should include("count 7")
      val ref = "render:'([^']+)'".r.findFirstMatchIn(html).get.group(1)
      s"${RenderReference.Parameter}=$ref"
    }
    def attach(host: ManagedPageService[Future], query: String, from: String = origin) = {
      val url = PathAndQuery.fromString(s"/bridge/web-socket/page?$query")
      val request = Request(Request.Method.Get, url, Seq("Origin" -> from), None, Queue[Future, Bytes]().stream,
        Some("deviceId=guarded"))
      host.service.ws(WebSocketRequest(request, Seq("json")))
    }
    def reload(host: ManagedPageService[Future], query: String): Unit = {
      val response = await(attach(host, query))
      try {
        response shouldBe a[WebSocketResponse.SendThenClose[?]]
        await(response.output.pull()).get.asUtf8String shouldBe "[1]"
        await(response.output.pull()) shouldBe None
      } finally await(response.release())
    }
    def live(host: ManagedPageService[Future], ref: String): WebSocketResponse[Future] = {
      val response = await(attach(host, s"$location&$ref"))
      response shouldBe a[WebSocketResponse.Duplex[?]]
      response
    }
    def close(): Unit = try source.close() finally peer.close()
  }

  private def withPair(check: Pair => Unit): Unit =
    spoonbill.SystemPropertyFixture.withSystemProperty("spoonbill.dev", "false") {
      val pair = new Pair(Retention.KeepFor(Millis(30000)))
      try check(pair) finally pair.close()
    }

  /** Advance storage time independently of setup, idle and shutdown work. */
  private final class ManualHost(
    extensions: List[Extension[Future, Int, Unit]],
    idle: Option[SessionsService.IdleTiming[Future]],
    effect: Effect[Future]
  ) extends Access {
    private given Effect[Future] = effect
    val worker = new Worker
    val shutdown = new Worker
    val time = new LongPollingFixture.ManualTime(worker)
    val clock = new PageStoreClock(limits)
    private def client() = InMemoryPageStore.open[Future](clock.store, settings, new clock.Timer,
      reporter = reports, shutdownExecutor = shutdown).toOption.get
    val pages = client()
    val peer = client()
    private val store = new ManagedPageService.GuardedPages(pages, Retention.KeepFor(Millis(30000)))
    private var first = Option.empty[() => Future[Unit]]
    private val deadlines = new SessionsService.RequiredTiming[Future] {
      def scheduleOnce(delay: FiniteDuration)(job: => Future[Unit]): Future[Scheduler.JobHandler[Future, Unit]] = {
        if (first.isEmpty) first = Some(() => job)
        time.poll.scheduleOnce(delay)(job)
      }
    }
    var loader = config.stateLoader
    private val runtime =
      config.copy(extensions = extensions, stateLoader = (device, head) => loader(device, head))(worker)
    val service = new SessionsService(runtime, new PageService(runtime), Some(deadlines), idle.orElse(Some(time.idle)),
      drainTiming = Some(deadlines), guardedPages = Some(store))
    val ref = await(pages.render(qsid.viewKey, 7, Millis(30000))(Future.successful)).toOption.get
    val request = Request(Request.Method.Get, PathAndQuery.Root, Nil, None, ())
    val input = Queue[Future, String]()

    def drainAndAwait[A](task: Future[A]): A = { worker.drain(); await(task) }
    def start() = service.createAppIfNeeded(qsid, request, input.stream, reference = Some(ref))
    def attach(): SessionStart.Attached[Future] = drainAndAwait(start()).asInstanceOf[SessionStart.Attached[Future]]
    def expireSetup(): Unit = drainAndAwait(first.get())
    def close(): Unit = {
      pages.close()
      peer.close()
      shutdown.drain()
      worker.drain()
    }
  }

  private def withHost(
    extensions: List[Extension[Future, Int, Unit]] = Nil,
    idle: Option[SessionsService.IdleTiming[Future]] = None,
    effect: Effect[Future] = Effect.futureEffect
  )(check: ManualHost => Unit): Unit =
    spoonbill.SystemPropertyFixture.withSystemProperty("spoonbill.dev", "false") {
      val host = new ManualHost(extensions, idle, effect)
      try check(host) finally host.close()
    }

  "A guarded page" should "keep HTTP and origin checks ahead of first claim and refuse other protocols" in withPair { pair =>
    import pair.*
    allowHttp = false
    intercept[SessionAccessDenied](render())
    rendered.asScala.toList shouldBe List("authorize")
    rendered.clear()
    allowHttp = true
    val ref = render()
    rendered.asScala.toList shouldBe List("authorize", "prepare", "authorize", "document", "authorize")
    intercept[BadRequestException](await(attach(peer, ref, "http://elsewhere")))
    val stale = ref.takeWhile(_ != '.') + ".999"
    val foreign = s"${RenderReference.Parameter}=${new UUID(0, 0)}.1"
    for (query <- List(location, stale, foreign, s"$ref&$ref", s"$ref&resume=1")) reload(peer, query)
    val poll = PathAndQuery.fromString(s"/bridge/long-polling/page/subscribe?$ref")
    val request = Request(Request.Method.Get, poll, Nil, None, Stream.empty[Future, Bytes], Some("deviceId=guarded"))
    await(peer.service.http(request)).status.code shouldBe 404
    opens.get() shouldBe 0
    resumes.get() shouldBe 0
    allowOpen = false
    intercept[SessionAccessDenied](live(peer, ref))
    allowOpen = true
    val first = live(peer, ref)
    try reload(source, ref)
    finally await(first.release())
    opens.get() shouldBe 2
    closes.get() shouldBe 1
    adopted.asScala.toList shouldBe List(7)
  }

  for (cleanupFirst <- List(false, true)) {
    val winner = if (cleanupFirst) "teardown" else "storage shutdown"
    it should s"deny setup when $winner wins just before readiness" in {
      var afterStart: () => Unit = () => ()
      val effect = Effect.future(Effect.FutureInstrumentation(afterStart = _ => afterStart()))
      withHost(effect = effect) { host =>
        var stopped = false
        afterStart = () => {
          // The first child after local publication is the terminal watcher.
          // Let shutdown fence storage before the readiness frame is built.
          if (await(host.service.getApp(qsid)).isDefined) {
            afterStart = () => ()
            stopped = true
            host.pages.close()
            if (cleanupFirst) {
              host.shutdown.drain()
              host.worker.drain()
              host.closes.get() shouldBe 1
            }
          }
        }
        val error = host.drainAndAwait(host.start().failed)
        stopped shouldBe true
        error shouldBe a[SessionAccessDenied]
        host.closes.get() shouldBe 1
        await(host.service.getApp(qsid)) shouldBe None
      }
    }
  }

  it should "retire silently if storage closes before the queued extension check runs" in {
    var delivered = false
    val extension = Extension.pure[Future, Int, Unit]("pending")(_ =>
      Extension.Handlers[Future, Int, Unit](onState = _ => { delivered = true; Future.unit }))
    withHost(extensions = List(extension)) { host =>
      val start = host.start()
      while (!start.isCompleted && host.worker.pending > 0) host.worker.one()
      await(start) shouldBe a[SessionStart.Attached[?]]
      host.pages.close()
      // The extension runs before the host's shutdown signal. Its own
      // check must detect the lost lease and retire the view.
      host.shutdown.pending shouldBe 1
      host.worker.drain()
      delivered shouldBe false
      host.closes.get() shouldBe 1
      host.reports.errors shouldBe empty
    }
  }

  it should "refuse all HTTP transfer operations immediately without taking the source or retiring the page" in withHost() { host =>
    import host.*
    val attached = attach()
    val canceled = new AtomicInteger
    val offered = new Stream[Future, Bytes] {
      def pull(): Future[Option[Bytes]] = fail("unused file")
      def cancel(): Future[Unit] = { canceled.incrementAndGet(); Future.unit }
    }
    try {
      val app = await(service.getApp(qsid)).get
      val browser = app.topLevelComponentInstance.browserAccess
      val id = avocet.Id("1")
      val handler = Context.FileHandler("file", 1L)(new Context.ElementId(Some("file")))
      val calls = List(browser.uploadFile("report", offered, None), app.frontend.listFiles(id),
        app.frontend.uploadFile(id, handler), app.frontend.uploadForm(id))
      calls.foreach { result =>
        result.isCompleted shouldBe true
        await(result.failed) shouldBe a[FileBridgeUnavailable]
      }
      drainAndAwait(browser.transitionForce(_ + 1))
      drainAndAwait(browser.state) shouldBe 9
    } finally drainAndAwait(attached.release())
    canceled.get() shouldBe 0
    await(offered.cancel())
  }

  for (ending <- List("lease expiry", "host close")) {
    it should s"refuse transitions quietly before retirement after $ending" in withHost() { host =>
      import host.*
      val attached = attach()
      try {
        val browser = await(service.getApp(qsid)).get.topLevelComponentInstance.browserAccess
        drainAndAwait(browser.transition(_ + 1))
        drainAndAwait(browser.state) shouldBe 9
        if (ending == "lease expiry") clock.now = limits.leaseFor.value
        else {
          // The read succeeds but the store shuts down before the write.
          drainAndAwait(browser.transition { state => pages.close(); state + 1 })
          shutdown.pending shouldBe 1
        }
        var ran = false
        drainAndAwait(browser.transition { state => ran = true; state + 1 })
        val error = intercept[StateRepository.Rejected](drainAndAwait(browser.transitionForce(_ + 1)))
        error.reason shouldBe Rejection.Lost
        ran shouldBe false
        closes.get() shouldBe 0
        shutdown.drain()
      } finally drainAndAwait(attached.release())
      closes.get() shouldBe 1
      reports.errors shouldBe empty
      if (ending == "host close")
        await(peer.recover(ref, Retention.Discard)(_.manager.read[Int](avocet.Id.TopLevel))) shouldBe Right(Some(9))
    }
  }

  private val heartbeat = """[6,"0:x"]"""

  private final class RemoteHost(f: RemoteServiceFixture) extends Access {
    val shutdown = new Worker
    val pages = f.keep(RemotePageStore.open(f.clients, f.workers, f.settings, f.timer, reports,
      nanoTime = () => f.now.millis.toNanos, guarded = true, notifications = shutdown)(identity))
    await(pages.registration)
    val ref = await(pages.renderLoaded(qsid.viewKey, Millis(30000))(Future.successful(7))(
      (page, _) => Future.successful(page))).toOption.get
    val service = new SessionsService(config, new PageService(config),
      guardedPages = Some(new ManagedPageService.GuardedPages(pages, Retention.Discard)))
    val request = Request(Request.Method.Get, PathAndQuery.Root, Nil, None, ())
    val input = Queue[Future, String]()
    val attached = await(service.createAppIfNeeded(qsid, request, input.stream,
      reference = Some(ref))).asInstanceOf[SessionStart.Attached[Future]]
  }

  private def withRemoteHost(check: RemoteHost => Unit): Unit =
    scala.util.Using.resource(new RemoteServiceFixture(namespace = Namespace.Guarded)) { f =>
      val host = new RemoteHost(f)
      try check(host) finally await(host.attached.release())
      host.closes.get() shouldBe 1
      host.reports.errors shouldBe empty
    }

  it should "refuse transitions quietly while remote shutdown is queued" in withRemoteHost { host =>
    import host.*
    val browser = await(service.getApp(qsid)).get.topLevelComponentInstance.browserAccess
    pages.close()
    await(pages.termination)
    await(browser.transition(_ + 1))
    // The forced turn waits behind the ordinary one, and its caller still sees the refusal.
    intercept[StateRepository.Rejected](await(browser.transitionForce(_ + 1))).reason shouldBe Rejection.Lost
    closes.get() shouldBe 0
  }

  it should "retire quietly on a heartbeat while remote shutdown is queued" in withRemoteHost { host =>
    import host.*
    await(input.enqueue(heartbeat))
    await(attached.outgoing.collect { case "[16]" => () }.pull()) shouldBe Some(())
    pages.close()
    await(pages.termination)
    closes.get() shouldBe 0
    await(input.enqueue(heartbeat))
    // The heartbeat must retire the view without the queued shutdown notification.
    await(input.cancelSignal)
    await(closed.future)
    shutdown.drain()
  }

  it should "preserve a guarded read failure unrelated to lease loss" in withHost() { host =>
    val failure = new InMemoryStateRepository.Rejected(Rejection.Capacity)
    given StateDeserializer[Int] = _ => throw failure
    val slot = await(host.pages.guarded(host.ref, Retention.Discard)).get
    val attach = new GuardedSessionLifecycle(host.service, qsid, host.request, host.input.stream, host,
      Right(slot), None, None, Some(host.pages)).start()
    host.drainAndAwait(attach.failed) should be theSameInstanceAs failure
    host.closes.get() shouldBe 1
  }

  it should "cancel input when the service rejects an absent or stale render before opening a guard" in withHost() { host =>
    for (reference <- List(None, Some(host.ref.copy(generation = host.ref.generation + 1)))) {
      val input = Queue[Future, String]()
      val result = host.service.createAppIfNeeded(qsid, host.request, input.stream, reference = reference)
      host.drainAndAwait(result) shouldBe SessionStart.Reload[Future]()
      input.cancelSignal.isCompleted shouldBe true
    }
    host.opens.get() shouldBe 0
  }

  it should "require independent resume authority and reset the whole document for the recovered state" in withPair { pair =>
    import pair.*
    val ref = render()
    await(live(peer, ref).release())
    reload(source, ref) // Missing application location.
    resumes.get() shouldBe 0
    canResume = false
    reload(source, s"$location&$ref")
    canResume = true
    epoch = false
    reload(source, s"$location&$ref")
    closes.get() shouldBe 2
    epoch = true
    val recovered = live(source, ref)
    try {
      val reset = Iterator.fill(6)(await(recovered.output.pull()).get.asUtf8String).find(_.startsWith("[19,")).get
      reset should startWith("[19,\"42\",")
      reset should include(ref.split("=").last)
      adopted.asScala.toList shouldBe List(7, 8)
      resumes.get() shouldBe 3
      opens.get() shouldBe 1
    } finally await(recovered.release())
  }

  it should "recover the committed root without giving the old child's state to its replacement" in withHost() { host =>
    val ctx = Context[Future, Int, Unit]
    import ctx.*
    val loaded = Promise[String]()
    var previous = Vector.empty[String]
    var replacement = Vector.empty[String]
    val old = new Component[Future, String, Unit, Unit]((_: Unit) => loaded.future) {
      def render(parameters: Unit, state: String): context.Node = {
        previous :+= state
        div(state)
      }
    }
    val next = Component[Future, String, Unit, Unit]("fresh", "replacement") { (_, _, state) =>
      replacement :+= state
      div(state)
    }
    val config = host.config.copy(document = root => {
      val child = if (root < 9) old else next
      Html(body(child(())))
    })(host.worker)
    val keep = Retention.KeepFor(Millis(30000))
    def sessions(pages: InMemoryPageStore[Future]) =
      new SessionsService(config, new PageService(config), idleTiming = Some(host.time.idle),
        guardedPages = Some(new ManagedPageService.GuardedPages(pages, keep)))

    val slot = await(host.pages.guarded(host.ref, keep)).get
    val acquired = Promise[StateManager[Future]]()
    val observed = new GuardedPage[Future] {
      export slot.{page, recovering, live, release, acquireProjected, confirmReconstruction}
      def acquire(reconstruct: Boolean) = slot.acquire(reconstruct).map { result =>
        result.foreach(acquired.success)
        result
      }
    }
    val first = new GuardedSessionLifecycle(sessions(host.pages), qsid, host.request, host.input.stream,
      host, Right(observed), None, None, Some(host.pages)).start()
    val attached = host.drainAndAwait(first).asInstanceOf[SessionStart.Attached[Future]]
    try {
      loaded.success("old editor")
      host.worker.drain()
      previous should contain("old editor")
      // Commit the parent change without delivering its render notification.
      // Retirement now precedes removal of the child at the same DOM address.
      await(await(acquired.future).write(avocet.Id.TopLevel, 9))
      replacement shouldBe empty
    } finally host.drainAndAwait(attached.release())

    val request = host.request.withParam("__spoonbill_location", "/")
    val recovered = host.drainAndAwait(sessions(host.peer).createAppIfNeeded(qsid, request,
      Queue[Future, String]().stream, reference = Some(host.ref))).asInstanceOf[SessionStart.Attached[Future]]
    try {
      host.resumes.get() shouldBe 1
      host.adopted.asScala.toList shouldBe List(7, 9)
      replacement.distinct shouldBe Vector("fresh")
    } finally host.drainAndAwait(recovered.release())
  }

  it should "deny recovery if the retained root cannot be decoded" in withHost() { host =>
    host.drainAndAwait(host.attach().release())
    given StateDeserializer[Int] = _ => None
    val config = host.config.copy()(host.worker)
    val pages = new ManagedPageService.GuardedPages(host.peer, Retention.Discard)
    val service = new SessionsService(config, new PageService(config), guardedPages = Some(pages))
    val request = host.request.withParam("__spoonbill_location", "/")
    val attempt = service.createAppIfNeeded(qsid, request, Queue[Future, String]().stream, reference = Some(host.ref))
    intercept[SessionAccessDenied](host.drainAndAwait(attempt))
    host.resumes.get() shouldBe 1
    host.adopted.asScala.toList shouldBe List(7)
    host.closes.get() shouldBe 2
    await(service.getApp(qsid)) shouldBe None
  }

  it should "refresh CSS and recover retained state under a new guard epoch in development mode" in {
    spoonbill.SystemPropertyFixture.withSystemProperty("spoonbill.dev", "true") {
      def checkStartup(response: WebSocketResponse[Future]): Unit = {
        def frame() = await(response.output.pull()).map(_.asUtf8String.replace(" ", ""))
        frame() shouldBe Some("[17]")
        frame() shouldBe Some("[8]")
      }
      val pair = new Pair(Retention.KeepFor(Millis(30000)))
      try {
        val ref = pair.render()
        val first = pair.live(pair.peer, ref)
        try checkStartup(first)
        finally await(first.release())

        val recovered = pair.live(pair.source, ref)
        try {
          checkStartup(recovered)
          val reset = await(recovered.output.pull()).get.asUtf8String
          reset should startWith("[19,\"42\",")
          reset should include(ref.split("=").last)
          pair.opens.get() shouldBe 1
          pair.resumes.get() shouldBe 1
          pair.adopted.asScala.toList shouldBe List(7, 8)
        } finally await(recovered.release())
      } finally pair.close()
    }
  }

  it should "reconstruct from the checked route on first claim and resume" in withPair { pair =>
    import pair.*
    val ref = render()
    reconstruct = true
    reload(peer, ref)
    intercept[SessionAccessDenied](await(attach(peer, s"__spoonbill_location=%2Fbridge%2Fview&$ref")))
    adopted.isEmpty shouldBe true
    acknowledgements.get() shouldBe 0
    def rebuild(host: ManagedPageService[Future], start: Int): Unit = {
      val url = s"__spoonbill_location=%2Fcounter%3Fstart%3D$start&$ref"
      val response = await(attach(host, url))
      try {
        response shouldBe a[WebSocketResponse.Duplex[?]]
        val reset = Iterator.fill(6)(await(response.output.pull()).get.asUtf8String).find(_.startsWith("[19,")).get
        reset should startWith("[19,\"42\",")
        reset should include(s"count ${2 * start + 1}")
      } finally await(response.release())
    }
    rebuild(peer, 10)
    epoch = false
    reload(source, s"$location&$ref")
    epoch = true
    rebuild(source, 15)
    reconstruct = false
    await(live(peer, ref).release())
    adopted.asScala.toList shouldBe List(20, 30, 31)
    acknowledgements.get() shouldBe 2
  }

  it should "preserve a fresh render when reconstruction has no epoch" in withPair { pair =>
    import pair.*
    val ref = render()
    reconstruct = true
    epoch = false
    intercept[SessionAccessDenied](live(peer, ref))
    closes.get() shouldBe 1
    reconstruct = false
    epoch = true
    allowState = false
    intercept[SessionAccessDenied](live(peer, ref))
    closes.get() shouldBe 2
    adopted.isEmpty shouldBe true
    allowState = true
    await(live(source, ref).release())
    resumes.get() shouldBe 1
    adopted.asScala.toList shouldBe List(7)
  }

  it should "reject a projected snapshot before claiming a page for reconstruction" in withPair { pair =>
    import pair.*
    val ref = render()
    reconstruct = true
    snapshots = Some(new ViewSnapshotSession[Future, Int] {
      // Matching epochs leave only the repository policy to reject this session.
      def ownerEpoch = guardEpoch
      def initialize(fresh: Int) = fail("Unexpected projected initialization")
      def commit(candidate: Int) = fail("Unexpected projected write")
    })
    intercept[SessionAccessDenied](live(peer, ref))
    acknowledgements.get() shouldBe 0
    adopted.isEmpty shouldBe true
    snapshots = None
    await(live(source, ref).release())
    resumes.get() shouldBe 0
    acknowledgements.get() shouldBe 1
  }

  it should "discard the provisional root on denied authorization or failed acknowledgement" in withPair { pair =>
    import pair.*
    reconstruct = true
    val denied = render()
    allowState = false
    intercept[SessionAccessDenied](live(peer, denied))
    acknowledgements.get() shouldBe 0
    allowState = true
    reload(source, s"$location&$denied")
    val failed = render()
    val error = new IllegalStateException("guard refused reconstruction")
    acknowledging = () => Future.failed(error)
    intercept[IllegalStateException](live(source, failed)) should be theSameInstanceAs error
    acknowledgements.get() shouldBe 1
    reload(peer, s"$location&$failed")
    resumes.get() shouldBe 0
  }

  it should "skip a queued reconstruction loader when setup has already expired" in withHost() { host =>
    import host.*
    reconstruct = true
    var loaded = false
    loader = (_, _) => { loaded = true; Future.successful(7) }
    val pending = start()
    worker.one() // Open the guard and acquire the page, leaving the loader queued.
    opens.get() shouldBe 1
    await(peer.guarded(ref, Retention.Discard)) shouldBe None
    worker.pending should be > 0
    expireSetup()
    intercept[SessionAccessDenied](await(pending))
    loaded shouldBe false
    closes.get() shouldBe 1
  }

  it should "cancel input as soon as a reconstruction loader returns after expiry" in withHost() { host =>
    import host.*
    reconstruct = true
    val result = Promise[Int]()
    loader = (_, _) => result.future
    val pending = start()
    worker.drain()
    expireSetup()
    val cancelled = input.cancelSignal
    cancelled.isCompleted shouldBe false
    // Future continuations run inline. Cleanup must start even if the worker
    // cannot run the next routing task to check ownership again.
    result.success(7)
    cancelled.isCompleted shouldBe true
    intercept[SessionAccessDenied](drainAndAwait(pending))
    adopted.isEmpty shouldBe true
    closes.get() shouldBe 1
  }

  it should "deny a reconstruction that loses its lease during root serialization" in withHost() { host =>
    host.reconstruct = true
    given StateSerializer[Int] = state => {
      host.clock.now = limits.leaseFor.value
      serializer[Int].serialize(state)
    }
    val slot = await(host.pages.guarded(host.ref, Retention.KeepFor(Millis(30000)))).get
    val pending = new GuardedSessionLifecycle(host.service, qsid, host.request, host.input.stream, host,
      Right(slot), None, None, Some(host.pages)).start()
    intercept[SessionAccessDenied](host.drainAndAwait(pending))
    host.clock.now shouldBe limits.leaseFor.value
    host.acknowledgements.get() shouldBe 0
    await(host.service.getApp(qsid)) shouldBe None
  }

  it should "authorize the decoded root before acknowledging a reconstruction" in withHost() { host =>
    host.reconstruct = true
    // The connected value is approved. Simulate a codec producing a value
    // that the guard no longer allows, before application initialization.
    given StateDeserializer[Int] = _ => {
      host.allowState = false
      Some(99)
    }
    val slot = await(host.pages.guarded(host.ref, Retention.KeepFor(Millis(30000)))).get
    val pending = new GuardedSessionLifecycle(host.service, qsid, host.request, host.input.stream, host,
      Right(slot), None, None, Some(host.pages)).start()
    intercept[SessionAccessDenied](host.drainAndAwait(pending))
    host.adopted.asScala.toList shouldBe List(7)
    host.allowState shouldBe false
    host.acknowledgements.get() shouldBe 0
    await(host.peer.guarded(host.ref, Retention.Discard)) shouldBe None
  }

  it should "discard a reconstructed root if setup expires while acknowledgement is pending" in withHost() { host =>
    import host.*
    reconstruct = true
    val gate = Promise[Unit]()
    acknowledging = () => gate.future
    val pending = start()
    try {
      worker.drain()
      acknowledgements.get() shouldBe 1
      await(service.getApp(qsid)) shouldBe None
      expireSetup()
      await(peer.guarded(ref, Retention.Discard)) shouldBe None
    } finally gate.success(())
    intercept[SessionAccessDenied](drainAndAwait(pending))
    await(peer.guarded(ref, Retention.Discard)) shouldBe None
    closes.get() shouldBe 1
    time.activeTimers shouldBe 0
  }

  it should "discard the earlier retained root on host loss during reconstruction" in withPair { pair =>
    import pair.*
    val ref = render()
    await(live(peer, ref).release())
    reconstruct = true
    val entered = Promise[Unit]()
    val gate = Promise[Unit]()
    acknowledging = () => { entered.success(()); gate.future }
    val pending = attach(source, s"$location&$ref")
    try {
      await(entered.future)
      resumes.get() shouldBe 1
      source.close()
      // The peer must find neither the old root nor its unconfirmed replacement.
      reconstruct = false
      reload(peer, s"$location&$ref")
    } finally gate.success(())
    intercept[SessionAccessDenied](await(pending))
    reload(peer, s"$location&$ref")
    resumes.get() shouldBe 1
  }

  it should "refuse an open that lost the race to a different host without consuming its retained state" in withPair { pair =>
    import pair.*
    val ref = render()
    val entered = Promise[Unit]()
    val gate = Promise[Unit]()
    opening = () => { entered.success(()); gate.future }
    val late = attach(peer, s"$location&$ref")
    await(entered.future)
    opening = () => Future.unit
    await(live(source, ref).release())
    gate.success(())
    val refused = await(late)
    refused shouldBe a[WebSocketResponse.SendThenClose[?]]
    await(refused.release())
    closes.get() shouldBe 2
    await(live(peer, ref).release())
    adopted.asScala.toList shouldBe List(7, 8)
  }

  it should "retire a connected guard on host shutdown and refuse queued output" in withPair { pair =>
    import pair.*
    val ref = render()
    val first = live(peer, ref)
    peer.close()
    await(closed.future)
    await(first.output.pull().recover { case _: SessionAccessDenied => None }) shouldBe None
    await(first.release())
    closes.get() shouldBe 1
    await(live(source, ref).release())
    adopted.asScala.toList shouldBe List(7, 8)
  }

  it should "isolate its namespace from unguarded services" in withPair { pair =>
    val repo = new ManagedPageService.GuardedRepository(limits, Retention.Discard)
    intercept[IllegalArgumentException] {
      repo.open(pair.config.copy(sessionMode = SessionMode.Legacy[Future, Int]()), settings, timer)
    }
  }

  it should "skip a queued guard open after setup expires and leave the page fresh" in withHost() { host =>
    import host.*
    val pending = start()
    pending.isCompleted shouldBe false
    worker.pending should be > 0
    expireSetup()
    await(pending) shouldBe SessionStart.Reload[Future]()
    opens.get() shouldBe 0
    time.activeTimers shouldBe 0
    await(pages.claim(ref, Retention.Discard)(_ => Future.unit)) shouldBe Right(())
  }

  it should "fence a buffered control frame at lease expiry before any shutdown or cleanup" in withHost() { host =>
    import host.*
    val live = attach()
    // The first frame resets event counters. It has no producer authorization
    // of its own, so only the transport's final owner check can refuse it.
    clock.now = limits.leaseFor.value
    closes.get() shouldBe 0
    await(service.getApp(qsid)) shouldBe defined
    intercept[SessionAccessDenied](drainAndAwait(live.outgoing.pull()))
    drainAndAwait(live.release())
  }

  for (ending <- List("lease expiry", "host close")) {
    it should s"retire quietly on a heartbeat after $ending without another output pull" in withHost() { host =>
      import host.*
      val live = attach()
      drainAndAwait(live.outgoing.pull()).map(_.replace(" ", "")) shouldBe Some("[17]")
      // Heartbeats need no state read or user callback and cannot fail a
      // separate guard check. The same input keeps a live connection open.
      drainAndAwait(input.enqueue(heartbeat))
      drainAndAwait(live.outgoing.collect { case "[16]" => () }.pull()) shouldBe Some(())
      if (ending == "lease expiry") clock.now = limits.leaseFor.value
      else pages.close()
      closes.get() shouldBe 0
      drainAndAwait(input.enqueue(heartbeat))
      closes.get() shouldBe 1
      await(input.cancelSignal)
      await(service.getApp(qsid)) shouldBe None
      time.activeTimers shouldBe 0
      shutdown.drain()
      drainAndAwait(live.release())
      reports.errors shouldBe empty
    }
  }

  it should "report a malformed guarded frame once and retire the view" in withHost() { host =>
    import host.*
    val live = attach()
    drainAndAwait(input.enqueue("not a frame"))
    await(input.cancelSignal)
    closes.get() shouldBe 1
    drainAndAwait(live.release())
    reports.errors.map(_._1) shouldBe Vector("Unhandled error")
    reports.errors.head._2.getMessage shouldBe "Invalid protocol frame"
  }

  it should "preserve a denial from the transport while the owner is live" in withHost() { host =>
    import host.*
    val live = attach()
    val denied = new SessionAccessDenied
    drainAndAwait(input.fail(denied))
    await(input.cancelSignal)
    closes.get() shouldBe 1
    drainAndAwait(live.release())
    reports.errors shouldBe Vector("Unhandled error" -> denied)
  }

  it should "preserve a denial from rearming the idle timer after a live owner check" in {
    val timers = new LongPollingFixture.ManualTime(new Worker)
    val denied = new SessionAccessDenied
    var refuse = false
    val idle = new SessionsService.IdleTiming[Future] {
      export timers.idle.scheduleOnce
      def unsafeScheduleOnce(delay: FiniteDuration)(job: => Future[Unit]): Scheduler.JobHandler[Future, Unit] =
        if (refuse) throw denied else timers.idle.unsafeScheduleOnce(delay)(job)
    }
    withHost(idle = Some(idle)) { host =>
      import host.*
      val live = attach()
      refuse = true
      drainAndAwait(input.enqueue(heartbeat))
      await(input.cancelSignal)
      drainAndAwait(live.release())
      timers.activeTimers shouldBe 0
      reports.errors shouldBe Vector("Unhandled error" -> denied)
    }
  }

  it should "release the page on setup expiry while connected is still waiting" in withHost() { host =>
    import host.*
    val gate = Promise[Unit]()
    connecting = () => gate.future
    val pending = start()
    try {
      worker.drain()
      adopted.asScala.toList shouldBe List(7)
      await(peer.guarded(ref, Retention.Discard)) shouldBe None
      expireSetup() // Leave the connected call's own deadline alone.
      pending.isCompleted shouldBe false
      closes.get() shouldBe 0
      await(peer.recover(ref, Retention.Discard)(_.manager.read[Int](avocet.Id.TopLevel))) shouldBe Right(Some(7))
    } finally gate.success(())
    intercept[SessionAccessDenied](drainAndAwait(pending))
    closes.get() shouldBe 1
    time.activeTimers shouldBe 0
  }

  it should "release storage and the attachment when cancelling the idle timer throws" in {
    val error = new IllegalStateException("Idle timer cancellation failed")
    val throwing = new SessionsService.IdleTiming[Future] {
      type Timer = Scheduler.JobHandler[Future, Unit]
      def unsafeScheduleOnce(delay: FiniteDuration)(job: => Future[Unit]): Timer = new Timer {
        def unsafeCancel(): Unit = throw error
        def cancel(): Future[Unit] = Future.failed(error)
        def result: Future[Unit] = Future.never
      }
      def scheduleOnce(delay: FiniteDuration)(job: => Future[Unit]): Future[Timer] =
        fail("Unexpected asynchronous idle timer")
    }
    withHost(idle = Some(throwing)) { host =>
      import host.*
      drainAndAwait(attach().release())
      reports.errors.map(_._2) should contain(error)
      closes.get() shouldBe 1
      await(peer.recover(ref, Retention.Discard)(_.manager.read[Int](avocet.Id.TopLevel))) shouldBe Right(Some(8))
      val next = ConnectionId.fromUuid(UUID.randomUUID())
      service.claimAttachment(qsid, next) shouldBe true
      service.releaseAttachment(qsid, next)
    }
  }

  it should "detach the shutdown listener when a guarded view retires" in withHost() { host =>
    import host.*
    drainAndAwait(attach().release())
    closes.get() shouldBe 1
    pages.close()
    shutdown.pending shouldBe 0
  }

  it should "stop component and extension admission before releasing storage on EOF" in {
    val first = Promise[Unit]()
    val paused = Promise[Unit]()
    val reply = Promise[Unit]()
    var second = false
    val extensions = List(
      Extension.pure[Future, Int, Unit]("first")(_ => Extension.Handlers[Future, Int, Unit](
        onState = _ => { first.trySuccess(()); paused.future }
      )),
      Extension.pure[Future, Int, Unit]("second")(_ => Extension.Handlers[Future, Int, Unit](
        onState = _ => { second = true; Future.unit }
      ))
    )
    withHost(extensions = extensions) { host =>
      import host.*
      val slot = await(pages.guarded(ref, Retention.Discard)).get
      val held = new GuardedPage[Future] {
        export slot.{page, recovering, live, acquire, acquireProjected, confirmReconstruction}
        def release() = slot.release().flatMap(_ => reply.future)(worker)
      }
      val pending = new GuardedSessionLifecycle(service, qsid, request, input.stream, host,
        Right(held), None, None, Some(pages)).start()
      try {
        drainAndAwait(pending) shouldBe a[SessionStart.Attached[?]]
        await(first.future)
        val component = await(service.getApp(qsid)).get.topLevelComponentInstance
        component.admits shouldBe true
        drainAndAwait(input.close())
        await(held.live) shouldBe false
        component.admits shouldBe false
        paused.success(())
        worker.drain()
        second shouldBe false
        closes.get() shouldBe 0
        reply.success(())
        worker.drain()
        closes.get() shouldBe 1
        await(service.getApp(qsid)) shouldBe None
      } finally {
        paused.trySuccess(())
        reply.trySuccess(())
      }
    }
  }
}
