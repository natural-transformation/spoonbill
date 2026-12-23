package spoonbill.standalone

import avocet.dsl.*
import avocet.dsl.html.*
import java.io.{BufferedReader, InputStreamReader}
import java.net.{BindException, InetSocketAddress, ServerSocket, Socket, SocketAddress, URI}
import java.net.http.{HttpClient, HttpRequest, HttpResponse as ClientResponse}
import java.nio.channels.{AsynchronousChannelGroup, ClosedChannelException, ShutdownChannelGroupException}
import java.util.concurrent.{CancellationException, Executors, TimeUnit}
import java.util.concurrent.atomic.AtomicInteger
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.concurrent.{Await, ExecutionContext, Future, Promise}
import scala.concurrent.duration.*
import spoonbill.effect.{Effect, Reporter}
import spoonbill.server.{HttpResponse, ManagedSpoonbillService, SpoonbillService, SpoonbillServiceConfig}
import spoonbill.server.internal.services.ManagedPageService
import spoonbill.state.javaSerialization.*
import spoonbill.state.ownership.{InMemoryLease, InMemoryStateRepository}
import spoonbill.state.ownership.StorageProtocol.{Limits, Millis}

final class StandaloneHostSpec extends AnyFlatSpec with Matchers {
  private given Effect[Future] = Effect.futureEffect
  private val local = new InetSocketAddress("127.0.0.1", 0)
  private def await[A](task: Future[A]): A = Await.result(task, 8.seconds)

  private class App(bind: SocketAddress, managed: Boolean)
      extends SpoonbillApp[Future, Array[Byte], Int, Unit](bind, gracefulShutdown = true) {
    val installed = Promise[(SocketAddress, Thread)]()
    val destroyed = Promise[Int]()
    val announced = Promise[Unit]()
    val removals = new AtomicInteger()
    val cancelled = Promise[Unit]()
    val holding = Promise[Unit]()
    val requests = new AtomicInteger()
    val response = Promise[HttpResponse[Future]]()
    var startupFailure = Option.empty[Throwable]
    val reported = Promise[Throwable]()
    private val reports = new Reporter {
      export Reporter.PrintReporter.{debug, warning}
      def error(message: String): Unit = throw new IllegalStateException(message)
      def error(message: String, error: Throwable): Unit = {
        reported.trySuccess(error)
        throw new IllegalStateException(message)
      }
      def info(message: String): Unit =
        if (message.startsWith("Shutdown")) throw new IllegalStateException("Shutdown logging failed")
        else {
          startupFailure.foreach(throw _)
          if (message.startsWith("Server started")) announced.trySuccess(())
        }
    }
    private val timer = new InMemoryLease.Timer {
      def every(period: Millis)(tick: () => Unit): () => Unit = () => { cancelled.trySuccess(()); () }
    }
    private val store = InMemoryStateRepository(
      Limits(Millis(60000), Millis(30000), Millis(1000), Millis(5000), 1, 4, 4, 32, 8, 65536)
    )
    private val cfg = SpoonbillServiceConfig[Future, Int, Unit](
      stateLoader = (_, _) => Future.successful(7),
      document = n => Html(body(p(s"count $n"))),
      reporter = reports,
      extensions = List(spoonbill.Extension.pure[Future, Int, Unit]("shutdown") { _ =>
        spoonbill.Extension.Handlers[Future, Int, Unit](
          onDestroy = state => { destroyed.trySuccess(state); Future.unit }
        )
      }),
      http = { case request if request.pq.mkString == "/hold" =>
        requests.incrementAndGet()
        holding.trySuccess(())
        response.future
      }
    )
    val config = Future.successful(cfg)
    def open(): ManagedSpoonbillService[Future] =
      ManagedPageService.open(cfg, store, InMemoryLease.Settings(Millis(5000), 4), timer)

    override protected def openPages(
      config: SpoonbillServiceConfig[Future, Int, Unit]
    ): Option[ManagedSpoonbillService[Future]] =
      if (managed) Some(open()) else super.openPages(config)

    def start(onRemove: => Unit = ()): Future[Unit] = runServer { (address, hook) =>
      installed.success(address -> hook)
      () => { removals.incrementAndGet(); onRemove }
    }
  }

  // Keep the real service and local lease. Control only the signals that a
  // remote registration and retirement can deliver independently of close.
  private final class Delayed(bind: SocketAddress = local) extends App(bind, managed = true) {
    val registration = Promise[Unit]()
    val retirement = Promise[Unit]()
    val closes = new AtomicInteger()
    @volatile var ready = true

