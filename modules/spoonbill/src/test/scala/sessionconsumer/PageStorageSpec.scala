package sessionconsumer

import avocet.dsl.*
import avocet.dsl.html.{Html, body, p}
import java.util.concurrent.ScheduledThreadPoolExecutor
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.concurrent.{Await, ExecutionContext, Future, Promise}
import scala.concurrent.duration.*
import scala.util.Using
import spoonbill.{Context, Extension, Qsid}
import spoonbill.core.auth.BrowserPolicy
import spoonbill.core.security.Identifiers.ConnectionId
import spoonbill.core.security.Versions.ViewOwnershipEpoch
import spoonbill.data.Bytes
import spoonbill.effect.{Queue, Stream}
import spoonbill.server.*
import spoonbill.state.StateSerializer
import spoonbill.state.javaSerialization.*
import spoonbill.state.ownership.StateRepository
import spoonbill.state.ownership.StorageProtocol.*
import spoonbill.web.{PathAndQuery, Request}

/** Exercise managed services from outside the framework's package. */
final class PageStorageSpec extends AnyFlatSpec with Matchers {
  private given ExecutionContext = ExecutionContext.global
  private val limits = Limits(Millis(120000), Millis(30000), Millis(1000), Millis(5000), 2, 4, 4, 64, 8, 4096)
  private val period = Millis(60000)
  private val config = SpoonbillServiceConfig[Future, Int, Unit](
    stateLoader = (_, _) => Future.successful(7),
    document = state => Html(body(p(s"count $state")))
  )

  private def await[A](future: Future[A]): A = Await.result(future, 10.seconds)
  private def withTimer(check: (ScheduledThreadPoolExecutor, Using.Manager) => Unit): Unit = {
    val timer = new ScheduledThreadPoolExecutor(1)
    timer.setRemoveOnCancelPolicy(true)
    try {
      Using.Manager(use => check(timer, use)).get
      timer.getQueue.size() shouldBe 0
      timer.isShutdown shouldBe false
    } finally timer.shutdownNow()
  }

  private def render(host: ManagedSpoonbillService[Future]): String = {
    val request = Request(Request.Method.Get, PathAndQuery.Root, Nil, None, Stream.empty[Future, Bytes],
      Some("deviceId=device"))
    val response = await(host.service.http(request))
    await(response.body.fold(Bytes.empty)(_ ++ _)).asUtf8String
  }

  private given Using.Releasable[WebSocketResponse[Future]] = response => await(response.release())

  private def attach(host: ManagedSpoonbillService[Future], html: String, guardedPage: Boolean): WebSocketResponse[Future] = {
    val session = "sid:'([^']+)'".r.findFirstMatchIn(html).get.group(1)
    val ref = "render:'([^']+)'".r.findFirstMatchIn(html).get.group(1)
    val cursor = if (guardedPage) "__spoonbill_location=%2F" else "page=34b15d4d-a152-44b2-a0db-be6b4b1f0042&seen=0&resume=1"
    val path = PathAndQuery.fromString(s"/bridge/web-socket/$session?$cursor&__spoonbill_render=$ref")
    val request = Request(Request.Method.Get, path, Seq("Origin" -> "http://localhost"), None,
      Queue[Future, Bytes]().stream, Some("deviceId=device"))
    await(host.service.ws(WebSocketRequest(request, Seq("json"))))
  }

  "An in-memory page store" should "lend a fresh render to a peer after the rendering service closes" in withTimer {
    (timer, use) =>
      def storage(): PageStorage[Future, Int] = PageStorage.inMemory[Future, Int](limits, period, sweepLimit = 4)
      val shared = storage()
      val source = use(shared.open(config, timer))
      val peer = use(shared.open(config, timer))
      await(source.started)
      source.isReady shouldBe true
      source.termination.isCompleted shouldBe false
      timer.getQueue.size() shouldBe 2
      val html = render(source)
      html should include("count 7")
      source.close()
      source.close()
      await(source.termination)
      source.isReady shouldBe false
      intercept[StateRepository.Rejected](render(source)).reason shouldBe Rejection.Lost
      timer.getQueue.size() shouldBe 1
      peer.isReady shouldBe true

      val foreign = use(storage().open(config, timer))
      use(attach(foreign, html, guardedPage = false)) shouldBe a[WebSocketResponse.SendThenClose[?]]
      use(attach(peer, html, guardedPage = false)) shouldBe a[WebSocketResponse.Duplex[?]]
  }

  it should "release the only lease slot and timer on failed construction and normal shutdown" in withTimer {
    (timer, use) =>
      val store = PageStorage.inMemory[Future, Int](limits.copy(instances = 1), period, 4)
      intercept[IllegalArgumentException](store.open(config.copy(sessionIdleTimeout = Duration.Zero), timer))
      timer.getQueue.size() shouldBe 0
      val host = use(store.open(config, timer))
      intercept[StateRepository.Rejected](store.open(config, timer)).reason shouldBe Rejection.Capacity
      timer.getQueue.size() shouldBe 1
      host.close()
      use(store.open(config, timer)).isReady shouldBe true
  }

  private class HttpAccess extends SessionAccessControl[Future, Int] {
    def authorizeHttp(request: Request.Head, state: Int): Future[Unit] = Future.unit
    def open(id: Qsid, request: Request.Head, connection: ConnectionId): Future[SessionGuard[Future, Int]] =
      fail("Rendering must not open a guard")
  }
  private val access = new HttpAccess
  private val completion = AuthenticationCompletionConfig[Future](
    policy = BrowserPolicy.parse("test-binding", "test-session", Set("http://localhost"), false, 60L, None).toOption.get,
    deliver = (_, _) => Future.successful(None),
    logout = (_, _) => Future.unit
  )
  private val guarded = config.copy(sessionMode = SessionMode.CustomGuard(access, Some(completion)))

