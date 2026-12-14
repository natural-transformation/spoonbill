package spoonbill.reactivestreams

import avocet.dsl.*
import avocet.dsl.html.*
import java.net.{InetSocketAddress, ServerSocket, Socket, SocketException, URI}
import java.net.http.{HttpClient, HttpRequest, HttpResponse, WebSocket}
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.concurrent.{Await, ExecutionContext, Future, Promise}
import scala.concurrent.duration.*
import spoonbill.Extension
import spoonbill.effect.Reporter
import spoonbill.server.SpoonbillServiceConfig
import spoonbill.server.internal.services.ManagedPageService
import spoonbill.state.javaSerialization.*
import spoonbill.state.ownership.{InMemoryLease, InMemoryStateRepository}
import spoonbill.state.ownership.StorageProtocol.{Limits, Millis}

/** Exercise the same application and two real listeners on each actor runtime. */
abstract class ActorHttpHostContract extends AnyFlatSpec with Matchers {
  protected trait Host {
    def start(port: Int): Future[Int]
    def borrow(): Future[(Int, () => Future[Unit])]
    def closePages(): Unit
    def terminated: Future[?]
    def shutdown(): Future[Unit]
  }
  protected def host(fixture: Fixture, coordinated: Boolean = true): Host
  private def await[A](future: Future[A]): A = Await.result(future, 15.seconds)

  protected final class Fixture(val allowExit: Future[Unit] = Future.unit) {
    private given ExecutionContext = ExecutionContext.global
    val registrations = new AtomicInteger()
    val cancellations = new AtomicInteger()
    val cancelled = Promise[Unit]()
    val beforeSystemExit = Promise[Int]()
    val attached = Promise[Unit]()
    val destroyed = Promise[Int]()
    private val store = InMemoryStateRepository(
      Limits(Millis(60000), Millis(30000), Millis(1000), Millis(5000), 1, 4, 4, 32, 8, 65536)
    )
    private val timer = new InMemoryLease.Timer {
      def every(period: Millis)(tick: () => Unit): () => Unit = {
        registrations.incrementAndGet()
        () => { cancellations.incrementAndGet(); cancelled.trySuccess(()); () }
      }
    }
    val config = SpoonbillServiceConfig[Future, Int, Unit](
      stateLoader = (_, _) => Future.successful(7),
      document = n => Html(body(p(s"count $n"))),
      extensions = List(Extension[Future, Int, Unit]("observe") { _ =>
        attached.trySuccess(())
        Future.successful(Extension.Handlers[Future, Int, Unit](
          onDestroy = state => { destroyed.trySuccess(state); Future.unit }
        ))
      })
    )
    def open(actual: SpoonbillServiceConfig[Future, Int, Unit]): ManagedPageService[Future] = {
      actual.reporter should not be theSameInstanceAs(Reporter.PrintReporter)
      actual.executionContext should be theSameInstanceAs config.executionContext
      ManagedPageService.open(actual, store, InMemoryLease.Settings(Millis(5000), 4), timer)
    }
  }

  private def get(client: HttpClient, port: Int, path: String): String = {
    val request = HttpRequest.newBuilder(URI.create(s"http://127.0.0.1:$port$path"))
      .header("Cookie", "deviceId=actor-host").timeout(java.time.Duration.ofSeconds(8)).build()
    val response = client.send(request, HttpResponse.BodyHandlers.ofString())
    response.statusCode() shouldBe 200
    response.body()
  }

  for (ws <- Seq(false, true)) {
    "The actor HTTP host" should s"keep one registration across listeners and retire its live view on shutdown (ws=$ws)" in {
      val fixture = new Fixture
      val app = host(fixture)
      val client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build()
      var socket = Option.empty[WebSocket]
      try {
        val port = await(app.start(0))
        val (other, stopListener) = await(app.borrow())
        val html = try get(client, other, "/") finally await(stopListener())
        html should include("count 7")
        fixture.registrations.get() shouldBe 1
        fixture.cancellations.get() shouldBe 0

        def field(name: String): String = (name + ":'([^']+)'").r.findFirstMatchIn(html)
          .getOrElse(fail(s"Missing $name in rendered page")).group(1)
        val session = field("sid")
        val cursor = s"page=${UUID.randomUUID()}&seen=0&__spoonbill_render=${field("render")}"
        if (ws) {
          val uri = URI.create(s"ws://127.0.0.1:$port/bridge/web-socket/$session?$cursor&resume=1")
          val first = Promise[String]()
          val listener = new WebSocket.Listener {
            override def onBinary(ws: WebSocket, bytes: ByteBuffer, last: Boolean) = {
              first.trySuccess(StandardCharsets.UTF_8.decode(bytes).toString)
              ws.request(1)
              null
            }
            override def onError(ws: WebSocket, error: Throwable): Unit = { first.tryFailure(error); () }
          }
          socket = Some(client.newWebSocketBuilder().header("Cookie", "deviceId=actor-host").subprotocols("json")
            .buildAsync(uri, listener).get(8, TimeUnit.SECONDS))
          await(first.future) shouldBe "@0"
        } else {
          get(client, port, s"/bridge/long-polling/$session/subscribe?$cursor")
        }
        await(fixture.attached.future)
        fixture.destroyed.isCompleted shouldBe false
        await(app.shutdown())
        await(fixture.beforeSystemExit.future) shouldBe 1
        await(fixture.destroyed.future) shouldBe 7
        fixture.cancellations.get() shouldBe 1
      } finally {
        socket.foreach(_.abort())
        client.close()
        await(app.shutdown())
      }
    }
  }