    override def open(): ManagedSpoonbillService[Future] = {
      val pages = super.open()
      new ManagedSpoonbillService[Future] {
        val service = pages.service
        val started = registration.future
        def isReady = ready && !retirement.isCompleted && pages.isReady
        val termination = retirement.future
        def close(): Unit = {
          closes.incrementAndGet()
          pages.close()
        }
      }
    }
  }

  private def withApp(bind: SocketAddress = local, managed: Boolean = true)(test: App => Unit): Unit =
    withHost(new App(bind, managed))(test)

  private def withHost[A <: App](app: A)(test: A => Unit): Unit = {
    try {
      test(app)
      // The app owns the group. Orderly shutdown detects a leaked listener.
      app.channelGroup.isShutdown shouldBe false
      app.channelGroup.shutdown()
      app.channelGroup.awaitTermination(5, TimeUnit.SECONDS) shouldBe true
    } finally {
      app.channelGroup.shutdownNow()
      app.executionContext.shutdown()
    }
  }

  private def request(address: SocketAddress, path: String): HttpRequest = {
    val port = address.asInstanceOf[InetSocketAddress].getPort
    HttpRequest.newBuilder(URI.create(s"http://127.0.0.1:$port$path")).timeout(java.time.Duration.ofSeconds(5)).build()
  }

  "SpoonbillApp" should "retire its pages before the hook and server wait for a live request" in withApp() { app =>
    val running = app.start()
    val (address, hook) = await(app.installed.future)
    val client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build()
    val shutdown = try {
      val html = client.send(request(address, "/"), ClientResponse.BodyHandlers.ofString()).body()
      html should include("count 7")
      html should include(",render:'")
      val pending = client.sendAsync(request(address, "/hold"), ClientResponse.BodyHandlers.ofString())
      await(app.holding.future)
      app.cancelled.isCompleted shouldBe false
      val stopping = Future(hook.run())(ExecutionContext.global)
      await(app.cancelled.future)
      running.isCompleted shouldBe false
      stopping.isCompleted shouldBe false
      // Only one registration fits. Reuse it while the old client is still draining.
      app.open().close()
      app.response.completeWith(HttpResponse.ok[Future]("done", Seq("connection" -> "keep-alive")))
      val result = pending.get(5, TimeUnit.SECONDS)
      result.body() shouldBe "done"
      result.headers().allValues("Connection") shouldBe java.util.List.of("close")
      stopping
    } finally {
      app.response.completeWith(HttpResponse.ok[Future]("done"))
      client.close()
    }
    await(shutdown)
    await(running)
    app.removals.get() shouldBe 1
  }

  it should "wait for registration before binding and for retirement before the hook returns" in {
    val occupied = new ServerSocket()
    try {
      occupied.bind(local)
      withHost(new Delayed(occupied.getLocalSocketAddress)) { app =>
        val running = app.start()
        running.isCompleted shouldBe false
        app.installed.isCompleted shouldBe false
        // Even a tentative bind before registration would fail on this port.
        occupied.close()
        app.registration.success(())
        val (_, hook) = await(app.installed.future)
        await(app.announced.future)
        val stopping = Future(hook.run())(ExecutionContext.global)
        try {
          await(app.cancelled.future)
          // There are no connections to keep either caller waiting.
          stopping.isCompleted shouldBe false
          running.isCompleted shouldBe false
        } finally app.retirement.trySuccess(())
        await(stopping)
        await(running)
        app.closes.get() shouldBe 1
      }
    } finally occupied.close()
  }

  it should "refuse new requests only while the local service is unready" in withHost(new Delayed()) { app =>
    app.registration.success(())
    val running = app.start()
    val (address, hook) = await(app.installed.future)
    await(app.announced.future)
    val client = HttpClient.newHttpClient()
    try {
      def getPage() = client.send(request(address, "/"), ClientResponse.BodyHandlers.ofString())
      app.ready = false
      getPage().statusCode() shouldBe 503
      app.closes.get() shouldBe 0
      app.ready = true
      getPage().body() should include("count 7")
    } finally {
      client.close()
      val stop = Future(hook.run())(ExecutionContext.global)
      try await(app.cancelled.future)
      finally app.retirement.trySuccess(())
      await(stop)
      await(running)
    }
  }

