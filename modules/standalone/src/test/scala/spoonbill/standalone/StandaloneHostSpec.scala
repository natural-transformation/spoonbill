package spoonbill.standalone

import avocet.dsl.*
import avocet.dsl.html.*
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
import spoonbill.server.{HttpResponse, SpoonbillServiceConfig}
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
    val removals = new AtomicInteger()
    val cancelled = Promise[Unit]()
    val holding = Promise[Unit]()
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
        else startupFailure.foreach(throw _)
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
      http = { case request if request.pq.mkString == "/hold" =>
        holding.trySuccess(())
        response.future
      }
    )
    val config = Future.successful(cfg)
    def open(): ManagedPageService[Future] =
      ManagedPageService.open(cfg, store, InMemoryLease.Settings(Millis(5000), 4), timer)

    override private[spoonbill] def openPages(config: SpoonbillServiceConfig[Future, Int, Unit]) =
      if (managed) Some(open()) else super.openPages(config)

    def start(onRemove: => Unit = ()): Future[Unit] = runServer { (address, hook) =>
      installed.success(address -> hook)
      () => { removals.incrementAndGet(); onRemove }
    }
  }

  private def withApp(bind: SocketAddress = local, managed: Boolean = true)(test: App => Unit): Unit = {
    val app = new App(bind, managed)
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
      app.response.completeWith(HttpResponse.ok[Future]("done"))
      pending.get(5, TimeUnit.SECONDS).body() shouldBe "done"
      stopping
    } finally {
      app.response.completeWith(HttpResponse.ok[Future]("done"))
      client.close()
    }
    await(shutdown)
    await(running)
    app.removals.get() shouldBe 1
  }

  it should "keep the public storage default and leave a borrowed service running" in withApp(managed = false) { app =>
    given ExecutionContext = app.executionContext
    val job = app.start()
    val (address, hook) = await(app.installed.future)
    val client = HttpClient.newHttpClient()
    val pages = app.open()
    try {
      val html = client.send(request(address, "/"), ClientResponse.BodyHandlers.ofString()).body()
      html should include("count 7")
      html should not include ",render:'"
      val listener = await(buildServer[Future, Array[Byte]](pages.service, local, Some(app.channelGroup), false))
      await(listener.stopServingRequests())
      await(listener.awaitShutdown())
      client.close()
      await(Future(hook.run())(ExecutionContext.global))
      await(job)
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
      val printed = Promise[Unit]()
      app.startupFailure = Some(new IllegalStateException("Startup failed") {
        override def printStackTrace(): Unit = { printed.success(()); () }
      })
      try {
        app.main(Array.empty)
        printed.isCompleted shouldBe true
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
