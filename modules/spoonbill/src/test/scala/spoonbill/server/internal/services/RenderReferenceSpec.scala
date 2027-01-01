package spoonbill.server.internal.services

import avocet.{Id, XmlNs}
import avocet.dsl.*
import avocet.dsl.html.*
import avocet.impl.DiffRenderContext
import java.util.UUID
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.concurrent.Future
import scala.concurrent.duration.*
import spoonbill.Qsid
import spoonbill.data.Bytes
import spoonbill.effect.{Effect, Queue}
import spoonbill.internal.RemoteDomChangesPerformer
import spoonbill.internal.TimerTestSupport.Reports
import spoonbill.server.{ScriptNonce, SpoonbillServiceConfig, StateLoader, WebSocketResponse}
import spoonbill.server.internal.Html5RenderContext
import spoonbill.state.javaSerialization.*
import spoonbill.state.ownership.{InMemoryLease, InMemoryPageStore, InMemoryStateRepository}
import spoonbill.state.ownership.StorageProtocol.*
import spoonbill.testExecution.defaultExecutor
import spoonbill.web.{PathAndQuery, Request}

final class RenderReferenceSpec extends AnyFlatSpec with Matchers {
  import LongPollingFixture.{await, read}
  import RenderReference.{Bound, Invalid, Unbound}

  private given Effect[Future] = Effect.futureEffect
  private val qsid      = Qsid.of("device", "session")
  private val namespace = "34b15d4d-a152-44b2-a0db-be6b4b1f0042"
  private val maximum   = s"$namespace.9223372036854775807"
  private val ref       = PageRef(StoreId(UUID.fromString(namespace)), qsid.viewKey, Long.MaxValue)
  private val parameter = "__spoonbill_render"
  private val config    = SpoonbillServiceConfig[Future, Int, Unit](
    stateLoader = StateLoader.default(7),
    document = state => Html(body(p(s"count $state")))
  )

  private def address(value: String) = PathAndQuery.Root.withParam(parameter, value)

  "A render reference" should "preserve the full generation and use the route and cookie for the key" in {
    RenderReference.encode(qsid, ref) shouldBe maximum
    val pq = PathAndQuery.fromString(s"/bridge/web-socket/session?seen=0&$parameter=$maximum&resume=1")
    RenderReference.read(qsid, pq) shouldBe Bound(ref)
    val other = Qsid.of("other", "session")
    RenderReference.read(other, pq) shouldBe Bound(ref.copy(key = other.viewKey))
    intercept[IllegalArgumentException] { RenderReference.encode(other, ref) }
    RenderReference.read(qsid, address(s"$namespace.1")) shouldBe Bound(ref.copy(generation = 1L))
  }

  it should "distinguish absence from malformed or repeated fields in any position" in {
    RenderReference.read(qsid, PathAndQuery.Root) shouldBe Unbound
    RenderReference.read(qsid, PathAndQuery.Root.withParam("__spoonbill_location", s"/?$parameter=$maximum")) shouldBe
      Unbound
    val invalid = List("", namespace, maximum.toUpperCase, "1-1-1-1-1.1", s"${namespace}_1") ++
      List("", "0", "01", "-1", "+1", " 1", "1 ", "1.1", "١", "9223372036854775808", "1" * 1000)
        .map(n => s"$namespace.$n")
    invalid.foreach(value => RenderReference.read(qsid, address(value)) shouldBe Invalid)
    for (other <- List("", maximum, s"$namespace.1")) {
      RenderReference.read(qsid, address(other).withParam("seen", "0").withParam(parameter, maximum)) shouldBe Invalid
      RenderReference.read(qsid, address(maximum).withParam(parameter, other).withParam("page", "x")) shouldBe Invalid
    }
    RenderReference.read(qsid, PathAndQuery.fromString(s"/?$parameter=$maximum&%5F_spoonbill_render=$maximum")) shouldBe
      Invalid
  }