  private val sockets = new HttpAccess {
    private def guard(recovering: Boolean) = new SessionGuard[Future, Int] {
      override val ownershipEpoch = Option.when(recovering)(ViewOwnershipEpoch.fromLong(2L).toOption.get)
      val applicationStateInitialization = ApplicationStateInitialization.Retained[Future]()
      def authorize(state: Int): Future[Unit] = Future.unit
      def connected(state: Int): Future[Int] = Future.successful(state)
      def close(): Future[Unit] = Future.unit
    }
    override def open(id: Qsid, request: Request.Head, connection: ConnectionId) = Future.successful(guard(false))
    override def resume(id: Qsid, request: Request.Head, connection: ConnectionId) = Some(Future.successful(guard(true)))
  }
  private val interactive = config.copy(sessionMode = SessionMode.CustomGuard(sockets, Some(completion)))

  it should "recover the edited guarded root on a peer immediately after closing its owner" in withTimer { (timer, use) =>
    val shared = PageStorage.inMemory[Future, Int](limits.copy(namespace = Namespace.Guarded), period, 4,
      Retention.KeepFor(Millis(60000)))
    def open() = {
      val view = Promise[Context.BaseAccess[Future, Int, Unit]]()
      val capture = Extension.pure[Future, Int, Unit]("view") { current =>
        view.success(current)
        Extension.Handlers[Future, Int, Unit]()
      }
      use(shared.open(interactive.copy(extensions = List(capture)), timer)) -> view.future
    }
    val (first, original) = open()
    val (peer, recovered) = open()
    val html = render(first)
    use(attach(first, html, guardedPage = true)) shouldBe a[WebSocketResponse.Duplex[?]]
    await(await(original).transitionForce(_ + 4))
    first.close()
    await(first.termination)
    use(attach(peer, html, guardedPage = true)) shouldBe a[WebSocketResponse.Duplex[?]]
    await(await(recovered).state) shouldBe 11
  }

  for (mode <- List(Namespace.Unguarded, Namespace.Guarded)) {
    val guardedPage = mode == Namespace.Guarded
    val app = if (guardedPage) interactive else config
    val bounded = limits.copy(namespace = mode, renewals = 1, releases = 2, views = 2, retryFor = Millis(120000))

    it should s"allow all configured $mode views regardless of remote release quotas" in withTimer { (timer, use) =>
      val host = use(PageStorage.inMemory[Future, Int](bounded, period, 4).open(app, timer))
      def tab() = use(attach(host, render(host), guardedPage))
      tab() shouldBe a[WebSocketResponse.Duplex[?]]
      tab() shouldBe a[WebSocketResponse.Duplex[?]]
      tab() shouldBe a[WebSocketResponse.SendThenClose[?]]
    }

    it should s"make the entire $mode receipt budget available for ordinary operations" in withTimer { (timer, use) =>
      val store = PageStorage.inMemory[Future, Int](bounded.copy(operations = 4), period, 4)
      val host = use(store.open(app, timer))
      // One registration and three reservations. One unclaimed page slot is still free.
      for (_ <- 1 to 3) render(host) should include("render:'")
      intercept[StateRepository.Rejected](render(host)).reason shouldBe Rejection.Capacity
    }
  }

  it should "reject incompatible session modes and retention" in withTimer { (timer, _) =>
    val plain = PageStorage.inMemory[Future, Int](limits, period, 4)
    intercept[IllegalArgumentException](plain.open(guarded, timer))
    intercept[IllegalArgumentException] {
      PageStorage.inMemory[Future, Int](limits, period, 4, Retention.KeepFor(Millis(1000)))
    }
    for (mode <- List(Namespace.Guarded, Namespace.Projected)) {
      val store = PageStorage.inMemory[Future, Int](limits.copy(namespace = mode), period, 4)
      intercept[IllegalArgumentException](store.open(config, timer))
      intercept[IllegalArgumentException](store.open(config.copy(sessionMode = SessionMode.CustomGuard(access)), timer))
    }
  }

  for ((app, guardedPage) <- List(config -> false, interactive -> true)) {
    "The public default" should s"own a fresh namespace and fence a closed service (guarded=$guardedPage)" in {
      Using.Manager { use =>
        val first = use(spoonbillService(app))
        val other = use(spoonbillService(app))
        await(first.started)
        first.isReady shouldBe true
        val html = render(first)
        html should include("render:'")
        use(attach(other, html, guardedPage)) shouldBe a[WebSocketResponse.SendThenClose[?]]
        use(attach(first, html, guardedPage)) shouldBe a[WebSocketResponse.Duplex[?]]
        first.close()
        first.close()
        await(first.termination)
        first.isReady shouldBe false
        intercept[StateRepository.Rejected](render(first)).reason shouldBe Rejection.Lost
        other.isReady shouldBe true
      }.get
    }
  }

  it should "serialize guarded roots and publish only a marker for projected pages" in withTimer { (timer, use) =>
    val fullRoot = new IllegalStateException("Attempted to serialize a full root")
    given StateSerializer[Int] = _ => throw fullRoot
    def open(mode: Namespace) = {
      val store = PageStorage.inMemory[Future, Int](limits.copy(namespace = mode), period, 4, Retention.KeepFor(Millis(5000)))
      use(store.open(guarded, timer))
    }
    intercept[IllegalStateException](render(open(Namespace.Guarded))) should be theSameInstanceAs fullRoot
    val html = render(open(Namespace.Projected))
    html should include("auth:true")
    html should include("render:'")
    html should include("count 7")
  }
}
