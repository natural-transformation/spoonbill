package spoonbill.standalone

import avocet.dsl.*
import avocet.dsl.html.*
import java.net.InetSocketAddress
import java.nio.channels.AsynchronousChannelGroup
import java.nio.file.{Files, Path}
import java.util.concurrent.{Executors, TimeUnit, TimeoutException}
import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger, AtomicReference}
import scala.concurrent.{Await, ExecutionContext, Future, Promise}
import scala.concurrent.duration.*
import spoonbill.{Component, Context, Qsid, Router}
import spoonbill.core.auth.BrowserPolicy
import spoonbill.core.security.Identifiers.ConnectionId
import spoonbill.core.security.Versions.ViewOwnershipEpoch
import spoonbill.data.Bytes
import spoonbill.effect.{Effect, Stream}
import spoonbill.http.io.ServerSocket
import spoonbill.server.*
import spoonbill.server.internal.services.ManagedPageService
import spoonbill.state.javaSerialization.*
import spoonbill.state.ownership.InMemoryLease
import spoonbill.state.ownership.StorageProtocol.{Limits, Millis, Retention}
import spoonbill.web.{PathAndQuery, Request}

/** A synthetic loopback page: an old handler only records the stage it belongs to.
  * Output is observed unchanged; no patch, confirmation, callback or RPC reply is fabricated.
  */
object GuardedNavigationBrowserFixture {
  private implicit val effect: Effect[Future] = Effect.futureEffect