  it should "carry the same text through the initial HTML and a subsequent document reset" in {
    val service = new PageService(config)
    val nonce   = ScriptNonce.random()
    val rc      = new Html5RenderContext[Future, Int, Unit](presetId = false)
    config.document(7)(service.setupStatelessProxy(rc, qsid, Some(nonce), Some(ref)))
    rc.mkString should include(s"render:'$maximum'")
    rc.mkString should include(nonce.value)
    rc.mkString should not include qsid.deviceId.value

    val live = DiffRenderContext[service.B]()
    live.openNode(XmlNs.html, "html")
    live.closeNode("html")
    live.finalizeDocument()
    live.swap()
    live.reset()
    config.document(8)(service.setupStatefulProxy(live, qsid, (_, _) => (), Some(ref)))
    live.finalizeDocument()
    val changes = new RemoteDomChangesPerformer
    live.diff(changes)
    changes.buffer.toString should include(maximum)
    changes.buffer.toString should not include nonce.value
  }

  it should "round trip a real reservation and refuse an earlier document with the same session key" in {
    val limits = Limits(Millis(60000), Millis(30000), Millis(1000), Millis(5000), 2, 2, 2, 32, 4, 1024)
    val store  = InMemoryStateRepository(limits)
    val timer  = new InMemoryLease.Timer {
      def every(period: Millis)(tick: () => Unit): () => Unit = () => ()
    }
    def open() = InMemoryPageStore.open[Future](
      store, InMemoryLease.Settings(Millis(5000), 4), timer, reporter = new Reports
    ).toOption.get
    val renderer = open()
    val receiver = open()
    def document(value: Int): PageRef = {
      val built = renderer.render(qsid.viewKey, value, Millis(30000)) { page =>
        val rc = new Html5RenderContext[Future, Int, Unit](presetId = false)
        config.document(value)(new PageService(config).setupStatelessProxy(rc, qsid, None, Some(page)))
        Future.successful(rc.mkString)
      }
      val html = await(built).toOption.get
      html should include(s"count $value")
      val wire = "render:'([^']+)'".r.findFirstMatchIn(html).get.group(1)
      RenderReference.read(qsid, address(wire)) match {
        case Bound(page) => page
        case _           => fail("Missing render reference")
      }
    }
    def claim(page: PageRef) = await(receiver.claim(page, Retention.Discard)(_.manager.read[Int](Id.TopLevel)))
    try {
      val old = document(7)
      claim(old) shouldBe Right(Some(7))
      val fresh = document(8)
      claim(old) shouldBe Left(Rejection.Stale)
      claim(fresh.copy(store = ref.store)) shouldBe Left(Rejection.Stale)
      claim(fresh) shouldBe Right(Some(8))
    } finally {
      renderer.close()
      receiver.close()
    }
  }

  "A key-only server" should "refuse a reference on first poll, replay and publish without disturbing the view" in {
    val f    = new LongPollingFixture()
    val page = f.render()
    def request(value: String) = {
      val pq = address(value).withParam("page", page.id.toString).withParam("seen", "0")
      Request(Request.Method.Get, pq, Nil, None, ())
    }
    def rejected(value: String): Unit = {
      val response = f.messaging.longPollingSubscribe(page.qsid, request(value))
      f.worker.drain()
      read(await(response)).body shouldBe "[1]"
    }
    rejected(maximum)
    rejected("")
    f.hasView(page) shouldBe false
    val first = read(await(f.poll(page, 0L)))
    first.frame shouldBe Some(1L)
    rejected(maximum)
    val data = Queue[Future, Bytes]()
    val gone = f.messaging.longPollingPublish(page.qsid, request(maximum), data.stream)
    f.worker.drain()
    await(gone).status.code shouldBe 410
    await(data.cancelSignal)
    read(await(f.poll(page, 0L))) shouldBe first
    f.advance(11.seconds)
  }