  it should "close a failed registration and preserve the original startup error" in withHost(new Delayed()) { app =>
    val running = app.start()
    val failure = new IllegalStateException("Registration refused")
    app.registration.failure(failure)
    await(app.cancelled.future)
    app.retirement.failure(new IllegalStateException("Cleanup also failed"))
    await(running.failed) should be theSameInstanceAs failure
    app.installed.isCompleted shouldBe false
    app.closes.get() shouldBe 1
  }

  it should "stop on terminal loss even while the registration reply is pending" in withHost(new Delayed()) { app =>
    val running = app.start()
    val lost = new IllegalStateException("Lease lost during startup")
    app.retirement.failure(lost)
    await(running.failed) should be theSameInstanceAs lost
    app.installed.isCompleted shouldBe false
    app.closes.get() shouldBe 1
  }

  it should "refuse to publish a successful registration that is no longer ready" in withHost(new Delayed()) { app =>
    val running = app.start()
    app.ready = false
    app.registration.success(())
    await(app.cancelled.future)
    app.retirement.success(())
    await(running.failed) shouldBe a[IllegalStateException]
    app.installed.isCompleted shouldBe false
    app.closes.get() shouldBe 1
  }

  it should "stop the listener and surface terminal storage loss without a hook signal" in withHost(new Delayed()) { app =>
    val running = app.start()
    app.registration.success(())
    val (address, _) = await(app.installed.future)
    await(app.announced.future)
    val lost = new IllegalStateException("Page service lost its lease")
    app.retirement.failure(lost)
    await(running.failed) should be theSameInstanceAs lost
    app.removals.get() shouldBe 1
    app.closes.get() shouldBe 1
    val probe = new ServerSocket()
    try probe.bind(address)
    finally probe.close()
  }

  it should "keep the lease failure that triggered shutdown when a draining connection also fails" in withHost(new Delayed()) { app =>
    val host = new StandaloneHost[Future](Reporter.PrintReporter)
    app.registration.success(())
    val pages = await(host.open(app.open()))
    val lost = new IllegalStateException("Lease lost")
    val drain = Promise[Unit]()
    val running = host.serve(pages, Future.never, drain.future)
    app.retirement.failure(lost)
    await(app.cancelled.future)
    running.isCompleted shouldBe false
    val closed = new ClosedChannelException
    drain.failure(closed)
    await(running.failed) should be theSameInstanceAs lost
    lost.getSuppressed.toList shouldBe List(closed)
  }

  it should "skip the startup announcement when the installed hook already claimed shutdown" in withHost(new Delayed()) { app =>
    val host = new StandaloneHost[Future](Reporter.PrintReporter)
    app.registration.success(())
    val pages = await(host.open(app.open()))
    val stopping = host.stop()
    await(app.cancelled.future)
    try await(host.announce(pages)(fail("Announced a stopped server")))
    finally app.retirement.trySuccess(())
    await(stopping)
  }

  it should "recheck readiness before announcing a bound server" in withHost(new Delayed()) { app =>
    app.registration.success(())
    val running = app.runServer { (_, _) =>
      app.ready = false
      () => { app.removals.incrementAndGet(); () }
    }
    await(app.cancelled.future)
    app.retirement.success(())
    await(running.failed) shouldBe a[IllegalStateException]
    app.announced.isCompleted shouldBe false
    app.removals.get() shouldBe 1
  }

  private val get = "GET /hold HTTP/1.1\r\nHost: localhost\r\n\r\n"
  private val upgrade = "GET /bridge/web-socket/retired HTTP/1.1\r\nHost: localhost\r\n" +
    "Upgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Version: 13\r\n" +
    "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n\r\n"

  Seq("request" -> get, "upgrade" -> upgrade).foreach { (kind, late) =>
    it should s"refuse a new $kind on an existing connection and close it after stop" in withApp() { app =>
      val running = app.start()
      val (address, hook) = await(app.installed.future)
      val socket = new Socket()
      try {
        socket.connect(address, 3000)
        socket.setSoTimeout(5000)
        val reader = new BufferedReader(new InputStreamReader(socket.getInputStream, "US-ASCII"))
        def headers() = Iterator.continually(reader.readLine()).takeWhile(line => line != null && line.nonEmpty).toList
        app.response.completeWith(HttpResponse.ok[Future](""))
        socket.getOutputStream.write(get.getBytes("US-ASCII"))
        headers().head should startWith("HTTP/1.1 200 ")
        val stopping = Future(hook.run())(ExecutionContext.global)
        await(app.cancelled.future)
        socket.getOutputStream.write(late.getBytes("US-ASCII"))
        val refusal = headers()
        refusal.head should startWith("HTTP/1.1 503 ")
        refusal should contain("Connection: close")
        reader.read() shouldBe -1
        app.requests.get() shouldBe 1
        await(stopping)
        await(running)
      } finally socket.close()
    }
  }

