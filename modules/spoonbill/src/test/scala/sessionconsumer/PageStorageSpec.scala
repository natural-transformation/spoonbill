package sessionconsumer

import avocet.dsl.*
import avocet.dsl.html.{Html, body, p}
import java.util.concurrent.ScheduledThreadPoolExecutor
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.concurrent.{Await, ExecutionContext, Future}
import scala.concurrent.duration.*
import scala.util.Using
import spoonbill.Qsid
import spoonbill.core.auth.BrowserPolicy
import spoonbill.core.security.Identifiers.ConnectionId
import spoonbill.data.Bytes
import spoonbill.effect.{Queue, Stream}
import spoonbill.server.*
import spoonbill.state.{StateSerializer, StateStorage}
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
      val session = "sid:'([^']+)'".r.findFirstMatchIn(html).get.group(1)
      val ref = "render:'([^']+)'".r.findFirstMatchIn(html).get.group(1)
      source.close()
      source.close()
      await(source.termination)
      source.isReady shouldBe false
      intercept[StateRepository.Rejected](render(source)).reason shouldBe Rejection.Lost
      timer.getQueue.size() shouldBe 1
      peer.isReady shouldBe true

      def attach(host: ManagedSpoonbillService[Future]): WebSocketResponse[Future] = {
        val cursor = "page=34b15d4d-a152-44b2-a0db-be6b4b1f0042&seen=0&resume=1"
        val path = PathAndQuery.fromString(s"/bridge/web-socket/$session?$cursor&__spoonbill_render=$ref")
        val request = Request(Request.Method.Get, path, Nil, None, Queue[Future, Bytes]().stream, Some("deviceId=device"))
        await(host.service.ws(WebSocketRequest(request, Seq("json"))))
      }
      val foreign = attach(use(storage().open(config, timer)))
      try foreign shouldBe a[WebSocketResponse.SendThenClose[?]]
      finally await(foreign.release())
      val live = attach(peer)
      try live shouldBe a[WebSocketResponse.Duplex[?]]
      finally await(live.release())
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

  private val access = new SessionAccessControl[Future, Int] {
    def authorizeHttp(request: Request.Head, state: Int): Future[Unit] = Future.unit
    def open(id: Qsid, request: Request.Head, connection: ConnectionId): Future[SessionGuard[Future, Int]] =
      fail("Rendering must not open a guard")
  }
  private val completion = AuthenticationCompletionConfig[Future](
    policy = BrowserPolicy.parse("test-binding", "test-session", Set("http://localhost"), false, 60L, None).toOption.get,
    deliver = (_, _) => Future.successful(None),
    logout = (_, _) => Future.unit
  )
  private val guarded = config.copy(sessionMode = SessionMode.CustomGuard(access, Some(completion)))

  it should "reject incompatible session modes and storage overrides" in withTimer { (timer, _) =>
    val plain = PageStorage.inMemory[Future, Int](limits, period, 4)
    val separate = Some(StateStorage.ephemeral[Future, Int]())
    intercept[IllegalArgumentException](plain.open(guarded, timer))
    intercept[IllegalArgumentException](plain.open(config.copy(sessionMode = SessionMode.Legacy(separate)), timer))
    intercept[IllegalArgumentException] {
      PageStorage.inMemory[Future, Int](limits, period, 4, Retention.KeepFor(Millis(1000)))
    }
    for (mode <- List(Namespace.Guarded, Namespace.Projected)) {
      val store = PageStorage.inMemory[Future, Int](limits.copy(namespace = mode), period, 4)
      intercept[IllegalArgumentException](store.open(config, timer))
      intercept[IllegalArgumentException](store.open(config.copy(sessionMode = SessionMode.CustomGuard(access)), timer))
      val mixed = config.copy(sessionMode = SessionMode.CustomGuard(access, Some(completion), separate))
      intercept[IllegalArgumentException](store.open(mixed, timer))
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
