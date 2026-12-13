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
import spoonbill.{Extension, Qsid}
import spoonbill.core.auth.BrowserPolicy
import spoonbill.core.security.{DeviceId, SessionId}
import spoonbill.core.security.Identifiers.ConnectionId
import spoonbill.core.security.Versions.ViewOwnershipEpoch
import spoonbill.data.Bytes
import spoonbill.effect.{Effect, Queue, Scheduler, Stream}
import spoonbill.internal.TimerTestSupport.{Reports, Worker}
import spoonbill.server.*
import spoonbill.server.internal.BadRequestException
import spoonbill.state.{IdGenerator, StateStorage}
import spoonbill.state.javaSerialization.*
import spoonbill.state.ownership.{GuardedPage, InMemoryLease, InMemoryPageStore, InMemoryStateRepository}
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
  private def await[A](future: Future[A]): A = Await.result(future, 5.seconds)

  private final class Pair(retention: Retention) extends SessionAccessControl[Future, Int] {
    val rendered = new ConcurrentLinkedQueue[String]()
    val adopted = new ConcurrentLinkedQueue[Int]()
    val opens, resumes, closes = new AtomicInteger()
    val closed = Promise[Unit]()
    @volatile var allowHttp = true
    @volatile var allowOpen = true
    @volatile var allowState = true
    @volatile var canResume = true
    @volatile var epoch = true
    @volatile var reconstruct = false
    @volatile var opening: () => Future[Unit] = () => Future.unit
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
        if (reconstruct) ApplicationStateInitialization.Reconstructed[Future](() => fail("Unexpected reconstruction"))
        else ApplicationStateInitialization.Retained[Future]()
      override val ownershipEpoch = Option.when(recovering && epoch)(ViewOwnershipEpoch.fromLong(42L).toOption.get)
      def authorize(state: Int): Future[Unit] =
        if (allowState) Future.unit else Future.failed(new SessionAccessDenied)
      def connected(state: Int): Future[Int] = { adopted.add(state); Future.successful(state + 1) }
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
    val config = SpoonbillServiceConfig[Future, Int, Unit](
      idGenerator = ids, reporter = new Reports,
      stateLoader = StateLoader.default(7),
      sessionMode = SessionMode.CustomGuard(this, Some(completion)),
      document = state => { rendered.add("document"); Html(body(p(s"count $state"))) }
    )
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

  it should "leave a fresh render untouched on unsupported reconstruction and close a refused guard" in withPair { pair =>
    import pair.*
    val ref = render()
    reconstruct = true
    intercept[SessionAccessDenied](live(peer, ref))
    closes.get() shouldBe 1
    reconstruct = false
    allowState = false
    intercept[SessionAccessDenied](live(peer, ref))
    closes.get() shouldBe 2
    adopted.isEmpty shouldBe true
    allowState = true
    await(live(source, ref).release())
    resumes.get() shouldBe 1
    adopted.asScala.toList shouldBe List(7)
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

  it should "isolate its namespace from unguarded services and key-only bootstrap storage" in withPair { pair =>
    val repo = new ManagedPageService.GuardedRepository(limits, Retention.Discard)
    val guard = SessionMode.CustomGuard(pair, bootstrapStorage = Some(StateStorage.ephemeral[Future, Int]()))
    for (mode <- List(SessionMode.Legacy[Future, Int](), guard))
      intercept[IllegalArgumentException] {
        repo.open(pair.config.copy(sessionMode = mode), settings, timer)
      }
  }

  it should "skip a queued guard open after setup expires and leave the page fresh" in withPair { pair =>
    val worker = new Worker
    val time = new LongPollingFixture.ManualTime(worker)
    var first = Option.empty[() => Future[Unit]]
    val deadlines = new SessionsService.RequiredTiming[Future] {
      def scheduleOnce(delay: FiniteDuration)(job: => Future[Unit]): Future[Scheduler.JobHandler[Future, Unit]] = {
        if (first.isEmpty) first = Some(() => job)
        time.poll.scheduleOnce(delay)(job)
      }
    }
    val config = pair.config.copy()(worker)
    val pages = InMemoryPageStore.open[Future](InMemoryStateRepository(limits), settings, timer,
      reporter = config.reporter).toOption.get
    try {
      val store = new ManagedPageService.GuardedPages(pages, Retention.Discard)
      val service = new SessionsService(config, new PageService(config), Some(deadlines), guardedPages = Some(store))
      val ref = await(pages.render(qsid.viewKey, 7, Millis(30000))(Future.successful)).toOption.get
      val request = Request(Request.Method.Get, PathAndQuery.Root, Nil, None, ())
      val pending = service.createAppIfNeeded(qsid, request, Queue[Future, String]().stream, reference = Some(ref))
      pending.isCompleted shouldBe false
      worker.pending should be > 0
      await(first.get())
      worker.drain()
      await(pending) shouldBe SessionStart.Reload[Future]()
      pair.opens.get() shouldBe 0
      time.activeTimers shouldBe 0
      await(pages.claim(ref, Retention.Discard)(_ => Future.unit)) shouldBe Right(())
    } finally pages.close()
  }

  it should "stop component and extension admission before releasing storage on EOF" in withPair { pair =>
    val worker = new Worker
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
    val config = pair.config.copy(extensions = extensions)(worker)
    val pages = InMemoryPageStore.open[Future](InMemoryStateRepository(limits), settings, timer,
      reporter = config.reporter).toOption.get
    try {
      val store = new ManagedPageService.GuardedPages(pages, Retention.Discard)
      val service = new SessionsService(config, new PageService(config), guardedPages = Some(store))
      val ref = await(pages.render(qsid.viewKey, 7, Millis(30000))(Future.successful)).toOption.get
      val slot = await(pages.guarded(ref, Retention.Discard)).get
      val held = new GuardedPage[Future] {
        def page = slot.page
        def recovering = slot.recovering
        def live = slot.live
        def acquire() = slot.acquire()
        def release() = slot.release().flatMap(_ => reply.future)(worker)
      }
      val input = Queue[Future, String]()
      val request = Request(Request.Method.Get, PathAndQuery.Root, Nil, None, ())
      val pending = new GuardedSessionLifecycle(service, qsid, request, input.stream, pair,
        Right(held), None, None, Some(pages)).start()
      worker.drain()
      await(pending) shouldBe a[SessionStart.Attached[?]]
      await(first.future)
      val component = await(service.getApp(qsid)).get.topLevelComponentInstance
      component.admits shouldBe true
      await(input.close())
      worker.drain()
      await(held.live) shouldBe false
      component.admits shouldBe false
      paused.success(())
      worker.drain()
      second shouldBe false
      pair.closes.get() shouldBe 0
      reply.success(())
      worker.drain()
      pair.closes.get() shouldBe 1
      await(service.getApp(qsid)) shouldBe None
    } finally {
      paused.trySuccess(())
      reply.trySuccess(())
      worker.drain()
      pages.close()
    }
  }
}