  it should "let a waiting long poll retry on the next host and close its connection" in {
    // Signal only after dispatch to the real page service, so the 503
    // cannot come from the admission check on a request sent too late.
    val pollEntered = Promise[Boolean]()
    val app = new App(local, managed = true) {
      override def open(): ManagedSpoonbillService[Future] = {
        val pages = super.open()
        val delegate = pages.service
        new ManagedSpoonbillService[Future] {
          export pages.{started, isReady, termination, close}
          val service = new SpoonbillService[Future] {
            export delegate.ws
            def http(request: spoonbill.server.HttpRequest[Future]): Future[HttpResponse[Future]] = {
              val answer = delegate.http(request)
              if (request.param("seen").contains("1")) pollEntered.trySuccess(!answer.isCompleted)
              answer
            }
          }
        }
      }
    }
    withHost(app) { server =>
      val running = server.start()
      val (address, hook) = await(server.installed.future)
      val client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build()
      val shutdown = try {
        def ask(path: String) = HttpRequest.newBuilder(request(address, path), (_, _) => true)
          .header("Cookie", "deviceId=waiting").build()
        val html = client.send(ask("/"), ClientResponse.BodyHandlers.ofString()).body()
        def field(name: String) = s"$name:'([^']+)'".r.findFirstMatchIn(html).get.group(1)
        val page = java.util.UUID.randomUUID()
        def poll(seen: Int) = client.sendAsync(
          ask(s"/bridge/long-polling/${field("sid")}/subscribe?page=$page&seen=$seen&__spoonbill_render=${field("render")}"),
          ClientResponse.BodyHandlers.ofString())
        poll(0).get(5, TimeUnit.SECONDS).headers().firstValue("spoonbill-frame").orElse("") shouldBe "1"
        val waiting = poll(1)
        await(pollEntered.future) shouldBe true
        val stopping = Future(hook.run())(ExecutionContext.global)
        val result = waiting.get(5, TimeUnit.SECONDS)
        result.statusCode() shouldBe 503
        result.body() shouldBe ""
        result.headers().firstValue("Connection").orElse("") shouldBe "close"
        stopping
      } finally client.close()
      await(shutdown)
      await(running)
    }
  }

  it should "keep the public storage default and leave a borrowed service running" in withApp(managed = false) { app =>
    given ExecutionContext = app.executionContext
    val job = app.start()
    val (address, hook) = await(app.installed.future)
    val client = HttpClient.newHttpClient()
    val pages = app.open()
    try {
      def get(path: String) = {
        val req = HttpRequest.newBuilder(request(address, path), (_, _) => true)
          .header("Cookie", "deviceId=default").build()
        client.send(req, ClientResponse.BodyHandlers.ofString())
      }
      val html = get("/").body()
      html should include("count 7")
      html should include(",render:'")
      def field(name: String) = s"$name:'([^']+)'".r.findFirstMatchIn(html).get.group(1)
      val cursor = s"page=${java.util.UUID.randomUUID()}&seen=0&__spoonbill_render=${field("render")}"
      val attached = get(s"/bridge/long-polling/${field("sid")}/subscribe?$cursor")
      attached.headers().firstValue("spoonbill-frame").orElse("") shouldBe "1"
      val listener = await(buildServer[Future, Array[Byte]](pages.service, local, Some(app.channelGroup), false))
      await(listener.stopServingRequests())
      await(listener.awaitShutdown())
      client.close()
      app.destroyed.isCompleted shouldBe false
      await(Future(hook.run())(ExecutionContext.global))
      await(job)
      await(app.destroyed.future) shouldBe 7
      app.cancelled.isCompleted shouldBe false
    } finally {
      client.close()
      pages.close()
    }
  }

  it should "release the registration on bind failure" in {
    val occupied = new ServerSocket()
    try {
      occupied.bind(local)
      withApp(occupied.getLocalSocketAddress) { app =>
        intercept[BindException](await(app.start()))
        app.installed.isCompleted shouldBe false
        app.cancelled.isCompleted shouldBe true
        app.open().close()
      }
    } finally occupied.close()
  }