  def main(args: Array[String]): Unit = {
    require(args.length == 1, "Pass the readiness file path")
    val executor = Executors.newFixedThreadPool(6)
    implicit val ec: ExecutionContext = ExecutionContext.fromExecutor(executor)
    val timer = Executors.newSingleThreadScheduledExecutor()
    val maintenance = InMemoryLease.timer(timer)
    val group = AsynchronousChannelGroup.withFixedThreadPool(4, Executors.defaultThreadFactory())
    val origin = new AtomicReference("")
    def bounded[A](future: Future[A]): Future[A] = {
      val result = Promise[A]()
      val timeout = timer.schedule(new Runnable {
        def run(): Unit = { result.tryFailure(new TimeoutException("Fixture operation timed out")); () }
      }, 9, TimeUnit.SECONDS)
      future.onComplete { value => timeout.cancel(false); result.tryComplete(value); () }
      result.future
    }

    final class Run(recovery: Option[String]) {
      private val owned = recovery.nonEmpty
      private val reconstruct = recovery.contains("reconstruct")
      val armed = new AtomicBoolean()
      val closed = Promise[Unit]()
      val release = new AtomicReference[Option[() => Future[Unit]]](None)
      val renders = new AtomicInteger()
      val confirms = new AtomicInteger()
      val patches = new AtomicInteger()
      val rpcStarted = Promise[Unit]()
      val rpcDone = Promise[Unit]()
      val clicked = Promise[Unit]()
      // Each bounded record is an observation of this run, in one synchronized order.
      private var observations = Vector.empty[String]
      def record(value: String): Unit = synchronized {
        require(observations.size < 100, "Fixture observation bound exceeded")
        observations :+= value
      }
      def status: String = synchronized {
        s"""{"renders":${renders.get()},"confirms":${confirms.get()},"patches":${patches.get()},"closed":${closed.isCompleted},"events":[${observations.mkString(",") }]}"""
      }
      private val control = new SessionAccessControl[Future, Int] {
        def authorizeHttp(request: Request.Head, state: Int): Future[Unit] = Future.unit
        def open(qsid: Qsid, request: Request.Head, connection: ConnectionId) = guard(ViewOwnershipEpoch.initial)
        override def resume(qsid: Qsid, request: Request.Head, connection: ConnectionId) =
          Option.when(owned && closed.isCompleted)(guard(ViewOwnershipEpoch.initial.next.toOption.get, reconstruct))
        private def guard(epoch: ViewOwnershipEpoch, rebuild: Boolean = false): Future[SessionGuard[Future, Int]] =
          Future.successful(new SessionGuard[Future, Int] {
            val applicationStateInitialization =
              if (rebuild) ApplicationStateInitialization.Reconstructed[Future](() => {
                record("""{"kind":"acknowledged"}""")
                Future.unit
              })
              else ApplicationStateInitialization.Retained[Future]()
            override val ownershipEpoch = Some(epoch)
            def authorize(state: Int): Future[Unit] =
              if (rebuild && state != 2) Future.failed(new SessionAccessDenied) else Future.unit
            def connected(state: Int): Future[Int] = Future.successful(state)
            def close(): Future[Unit] = { closed.trySuccess(()); Future.unit }
          })
      }
      private val context = Context[Future, Int, Any]
      import context.*
      // The RGB state from the component example, with a deterministic edit.
      private val color = Component[Future, (Int, Int, Int), Unit, Unit]((0, 0, 0), "color") { (child, _, rgb) =>
        button(id := "color", rgb.toString, child.event("click")(_.transition(_ => (255, 0, 0))))
      }
      private val config = SpoonbillServiceConfig[Future, Int, Any](
        stateLoader = (_, request) => {
          if (reconstruct && closed.isCompleted) {
            require(request.pq.mkString == "/stage/2" && request.cookie("fixture-marker").contains("fresh"))
            record("""{"kind":"fresh-load"}""")
          }
          Future.successful(0)
        },
        delayedRender = 2.seconds,
        router = Router[Future, Int](
          { case stage => PathAndQuery.fromString(s"/stage/$stage") },
          { case path if path.mkString.matches("/stage/[012]") => _ =>
            val stage = path.mkString.stripPrefix("/stage/").toInt
            if (armed.get()) record(s"""{"kind":"route","stage":$stage}""")
            Future.successful(stage)
          }
        ),
        document = stage => {
          if (armed.get()) {
            renders.incrementAndGet()
            record(s"""{"kind":"render","stage":$stage}""")
          }
          Html(head(title("Guarded navigation fixture")), body(
            p(id := "stage", stage.toString),
            Option.when(owned)(div(color(()))).toList,
            button(id := "next", "Next", event("click")(access => access.transition(_ => 1))),
            button(id := "record", "Record stage", event("click")(access => access.state.map { current =>
              record(s"""{"kind":"handler","renderedStage":$stage,"currentStage":$current,"renders":${renders.get()},"patches":${patches.get()}}""")
              clicked.trySuccess(())
              ()
            })),
            button(id := "rpc", "Wait for browser", event("click")(access => {
              rpcStarted.trySuccess(())
              access.evalJs("new Promise(resolve => { window.fixtureResolveRpc = () => resolve('ok'); })").map { result =>
                require(result == "\"ok\"", s"Unexpected fixture RPC result: $result")
                record("""{"kind":"rpc-completed"}""")
                rpcDone.trySuccess(())
                ()
              }
            }))
          ))
        },
        sessionMode = SessionMode.CustomGuard(control, Some(AuthenticationCompletionConfig[Future](
          policy = BrowserPolicy.parse("fixture-binding", "fixture-session", Set(origin.get()), false, 60L, None).toOption.get,
          deliver = (_, _) => Future.successful(None),
          logout = (_, _) => Future.unit
        ))),
        heartbeatInterval = 1.minute,
        sessionIdleTimeout = 1.minute
      )
      private val managed = Option.when(owned) {
        val limits = Limits(Millis(60000), Millis(30000), Millis(5000), Millis(5000), 1, 4, 4, 64, 32, 65536)
        val repo = new ManagedPageService.GuardedRepository(limits, Retention.KeepFor(Millis(30000)))
        repo.open(config, InMemoryLease.Settings(Millis(5000), 4), maintenance)
      }
      val service = managed.fold(spoonbillService(config))(_.service)
      def observeInput(bytes: Bytes): Bytes = {
        if (armed.get() && bytes.asUtf8String.startsWith("[7,") && bytes.asUtf8String.split(":", 4).lift(2).contains("3")) record("""{"kind":"history-input"}""")
        bytes
      }
      def observeOutput(bytes: Bytes): Bytes = {
        if (armed.get()) {
          val text = bytes.asUtf8String
          if (text.startsWith("[20,")) { patches.incrementAndGet(); record("""{"kind":"patch"}""") }
          if (text.startsWith("[24,")) { confirms.incrementAndGet(); record("""{"kind":"confirmation"}""") }
        }
        bytes
      }
      def close(): Future[Unit] = {
        managed.foreach(_.close())
        release.get().fold(Future.unit)(_().flatMap(_ => closed.future))
      }
    }

    val current = new AtomicReference[Option[Run]](None)
    val service = new SpoonbillService[Future] {
      def http(request: HttpRequest[Future]): Future[HttpResponse[Future]] = {
        val path = request.pq.asPath.mkString
        if (path == "/health") HttpResponse.ok[Future]("ready")
        else if (path == "/fixture/start") {
          require(request.method == Request.Method.Post)
          bounded(current.get().fold(Future.unit)(_.close())).flatMap { _ =>
            current.set(Some(new Run(request.param("owned"))))
            HttpResponse.ok[Future]("ready")
          }
        } else if (path.startsWith("/fixture/")) {
          require(request.method == Request.Method.Post)
          val run = current.get().getOrElse(throw new IllegalStateException("Start a run first"))
          val result = path match {
            case "/fixture/arm" => run.armed.set(true); Future.unit
            case "/fixture/await-click" => run.clicked.future
            case "/fixture/await-rpc-start" => run.rpcStarted.future
            case "/fixture/await-rpc" => run.rpcDone.future
            case "/fixture/release" => run.close()
            case "/fixture/status" => Future.unit
            case _ => Future.failed(new IllegalArgumentException("Unknown fixture control"))
          }
          bounded(result).flatMap(_ => HttpResponse.ok[Future](run.status))
        } else current.get().getOrElse(throw new IllegalStateException("Start a run first")).service.http(request)
      }
      def ws(request: WebSocketRequest[Future]): Future[WebSocketResponse[Future]] = {
        val run = current.get().getOrElse(throw new IllegalStateException("Start a run first"))
        val observed = request.copy(httpRequest = request.httpRequest.copy(body = request.httpRequest.body.map(run.observeInput)))
        run.service.ws(observed).map { response =>
          val wrapped = response.mapOutput(_.map(run.observeOutput))
          run.release.set(Some(() => request.httpRequest.body.cancel().flatMap(_ => wrapped.release())))
          wrapped
        }
      }
    }
    val server = new AtomicReference[Option[ServerSocket.ServerSocketHandler[Future]]](None)
    val stopped = new AtomicBoolean()
    def cleanup(): Unit = if (stopped.compareAndSet(false, true)) {
      try Await.result(bounded(current.get().fold(Future.unit)(_.close())), 10.seconds)
      finally {
        try Await.result(server.get().fold(Future.unit)(_.stopServingRequests()), 10.seconds)
        finally { group.shutdownNow(); timer.shutdownNow(); executor.shutdownNow() }
      }
    }
    Runtime.getRuntime.addShutdownHook(new Thread(() => cleanup(), "guarded-navigation-fixture-cleanup"))
    try {
      val handler = Await.result(buildServer[Future, Array[Byte]](
        service, new InetSocketAddress("127.0.0.1", 0), Some(group), gracefulShutdown = false
      ), 15.seconds)
      server.set(Some(handler))
      origin.set(s"http://127.0.0.1:${handler.localAddress.asInstanceOf[InetSocketAddress].getPort}")
      Files.writeString(Path.of(args(0)), origin.get())
      Await.result(Promise[Unit]().future, Duration.Inf)
    } finally cleanup()
  }
}
