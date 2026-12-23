package spoonbill.server.internal.services

import avocet.Id
import avocet.dsl.*
import avocet.dsl.html.*
import java.time.Instant
import java.util.UUID
import java.util.concurrent.atomic.{AtomicInteger, AtomicReference}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.concurrent.{Await, Future, Promise}
import scala.concurrent.duration._
import spoonbill.{Component, Context, Extension, Qsid, Router}
import spoonbill.auth.*
import spoonbill.core.auth.{BrowserConfiguration, BrowserProviderScope, HostPrincipal}
import spoonbill.core.security.{DeviceId, SessionId}
import spoonbill.effect.{Effect, Queue, Stream}
import spoonbill.internal.TimerTestSupport.{Reports, Worker}
import spoonbill.core.security.Identifiers.ConnectionId
import spoonbill.server.{SessionAccessDenied, SessionMode, SpoonbillServiceConfig, StateLoader}
import spoonbill.state.{StateManager, StateStorage}
import spoonbill.state.javaSerialization._
import spoonbill.testExecution.defaultExecutor
import spoonbill.web.{PathAndQuery, Request}

class SessionsServiceSpec extends AnyFlatSpec with Matchers {

  private given Effect[Future]              = Effect.futureEffect
  private def await[A](value: Future[A]): A = Await.result(value, 5.seconds)

  private final class AnonymousFixture {
    val qsid          = Qsid.of("anonymous-device", UUID.randomUUID().toString)
    val time          = new AtomicReference(Instant.parse("2026-10-17T00:00:00Z"))
    val loaded        = new AtomicInteger()
    val failLoad      = new java.util.concurrent.atomic.AtomicBoolean()
    val configuration = BrowserConfiguration.parse("route-test", "browser", Set("https://app.example"))
      .fold(errors => throw new IllegalArgumentException(errors.map(_.message).mkString("; ")), identity)
    val provider = new InMemoryBrowserPersistence[Future, Unit, String](
      (),
      new InMemoryBrowserPersistence.Host[Unit, String] {
        def resolve(state: Unit, sessionId: UUID, now: Instant): Option[HostPrincipal[String]] = None
      },
      () => time.get(),
      () => UUID.randomUUID(),
      scope = configuration.scope
    )
    val browser = new BrowserAuthentication[Future, String, String](
      provider,
      BrowserPresentation(() => "landing", (state, _) => !state.startsWith("private"), (state, _, _) => state),
      configuration,
      clock = () => time.get()
    )
    val bundle = browser.bundle()
    val config = SpoonbillServiceConfig[Future, String, Any](
      sessionMode = SessionMode.BrowserAuth(bundle),
      stateLoader = (_, request) => {
        loaded.incrementAndGet()
        if (failLoad.get()) Future.failed(new IllegalStateException("Synthetic loader failure"))
        else Future.successful("loaded:" + request.header("X-Marker").getOrElse("missing"))
      },
      router = Router[Future, String](
        PartialFunction.empty,
        {
          case path if path.asPath.mkString == "/login" =>
            state => Future.successful("login:" + path.param("continue").getOrElse("") + ":" + state)
          case path if path.asPath.mkString == "/help"    => state => Future.successful("help:" + state)
          case path if path.asPath.mkString == "/private" => _ => Future.successful("private")
        }
      ),
      document = state => Html(body(div(state)))
    )
    val service = new SessionsService(config, new PageService(config))
    def request(path: String, marker: String = "current", origin: String = "https://app.example") =
      Request(
        Request.Method.Get,
        PathAndQuery.fromString(path),
        Seq("Origin" -> origin, "X-Marker" -> marker),
        None,
        ()
      )
        .withCookie(configuration.policy.bindingCookieName.value, "b" * 43)
    def handshake(location: String) =
      request(s"/bridge/web-socket/${qsid.sessionId}").withParam("__spoonbill_location", location)
    def seed(path: String): Unit =
      await(service.initAppState(qsid, request(path, "http")))
    def losePresentation(): Unit = {
      val guard = await(
        bundle.access.open(qsid, request("/"), ConnectionId.fromUuid(UUID.randomUUID()))
      )
      await(guard.close())
      time.set(time.get().plusSeconds(121))
      await(bundle.presentationStore.exists(qsid.deviceId, qsid.sessionId)) shouldBe false
    }
    def attach(location: String): SessionStart.Attached[Future] =
      await(service.createAppIfNeeded(qsid, handshake(location), Stream.endless[Future, String])) match {
        case attached: SessionStart.Attached[Future] => attached
        case _                                       => fail("Expected the registered anonymous view to attach")
      }
    def ready(attached: SessionStart.Attached[Future]): Vector[String] = {
      var frames = Vector.empty[String]
      while (frames.size < 16 && !frames.lastOption.exists(_.startsWith("[21,"))) {
        frames :+= await(attached.outgoing.pull()).getOrElse(fail("Closed before readiness"))
      }
      frames.last should startWith("[21,")
      frames
    }
    def state: String = await(
      await(bundle.presentationStore.get(qsid.deviceId, qsid.sessionId)).read[String](Id.TopLevel)
    ).get
    def close(): Unit = await(browser.close())
  }