  it should "retire pages on accept failure even with a handler still running and no shutdown signal" in {
    val app = new App(local, managed = true)
    val socket = new Socket()
    try {
      val running = app.start()
      socket.connect(await(app.installed.future)._1, 3000)
      socket.getOutputStream.write("GET /hold HTTP/1.1\r\nHost: localhost\r\n\r\n".getBytes("US-ASCII"))
      await(app.holding.future)
      app.channelGroup.shutdownNow()
      await(app.cancelled.future)
      app.removals.get() shouldBe 1
      running.isCompleted shouldBe false
      app.response.completeWith(HttpResponse.ok[Future]("done"))
      // The handler can start before the next accept. shutdownNow can
      // close a pending accept or prevent dispatch of its completion.
      await(running.failed) match {
        case _: ClosedChannelException | _: ShutdownChannelGroupException => succeed
        case other => fail("Unexpected listener failure", other)
      }
    } finally {
      app.response.completeWith(HttpResponse.ok[Future]("done"))
      socket.close()
      app.channelGroup.shutdownNow()
      app.executionContext.shutdown()
    }
  }

  Seq(false, true).foreach { supplied =>
    it should s"shut down only its own channel group on main failure (supplied=$supplied)" in {
      val app =
        if (supplied) new App(local, managed = true) {
          override val channelGroup = AsynchronousChannelGroup.withFixedThreadPool(1, Executors.defaultThreadFactory())
        }
        else new App(local, managed = true)
      val failure = new IllegalStateException("Startup failed")
      app.startupFailure = Some(failure)
      try {
        app.runToEnd() shouldBe Left(failure)
        app.cancelled.isCompleted shouldBe true
        app.channelGroup.isShutdown shouldBe !supplied
        if (supplied) app.channelGroup.shutdown()
        app.channelGroup.awaitTermination(5, TimeUnit.SECONDS) shouldBe true
        await(Future(42)(app.executionContext)) shouldBe 42
      } finally {
        app.channelGroup.shutdownNow()
        app.executionContext.shutdown()
      }
    }
  }

  it should "accept shutdown as soon as the hook is published" in withApp() { app =>
    app.startupFailure = Some(new AssertionError("Logged startup after shutdown"))
    val running = app.runServer { (_, hook) =>
      await(Future(hook.run())(ExecutionContext.global))
      // The server cannot reach its own cleanup until installation returns.
      app.cancelled.isCompleted shouldBe true
      () => { app.removals.incrementAndGet(); () }
    }
    await(running)
    app.removals.get() shouldBe 1
  }

  it should "close the bound listener and its pages when hook installation fails" in withApp() { app =>
    val failed = new IllegalStateException("Cannot register hook")
    intercept[IllegalStateException](await(app.runServer((_, _) => throw failed))) should be theSameInstanceAs failed
    app.cancelled.isCompleted shouldBe true
  }

  it should "keep the startup failure when hook removal and reporting also fail" in withApp() { app =>
    val failed = new IllegalStateException("Cannot announce startup")
    val cleanup = new IllegalStateException("Cannot unregister hook")
    app.startupFailure = Some(failed)
    intercept[IllegalStateException](await(app.start(throw cleanup))) should be theSameInstanceAs failed
    await(app.reported.future) should be theSameInstanceAs cleanup
    app.removals.get() shouldBe 1
    app.cancelled.isCompleted shouldBe true
  }

  "A concurrent finalizer" should "release a late handle and refuse the next acquisition" in {
    val host = new StandaloneHost[Future](Reporter.PrintReporter)
    val incoming = Promise[Int]()
    val released = Promise[Int]()
    val result = host.acquire(incoming.future)(value => Future.successful { released.success(value); () })
    await(host.stop())
    incoming.success(42)
    intercept[CancellationException](await(result))
    await(released.future) shouldBe 42
    intercept[CancellationException](await(host.acquire[Int](fail("Already stopped"))(_ => Future.unit)))
  }

  it should "share one cleanup and wait for listener stop before retiring the service" in {
    val host = new StandaloneHost[Future](Reporter.PrintReporter)
    val gate = Promise[Unit]()
    var events = Vector.empty[String]
    await(host.acquire(Future.unit)(_ => { events :+= "pages"; Future.unit }))
    await(host.acquire(Future.unit)(_ => { events :+= "listener"; gate.future }))
    val first = host.stop()
    val second = host.stop()
    events shouldBe Vector("listener")
    first.isCompleted shouldBe false
    second.isCompleted shouldBe false
    gate.success(())
    await(first)
    await(second)
    events shouldBe Vector("listener", "pages")
  }
}
