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
import spoonbill.core.security.Versions.{ViewOwnershipEpoch, ViewRevision}
import spoonbill.data.Bytes
import spoonbill.effect.{Effect, Stream}
import spoonbill.http.io.ServerSocket
import spoonbill.server.*
import spoonbill.server.internal.services.ManagedPageService
import spoonbill.snapshot.{SnapshotLoad, ViewSnapshotError, ViewSnapshotSession, ViewSnapshotStore}
import spoonbill.state.javaSerialization.*
import spoonbill.state.ownership.{InMemoryLease, RollingGuardedHosts}
import spoonbill.state.ownership.StorageProtocol.{Limits, Millis, Retention}
import spoonbill.web.{PathAndQuery, Request}

/** A synthetic loopback page: an old handler only records the stage it belongs to.
  * Output is observed unchanged; no patch, confirmation, callback or RPC reply is fabricated.
  */
object GuardedNavigationBrowserFixture {
  private implicit val effect: Effect[Future] = Effect.futureEffect
  private final case class Screen(stage: Int, nextClicks: Int = 0)

  def main(args: Array[String]): Unit = {
    require(args.length == 1, "Pass the readiness file path")
    val executor = Executors.newFixedThreadPool(6)
    implicit val ec: ExecutionContext = ExecutionContext.fromExecutor(executor)
    val hostTimer = Executors.newSingleThreadScheduledExecutor()
    val maintenance = InMemoryLease.timer(hostTimer)
    val group = AsynchronousChannelGroup.withFixedThreadPool(4, Executors.defaultThreadFactory())
    val origin = new AtomicReference("")
    def bounded[A](future: Future[A]): Future[A] = {
      val result = Promise[A]()
      val timeout = hostTimer.schedule(new Runnable {
        def run(): Unit = { result.tryFailure(new TimeoutException("Fixture operation timed out")); () }
      }, 9, TimeUnit.SECONDS)
      future.onComplete { value => timeout.cancel(false); result.tryComplete(value); () }
      result.future
    }

    final class Run(recovery: Option[String]) {
      private val rolling = recovery.contains("rolling")
      private val owned = recovery.nonEmpty && !rolling
      private val reconstruct = recovery.contains("reconstruct")
      private val projected = recovery.contains("projected")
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
      // Only the click count survives. The route comes from each new request.
      private var savedClicks = Option.empty[Int]
      private var revision = ViewRevision.initial
      private var activeEpoch = ViewOwnershipEpoch.initial
      private final class ClickStore(val ownerEpoch: ViewOwnershipEpoch) extends ViewSnapshotStore[Future, Int] {
        def load() = Run.this.synchronized {
          val result: SnapshotLoad[Int] = savedClicks match {
            case None    => SnapshotLoad.Empty(revision)
            case Some(n) => SnapshotLoad.Restored(revision, n)
          }
          Future.successful(Either.cond(activeEpoch == ownerEpoch, result, ViewSnapshotError.StaleOwner))
        }
        def save(expected: ViewRevision, value: Int) = Run.this.synchronized {
          if (activeEpoch != ownerEpoch) Future.successful(Left(ViewSnapshotError.StaleOwner))
          else if (revision != expected) Future.successful(Left(ViewSnapshotError.RevisionConflict))
          else Future.successful(expected.next.left.map(_ => ViewSnapshotError.RevisionExhausted).map { next =>
            savedClicks = Some(value)
            revision = next
            next
          })
        }
        def reset(expected: ViewRevision, value: Int) = Future.successful(Left(ViewSnapshotError.ResetNotRequired))
      }

      private val control = new SessionAccessControl[Future, Screen] {
        def authorizeHttp(request: Request.Head, state: Screen): Future[Unit] = Future.unit
        def open(qsid: Qsid, request: Request.Head, connection: ConnectionId) = guard(ViewOwnershipEpoch.initial)
        override def resume(qsid: Qsid, request: Request.Head, connection: ConnectionId) = Run.this.synchronized {
          if (rolling) {
            require(request.cookie("fixture-marker").contains("fresh"))
            record("""{"kind":"peer-resume"}""")
          }
          Option.when(recovery.nonEmpty && closed.isCompleted)(guard(activeEpoch, reconstruct))
        }
        private def guard(epoch: ViewOwnershipEpoch, rebuild: Boolean = false): Future[SessionGuard[Future, Screen]] =
          Future.successful(new SessionGuard[Future, Screen] {
            val applicationStateInitialization =
              if (rebuild) ApplicationStateInitialization.Reconstructed[Future](() => {
                record("""{"kind":"acknowledged"}""")
                Future.unit
              })
              else ApplicationStateInitialization.Retained[Future]()
            override val ownershipEpoch = Option.unless(projected)(epoch)
            override val viewSnapshots = Option.when(projected) {
              ViewSnapshotSession.projected[Future, Screen, Int](new ClickStore(epoch),
                _.nextClicks, (fresh, clicks) => fresh.copy(nextClicks = clicks))
            }
            def authorize(state: Screen): Future[Unit] =
              if (rebuild && state.stage != 2) Future.failed(new SessionAccessDenied) else Future.unit
            def connected(state: Screen): Future[Screen] = Future.successful(state)
            def close(): Future[Unit] = Run.this.synchronized {
              if (activeEpoch == epoch) activeEpoch = epoch.next.toOption.get
              closed.trySuccess(())
              Future.unit
            }
          })
      }
      private val context = Context[Future, Screen, Any]
      import context.*
      // The RGB state from the component example, with a deterministic edit.
      private val color = Component[Future, (Int, Int, Int), Unit, Unit]((0, 0, 0), "color") { (child, _, rgb) =>
        button(id := "color", rgb.toString, child.event("click")(_.transition(_ => (255, 0, 0))))
      }
      private val config = SpoonbillServiceConfig[Future, Screen, Any](
        stateLoader = (_, request) => {
          if ((reconstruct || projected) && closed.isCompleted) {
            require(request.pq.mkString == "/stage/2" && request.cookie("fixture-marker").contains("fresh"))
            record("""{"kind":"fresh-load"}""")
          }
          Future.successful(Screen(0))
        },
        delayedRender = 2.seconds,
        router = Router[Future, Screen](
          { case state => PathAndQuery.fromString(s"/stage/${state.stage}") },
          { case path if path.mkString.matches("/stage/[012]") => current =>
            val stage = path.mkString.stripPrefix("/stage/").toInt
            if (armed.get()) record(s"""{"kind":"route","stage":$stage}""")
            Future.successful(current.copy(stage = stage))
          }
        ),
        document = screen => {
          val stage = screen.stage
          if (armed.get()) {
            renders.incrementAndGet()
            record(s"""{"kind":"render","stage":$stage}""")
          }
          Html(head(title("Guarded navigation fixture")), body(
            p(id := "stage", stage.toString),
            Option.when(projected || rolling)(p(id := "next-clicks", screen.nextClicks.toString)).toList,
            Option.when(owned)(div(color(()))).toList,
            button(id := "next", "Next", event("click")(access =>
              access.transition(s => Screen(1, s.nextClicks + 1)))),
            button(id := "record", "Record stage", event("click")(access => access.state.map { current =>
              if (rolling) record(s"""{"kind":"click-count","value":${current.nextClicks}}""")
              record(s"""{"kind":"handler","renderedStage":$stage,"currentStage":${current.stage},""" +
                s""""renders":${renders.get()},"patches":${patches.get()}}""")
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
      private val host: Either[RollingGuardedHosts[Screen], ManagedSpoonbillService[Future]] = recovery match {
        case Some("rolling") => Left(new RollingGuardedHosts(config, hostTimer))
        case None            => Right(spoonbillService(config))
        case Some(mode)      => Right(openGuarded(mode))
      }
      private def openGuarded(mode: String): ManagedSpoonbillService[Future] = {
        // The capacity case fills the only view and frees it when the first tab disconnects.
        val capacity = mode == "capacity"
        val limits = Limits(Millis(60000), Millis(30000), Millis(5000), Millis(5000), 1, 4,
          if (capacity) 1 else 4, 64, 32, 65536)
        val retention = if (capacity) Retention.Discard else Retention.KeepFor(Millis(30000))
        val repo = new ManagedPageService.GuardedRepository(limits, retention, projected = projected)
        repo.open(config, InMemoryLease.Settings(Millis(5000), 4), maintenance)
      }
      val hosts = host.swap.toOption
      val service: SpoonbillService[Future] = host.fold(identity, _.service)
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
        val stopped = host.fold(_.close(), pages => { pages.close(); pages.termination })
        stopped.flatMap(_ => release.get().fold(Future.unit)(_().flatMap(_ => closed.future)))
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
            case "/fixture/restart" => run.hosts.get.restart(); run.closed.future
            case "/fixture/retire" => run.hosts.get.retire()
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
        finally { group.shutdownNow(); hostTimer.shutdownNow(); executor.shutdownNow() }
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