  private def withAnonymous(run: AnonymousFixture => Unit): Unit = {
    val fixture = new AnonymousFixture
    try run(fixture)
    finally fixture.close()
  }

  "A replacement BrowserAuth service" should "share the runtime timer and leave the coordinator available" in withAnonymous { f =>
    val replacement = new SessionsService(f.config, new PageService(f.config))
    replacement.scheduler should be theSameInstanceAs f.service.scheduler
    val first = spoonbill.server.spoonbillService(f.config)
    first.close()
    await(first.termination)
    first.isReady shouldBe false
    f.seed("/help")
    f.state shouldBe "help:loaded:http"
  }

  "Managed page storage" should "leave presentation ownership with the browser coordinator" in withAnonymous { f =>
    import spoonbill.server.PageStorage
    import spoonbill.state.ownership.StorageProtocol.{Limits, Millis, Namespace}

    f.seed("/help")
    val timer = new java.util.concurrent.ScheduledThreadPoolExecutor(1)
    try {
      for (mode <- Namespace.values) {
        val limits = Limits(Millis(60000), Millis(30000), Millis(1000), Millis(1000),
          1, 2, 2, 16, 4, 4096, namespace = mode)
        val storage = PageStorage.inMemory[Future, String](limits, Millis(10000), 2)
        intercept[IllegalArgumentException](storage.open(f.config, timer))
        timer.getQueue.isEmpty shouldBe true
      }
      val attached = f.attach("/help")
      try f.state shouldBe "help:loaded:http"
      finally await(attached.release())
    } finally timer.shutdownNow()
  }

  "createAppIfNeeded" should "tell a session without a stored state to reload" in {
    val config = SpoonbillServiceConfig[Future, String, Any](
      stateLoader = StateLoader.default[Future, String]("initial-state")
    )
    val pageService     = new PageService[Future, String, Any](config)
    val sessionsService = new SessionsService[Future, String, Any](config, pageService)

    // A new session id each run: a development-mode directory of an earlier
    // run could otherwise hold a state for a fixed one.
    val qsid           = Qsid.of("device", UUID.randomUUID().toString)
    val request        = Request(Request.Method.Get, PathAndQuery.Root, Nil, None, ())
    val incomingStream = Stream.endless[Future, String]

    // An attach never builds a state. The page reloads and is rendered again.
    Await.result(sessionsService.createAppIfNeeded(qsid, request, incomingStream), 3.seconds) shouldBe SessionStart.Reload()
    Await.result(sessionsService.getApp(qsid), 3.seconds) shouldBe None
  }

  it should "allocate independent default legacy storage for services that reuse a configuration" in {
    spoonbill.SystemPropertyFixture.withSystemProperty("spoonbill.dev", "false") {
      val config = SpoonbillServiceConfig[Future, String, Any](stateLoader = StateLoader.default("first page"))
      val first  = new SessionsService(config, new PageService(config))
      val second = new SessionsService(config, new PageService(config))
      val qsid   = Qsid.of("device", UUID.randomUUID().toString)
      val head   = Request(Request.Method.Get, PathAndQuery.Root, Nil, None, ())
      await(first.initAppState(qsid, head)) shouldBe "first page"
      await(second.createAppIfNeeded(qsid, head, Stream.endless[Future, String])) shouldBe SessionStart.Reload()
      await(first.createAppIfNeeded(qsid, head, Stream.endless[Future, String])) match {
        case attached: SessionStart.Attached[Future] => await(attached.release())
        case _ => fail("The service that rendered the page must still be able to attach it")
      }
    }
  }