  it should "refuse WebSocket materialization on borrowed routes after the handle closes" in {
    val app = host(new Fixture)
    try {
      val (port, stopListener) = await(app.borrow())
      try {
        // The same missing view gives an independent reload frame even with
        // a closed page store. The socket gate must prevent that handoff.
        firstFrameByte(port) shouldBe 0x82 // Final binary frame
        app.closePages()
        firstFrameByte(port) should (be(-1) or be(0x88)) // EOF or Close
      } finally await(stopListener())
    } finally {
      app.closePages()
      await(app.shutdown())
    }
  }

  private def firstFrameByte(port: Int): Int = {
    val socket = new Socket()
    try {
      socket.connect(new InetSocketAddress("127.0.0.1", port), 3000)
      socket.setSoTimeout(5000)
      val request = "GET /bridge/web-socket/missing-view HTTP/1.1\r\nHost: localhost\r\n" +
        "Cookie: deviceId=actor-host\r\nConnection: Upgrade\r\nUpgrade: websocket\r\n" +
        "Sec-WebSocket-Version: 13\r\nSec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\nSec-WebSocket-Protocol: json\r\n\r\n"
      socket.getOutputStream.write(request.getBytes(StandardCharsets.US_ASCII))
      val input = socket.getInputStream
      // A refused handoff can reset the connection before or after the 101.
      // Connect failures and read timeouts must still fail the test.
      def read(): Int = try input.read() catch { case _: SocketException => -1 }
      val headers = new StringBuilder
      while (!headers.endsWith("\r\n\r\n") && headers.length < 8192) {
        val byte = read()
        if (byte == -1) return -1
        headers.append(byte.toChar)
      }
      headers.endsWith("\r\n\r\n") shouldBe true
      headers.toString should startWith("HTTP/1.1 101 ")
      read()
    } finally socket.close()
  }

  it should "retire pages even when system termination skips coordinated shutdown" in {
    val fixture = new Fixture
    val app = host(fixture, coordinated = false)
    try {
      await(app.start(0))
      fixture.cancellations.get() shouldBe 0
      await(app.shutdown())
      await(fixture.cancelled.future)
      fixture.beforeSystemExit.isCompleted shouldBe false
      fixture.cancellations.get() shouldBe 1
    } finally {
      app.closePages()
      await(app.shutdown())
    }
  }

  it should "reject a bind after the unbind phase while the actor system is still running" in {
    val resume = Promise[Unit]()
    val fixture = new Fixture(resume.future)
    val app = host(fixture)
    val stopping = app.shutdown()
    try {
      await(fixture.beforeSystemExit.future) shouldBe 0
      app.terminated.isCompleted shouldBe false
      val error = intercept[IllegalStateException](await(app.start(0)))
      error.getMessage shouldBe "HTTP host stopped during startup"
      app.terminated.isCompleted shouldBe false
      fixture.registrations.get() shouldBe 1
      fixture.cancellations.get() shouldBe 1
    } finally {
      resume.trySuccess(())
      await(stopping)
    }
  }

  it should "release the page registration before reporting a failed bind" in {
    val fixture = new Fixture
    val app = host(fixture)
    val occupied = new ServerSocket()
    try {
      occupied.bind(new InetSocketAddress("127.0.0.1", 0))
      val result = Await.ready(app.start(occupied.getLocalPort), 15.seconds)
      result.value.get.isFailure shouldBe true
      fixture.registrations.get() shouldBe 1
      fixture.cancellations.get() shouldBe 1
      await(app.terminated)
    } finally {
      occupied.close()
      await(app.shutdown())
    }
    fixture.cancellations.get() shouldBe 1
  }
}