  it should "reject a bound socket without consuming a fresh page or superseding its live socket" in {
    val f    = new LongPollingFixture()
    val page = f.render()
    def socket(query: String) = {
      val input = Queue[Future, Bytes]()
      val request = Request(Request.Method.Get, PathAndQuery.fromString(s"/bridge/web-socket/x?$query"), Nil, None, ())
      val result = f.messaging.webSocketMessaging(page.qsid, request, input.stream, Seq("json"))
      f.worker.drain()
      await(result)
    }
    def rejected(query: String): Unit = {
      val response = socket(query)
      response shouldBe a[WebSocketResponse.SendThenClose[?]]
      await(response.output.pull()).get.asUtf8String shouldBe "[1]"
      await(response.release())
    }
    val cursor = s"page=${page.id}&seen=0"
    rejected(s"$parameter=$maximum")
    rejected(s"$cursor&resume=1&$parameter=$maximum")
    f.hasView(page) shouldBe false
    val active = socket(s"$cursor&resume=1")
    await(active.output.pull()).get.asUtf8String shouldBe "@0"
    rejected(s"$cursor&resume=2&$parameter=$maximum")
    await(active.output.pull()).get.asUtf8String should startWith("1:0:")
    await(active.release())
    f.advance(11.seconds)
  }

  it should "leave the guarded bootstrap available when a reference arrives at a key-only service" in {
    val f = new GuardedPageFixture(None)
    val page = f.render()
    val messaging = new MessagingService[Future](f.reports, new CommonService[Future], f.sessions, None, 1.second)
    val input = Queue[Future, Bytes]()
    val request = Request(Request.Method.Get, address(maximum), Nil, None, ())
    val response = messaging.webSocketMessaging(page, request, input.stream, Seq("json"))
    f.worker.drain()
    val refused = await(response)
    refused shouldBe a[WebSocketResponse.SendThenClose[?]]
    await(refused.output.pull()).get.asUtf8String shouldBe "[1]"
    await(refused.release())
    await(input.cancelSignal)
    f.opened.get() shouldBe 0
    f.resumed.get() shouldBe 0
    val fresh = Queue[Future, String]()
    GuardedPageFixture.outcome(f.attach(page, fresh)) shouldBe "view"
    f.close(fresh)
  }

  it should "cancel generation-bound transfers before looking up an application by key" in {
    val server = spoonbill.server.buildSpoonbillService(config, None)
    for (route <- List("form-data/1", "file/2/info", "file/3", "file/4/download")) {
      val data = Queue[Future, Bytes]()
      val path = PathAndQuery.fromString(s"/bridge/session/$route?$parameter=$maximum")
      val method = if (route.endsWith("/download")) Request.Method.Get else Request.Method.Post
      val request = Request(method, path, Nil, None, data.stream, Some("deviceId=device"))
      val response = await(server.http(request))
      response.status.code shouldBe 410
      response.contentLength shouldBe Some(0L)
      await(response.body.pull()) shouldBe None
      await(data.cancelSignal)
    }
  }

  "A guarded server" should "hide HTTP bridge routes before handling the render reference" in {
    val server = spoonbill.server.buildSpoonbillService(new GuardedPageFixture(None).sessions.config, None)
    val routes = List(
      Request.Method.Post -> "session/form-data/1",
      Request.Method.Post -> "long-polling/session/publish",
      Request.Method.Get  -> "session/file/4/download",
      Request.Method.Head -> "session/file/4/download"
    )
    for ((method, route) <- routes; query <- List("", s"?$parameter=$maximum")) {
      val data = Queue[Future, Bytes]()
      val path = PathAndQuery.fromString(s"/bridge/$route$query")
      val request = Request(method, path, Nil, None, data.stream, Some("deviceId=device"))
      await(server.http(request)).status.code shouldBe 404
      await(data.cancelSignal)
    }
  }
}