  it should "reconstruct an anonymous login route and continuation before the full DOM baseline and readiness" in withAnonymous {
    f =>
      f.seed("/login?continue=account")
      f.losePresentation()
      val attached = f.attach("/login?continue=account")
      try {
        val frames = f.ready(attached)
        f.state shouldBe "login:account:loaded:current"
        f.loaded.get() shouldBe 2
        val baseline = frames.find(_.startsWith("[19,")).getOrElse(fail("Missing reconstructed DOM baseline"))
        baseline should include("login:account:loaded:current")
        baseline should not include "landing"
        baseline should not include "loaded:http"
      } finally await(attached.release())
  }

  it should "reconstruct a non-login public route after anonymous presentation loss" in withAnonymous { f =>
    f.seed("/help")
    f.losePresentation()
    val attached = f.attach("/help")
    try {
      f.ready(attached).find(_.startsWith("[19,")).get should include("help:loaded:current")
      f.state shouldBe "help:loaded:current"
    } finally await(attached.release())
  }

  it should "preserve seeded and changed retained anonymous presentation without running the loader again" in {
    Seq(false, true).foreach { reconstruct =>
      withAnonymous { f =>
        f.seed("/login?continue=account")
        if (reconstruct) f.losePresentation()
        val first = f.attach("/login?continue=account")
        f.ready(first)
        val expectedLoads = if (reconstruct) 2 else 1
        f.loaded.get() shouldBe expectedLoads
        f.state shouldBe s"login:account:loaded:${if (reconstruct) "current" else "http"}"
        val app = await(f.service.getApp(f.qsid)).get
        await(app.topLevelComponentInstance.browserAccess.transitionForce(_ => "changed public presentation"))
        await(first.release())
        val second = f.attach("/help")
        try {
          f.ready(second)
          f.state shouldBe "changed public presentation"
          f.loaded.get() shouldBe expectedLoads
        } finally await(second.release())
      }
    }
  }

  it should "reject invalid cold anonymous paths before invoking the loader" in {
    Seq("//outside.example/login", "login", "/bridge/web-socket/view", "/login#fragment").foreach { path =>
      withAnonymous { f =>
        f.seed("/login")
        f.losePresentation()
        intercept[SessionAccessDenied](f.attach(path))
        f.loaded.get() shouldBe 1
        await(f.service.getApp(f.qsid)) shouldBe None
      }
    }
  }

  it should "deny a reconstructed private route before publishing an application" in withAnonymous { f =>
    f.seed("/login")
    f.losePresentation()
    intercept[SessionAccessDenied](f.attach("/private"))
    f.loaded.get() shouldBe 2
    await(f.service.getApp(f.qsid)) shouldBe None
    await(f.provider.resources).ownedViews shouldBe 0
  }

  it should "retry anonymous route loading after a rejected path or failed loader without retaining the placeholder" in {
    Seq(false, true).foreach { loaderFailure =>
      withAnonymous { f =>
        f.seed("/login?continue=account")
        f.losePresentation()
        if (loaderFailure) {
          f.failLoad.set(true)
          intercept[IllegalStateException](f.attach("/login?continue=account"))
          f.failLoad.set(false)
        } else intercept[SessionAccessDenied](f.attach("//outside.example/login"))
        await(f.bundle.presentationStore.exists(f.qsid.deviceId, f.qsid.sessionId)) shouldBe false
        val attached = f.attach("/login?continue=account")
        try {
          f.ready(attached).find(_.startsWith("[19,")).get should include("login:account:loaded:current")
          f.state shouldBe "login:account:loaded:current"
          f.loaded.get() shouldBe (if (loaderFailure) 3 else 2)
        } finally await(attached.release())
      }
    }
  }

  it should "reject unknown views and foreign origins before cold anonymous loading" in withAnonymous { f =>
    intercept[SessionAccessDenied](f.attach("/login"))
    f.loaded.get() shouldBe 0
    f.seed("/login")
    f.losePresentation()
    intercept[SessionAccessDenied](
      await(
        f.service.createAppIfNeeded(
          f.qsid,
          f.handshake("/login").copy(headers = Seq("Origin" -> "https://outside.example")),
          Stream.endless[Future, String]
        )
      )
    )
    f.loaded.get() shouldBe 1
    await(f.provider.resources).ownedViews shouldBe 0
  }

  it should "retire a legacy session and reconnect after component cleanup and extension failures" in {
    checkLegacyRetirement(throwOnError = false)
  }

  it should "finish retiring a legacy session when reporting cleanup failures throws" in {
    checkLegacyRetirement(throwOnError = true)
  }

  it should "retire a legacy view when reporting the connection failure throws" in {
    val message  = "Legacy connection closed with an error"
    val reporter = new StoredStateFixture.Recording(_ == message)
    checkLegacyDisconnect(reporter, _.failUnsafe(new IllegalStateException("Synthetic transport failure")))
    reporter.errors should contain(message)
  }

  it should "retire a legacy view when logging the close signal throws" in {
    val reporter = new StoredStateFixture.Recording(_.contains("closed due"))
    checkLegacyDisconnect(reporter, input => await(input.stop()))
    reporter.debugs.count(_.contains("closed due")) shouldBe 1
  }

  private def checkLegacyDisconnect(
    reporter: StoredStateFixture.Recording,
    disconnect: Queue[Future, String] => Unit
  ): Unit = {
    val repository = new StoredStateFixture.Repository
    val fixture    = new StoredStateFixture.Fixture(Some(repository.storage), reporter = reporter)
    val incoming   = Queue[Future, String]()
    fixture.render("/orders/42")
    await(fixture.attach(incoming.stream)) shouldBe a[SessionStart.Attached[?]]
    fixture.registered shouldBe true
    repository.rows should not be empty

    disconnect(incoming)
    fixture.worker.drain()
    fixture.registered shouldBe false
    repository.rows shouldBe empty
    await(fixture.attach()) shouldBe SessionStart.Reload()
  }

  private def checkLegacyRetirement(throwOnError: Boolean): Unit = {
    val worker                        = new Worker
    val reports                       = new Reports
    val deleteFailure                 = new IllegalStateException("Synthetic component delete failure")
    val extensionFailure              = new IllegalStateException("Synthetic extension failure")
    var destroyed                     = Vector.empty[String]
    var removals                      = 0
    var manager: StateManager[Future] = null
    val storage = new StateStorage[Future, Int] {
      def exists(deviceId: DeviceId, sessionId: SessionId): Future[Boolean] =
        Future.successful(manager != null)
      def create(deviceId: DeviceId, sessionId: SessionId, state: Int): Future[StateManager[Future]] = {
        manager = StateManager.cached[Future](
          Map(Id.TopLevel -> state), onDelete = Some(_ => Future.failed(deleteFailure))
        )
        Future.successful(manager)
      }
      def get(deviceId: DeviceId, sessionId: SessionId): Future[StateManager[Future]] = Future.successful(manager)
      def remove(deviceId: DeviceId, sessionId: SessionId): Unit                      = { removals += 1; manager = null }
    }
    val context = Context[Future, Int, Any]
    import context.*
    val child = Component[Future, Int, Unit, Any](10)((_, _, state) => div(state.toString))
    val config = SpoonbillServiceConfig[Future, Int, Any](
      stateLoader = StateLoader.default(0),
      document = state => Html(body(if (state == 0) child(()) else div("removed"))),
      reporter = reports,
      extensions = List(
        Extension.pure[Future, Int, Any]("first")(_ =>
          Extension.Handlers[Future, Int, Any](onDestroy = _ => {
            destroyed :+= "first"; Future.unit
          })
        ),
        Extension.pure[Future, Int, Any]("throwing")(_ =>
          Extension.Handlers[Future, Int, Any](onDestroy = _ => {
            destroyed :+= "throwing"; throw extensionFailure
          })
        )
      )
    )(worker)
    val service = new SessionsService(config, new PageService(config), suppliedStorage = Some(storage))
    val qsid    = Qsid.of("legacy-cleanup", UUID.randomUUID().toString)
    val request = Request(Request.Method.Get, PathAndQuery.Root, Nil, None, ())
    // A page is rendered before it connects. An attach never builds a state.
    def render(): Unit = {
      val rendered = service.initAppState(qsid, request)
      worker.drain()
      await(rendered)
      ()
    }
    def attach(): SessionStart.Attached[Future] = {
      val attached = await(service.createAppIfNeeded(qsid, request, Queue[Future, String]().stream))
        .asInstanceOf[SessionStart.Attached[Future]]
      worker.drain()
      attached
    }
    render()
    val first = attach()
    val old   = await(service.getApp(qsid)).get
    await(old.topLevelComponentInstance.browserAccess.transition(_ => 1))
    worker.drain()
    reports.errors.map(_._2) should contain(deleteFailure)
    reports.failing = throwOnError
    await(first.release())
    worker.drain()
    // Reverse setup order. The failing extension does not stop the other one.
    destroyed shouldBe Vector("throwing", "first")
    reports.errors should contain("Extension throwing: onDestroy failed" -> extensionFailure)
    removals shouldBe 1
    await(service.getApp(qsid)) shouldBe None
    reports.errors should contain("Legacy session cleanup failed" -> deleteFailure)
    // The retirement removed the state, so the page reloads and is rendered again.
    render()
    val second = attach()
    await(service.getApp(qsid)).get should not be theSameInstanceAs(old)
    await(second.outgoing.pull()).isDefined shouldBe true
    await(second.release())
    worker.drain()
  }

  it should "release a guarded attachment while application computation remains pending" in withAnonymous { f =>
    f.seed("/login")
    val first = f.attach("/login")
    f.ready(first)
    val old      = await(f.service.getApp(f.qsid)).get
    val expected = f.state
    val entered  = Promise[Unit]()
    val held     = Promise[String]()
    val transition = old.topLevelComponentInstance.browserAccess.transitionForceAsync { _ =>
      entered.trySuccess(())
      held.future
    }
    try {
      await(entered.future)
      await(first.release())
      held.isCompleted shouldBe false
      await(f.service.getApp(f.qsid)) shouldBe None
      val second = f.attach("/help")
      try {
        f.ready(second)
        await(f.service.getApp(f.qsid)).get should not be theSameInstanceAs(old)
        held.success("stale computation")
        await(transition.failed) shouldBe a[SessionAccessDenied]
        f.state shouldBe expected
      } finally await(second.release())
    } finally {
      held.trySuccess("late cleanup")
      await(first.release())
    }
  }

  it should "remove and reconnect a legacy session without waiting for a pending application computation" in {
    val worker    = new Worker
    var destroyed = false
    val config = SpoonbillServiceConfig[Future, Int, Any](
      stateLoader = StateLoader.default(0),
      document = state => Html(body(state.toString)),
      reporter = new Reports,
      extensions = List(
        Extension.pure[Future, Int, Any]("recorder")(_ =>
          Extension.Handlers[Future, Int, Any](onDestroy = _ => {
            destroyed = true; Future.unit
          })
        )
      )
    )(worker)
    val service = new SessionsService(config, new PageService(config))
    val qsid    = Qsid.of("legacy-pending", UUID.randomUUID().toString)
    val request = Request(Request.Method.Get, PathAndQuery.Root, Nil, None, ())
    def attach(): SessionStart.Attached[Future] = {
      val attached = await(service.createAppIfNeeded(qsid, request, Queue[Future, String]().stream))
        .asInstanceOf[SessionStart.Attached[Future]]
      worker.drain()
      attached
    }
    // A page is rendered before it connects. An attach never builds a state.
    val rendered = service.initAppState(qsid, request)
    worker.drain()
    await(rendered)
    val first      = attach()
    val old        = await(service.getApp(qsid)).get
    val held       = Promise[Int]()
    val transition = old.topLevelComponentInstance.browserAccess.transitionForceAsync(_ => held.future)
    worker.drain()
    try {
      await(first.release())
      worker.drain()
      held.isCompleted shouldBe false
      destroyed shouldBe true
      await(service.getApp(qsid)) shouldBe None
      val second = attach()
      try {
        val next = await(service.getApp(qsid)).get
        next should not be theSameInstanceAs(old)
        held.success(99)
        worker.drain()
        await(transition.failed) shouldBe a[SessionAccessDenied]
        await(next.topLevelComponentInstance.browserAccess.state) shouldBe 0
      } finally { await(second.release()); worker.drain() }
    } finally { held.trySuccess(99); await(first.release()); worker.drain() }
  }
}
