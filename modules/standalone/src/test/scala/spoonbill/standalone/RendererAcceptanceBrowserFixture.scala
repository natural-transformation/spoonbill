package spoonbill.standalone

import avocet.RendererCollisionWitnesses
import java.net.{InetSocketAddress, URLDecoder}
import java.nio.channels.AsynchronousChannelGroup
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}
import java.util.concurrent.Executors
import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger, AtomicReference}
import scala.concurrent.{Await, ExecutionContext, Future, Promise}
import scala.concurrent.duration.*
import spoonbill.{Context, Router}
import spoonbill.core.security.{DeviceId, SessionId}
import spoonbill.data.Bytes
import spoonbill.effect.{Effect, Reporter, Stream}
import spoonbill.http.io.ServerSocket
import spoonbill.server.{
  ContentSecurityPolicy,
  HttpRequest,
  HttpResponse,
  buildSpoonbillService,
  SpoonbillService,
  SpoonbillServiceConfig,
  StateLoader,
  WebSocketRequest,
  WebSocketResponse
}
import spoonbill.server.internal.services.ManagedPageService
import spoonbill.state.{StateManager, StateStorage}
import spoonbill.state.javaSerialization.*
import spoonbill.state.ownership.{InMemoryLease, InMemoryStateRepository, OwnedBrowserHosts}
import spoonbill.state.ownership.StorageProtocol.{Limits, Millis}
import spoonbill.web.{PathAndQuery, Request}

/**
 * Synthetic, loopback-only Spoonbill service used by
 * `scripts/test-renderer-acceptance.sh` (follow-up F2 of Avocet 2.0.0).
 *
 * Each run is a fresh, unguarded service whose page is rendered by
 * the real HTML5 SSR path. The browser keeps that parsed page as its baseline,
 * so the first event-driven patch addresses parsed nodes directly. Output is
 * passed through unchanged, except in the explicit `truncate-names` fault
 * mode, which shortens long names in DOM patches to the former Avocet 1.x
 * header limits to show that the browser assertions detect that defect.
 */
object RendererAcceptanceBrowserFixture {
  private implicit val effect: Effect[Future] = Effect.futureEffect
  private val idModes                         = Map("plain" -> false, "preset" -> true)
  private val faults                          = Set("none", "truncate-names")
  private val silentReporter = new Reporter {
    def debug(message: String): Unit                         = ()
    def debug(message: String, a: Any): Unit                 = ()
    def debug(message: String, a: Any, b: Any): Unit         = ()
    def debug(message: String, a: Any, b: Any, c: Any): Unit = ()
    def info(message: String): Unit                          = ()
    def warning(message: String): Unit                       = ()
    def warning(message: String, cause: Throwable): Unit     = ()
    def error(message: String): Unit                         = ()
    def error(message: String, cause: Throwable): Unit       = ()
  }

  /** Shortens each long name in a DOM patch frame, as the removed fixed-size headers did. */
  private def truncateNames(bytes: Bytes): Bytes = {
    val text = bytes.asUtf8String
    val payload = text.indexOf(':', text.indexOf(':') + 1) + 1
    if (!text.startsWith("[4,") && !text.startsWith("[4,", payload)) bytes
    else {
      val shortened = RendererAcceptanceDocuments.Names.truncatable.foldLeft(text) { case (frame, (name, limit)) =>
        frame.replace(s""""$name"""", s""""${name.take(limit)}"""")
      }
      Bytes.wrap(shortened.getBytes(StandardCharsets.UTF_8))
    }
  }

  /**
   * Key-only test storage and the sessions that a control made it forget: a
   * page whose stored state is gone before it connects. As with a state that
   * was removed, a later `create` of that session stores a new one. A control
   * can also spoil the state of a session: it is there, and its reads answer
   * no state, as the Java codec answers for a stream whose serial version changed.
   */
  private final class ForgettingStorage extends StateStorage[Future, Int] {
    val existsCalls = new AtomicInteger()
    val gets        = new AtomicInteger()
    val removals    = new AtomicInteger()
    private val underlying                                  = StateStorage[Future, Int]()
    private val forgotten                                   = java.util.concurrent.ConcurrentHashMap.newKeySet[String]()
    private val spoiled                                     = java.util.concurrent.ConcurrentHashMap.newKeySet[String]()
    override private[spoonbill] def localToProcess: Boolean = true
    def forget(session: String): Unit                       = { forgotten.add(session); () }
    def spoil(session: String): Unit                        = { spoiled.add(session); () }
    // The set holds texts, and its `contains` and `remove` take any object: a
    // session id, which equals no text, would never be found. So it asks for
    // the id's text.
    def exists(device: DeviceId, session: SessionId): Future[Boolean] = {
      existsCalls.incrementAndGet()
      if (forgotten.contains(session.value)) Future.successful(false) else underlying.exists(device, session)
    }
    def get(device: DeviceId, session: SessionId): Future[StateManager[Future]] = {
      gets.incrementAndGet()
      if (forgotten.contains(session.value)) Future.failed(new NoSuchElementException("Forgotten by the fixture"))
      else if (spoiled.contains(session.value)) underlying.get(device, session).map(unreadable)(ExecutionContext.parasitic)
      else underlying.get(device, session)
    }
    private def unreadable(manager: StateManager[Future]): StateManager[Future] = new StateManager[Future] {
      def snapshot: Future[StateManager.Snapshot]                             = manager.snapshot
      def read[T: spoonbill.state.StateDeserializer](nodeId: avocet.Id): Future[Option[T]] = Future.successful(None)
      def delete(nodeId: avocet.Id): Future[Unit]                             = manager.delete(nodeId)
      def write[T: spoonbill.state.StateSerializer](nodeId: avocet.Id, value: T): Future[Unit] = manager.write(nodeId, value)
    }
    def create(device: DeviceId, session: SessionId, state: Int): Future[StateManager[Future]] = {
      forgotten.remove(session.value)
      underlying.create(device, session, state)
    }
    def remove(device: DeviceId, session: SessionId): Unit = {
      underlying.remove(device, session)
      removals.incrementAndGet()
      ()
    }
  }

  /**
   * A hold on the route changes of a run (the `hold-route` and `release-route`
   * controls). While it is held, the state of a route waits for the release:
   * the server has taken the history event, but has neither rendered the new
   * route nor published its handlers. `waiting` counts the route changes that
   * wait for the release.
   */
  final class RouteHold {
    private val gate    = new AtomicReference[Option[Promise[Unit]]](None)
    private val counter = new AtomicInteger(0)
    def hold(): Unit    = { gate.compareAndSet(None, Some(Promise[Unit]())); () }
    def release(): Unit = gate.getAndSet(None).foreach(_.trySuccess(()))
    def waiting: Int    = counter.get()
    def await(implicit ec: ExecutionContext): Future[Unit] = gate.get() match {
      case None => Future.unit
      case Some(released) =>
        counter.incrementAndGet()
        released.future.andThen { case _ => counter.decrementAndGet() }
    }
  }

  /**
   * The route of the `resume` scenario: `/orders/<stage>`. An address can also
   * name the stage in its query, `/orders?stage=<stage>`, and bare `/orders`
   * is stage 0: a first address whose query matters.
   */
  private val orders = "/orders/([0-9]{1,6})".r
  private def resumeRouter(hold: RouteHold)(implicit ec: ExecutionContext) = Router[Future, Int](
    { case stage => PathAndQuery.fromString(s"/orders/$stage") },
    {
      case path if orders.matches(path.mkString) => _ => hold.await.map(_ => path.mkString.stripPrefix("/orders/").toInt)
      case path if path.asPath.mkString == "/orders" =>
        _ => hold.await.map(_ => path.param("stage").flatMap(_.toIntOption).getOrElse(0))
    }
  )

  /**
   * The route of the `resume-unicode` scenario: `/café/<stage>`. The server
   * writes the URL as it is, and the browser encodes it, so the route takes
   * the path in either form.
   */
  private val cafe = "/café/([0-9]{1,6})".r
  private def unicodeRouter(hold: RouteHold)(implicit ec: ExecutionContext) = Router[Future, Int](
    { case stage => PathAndQuery.fromString(s"/café/$stage") },
    {
      case path if cafe.matches(URLDecoder.decode(path.mkString, StandardCharsets.UTF_8)) =>
        _ => hold.await.map(_ => URLDecoder.decode(path.mkString, StandardCharsets.UTF_8).stripPrefix("/café/").toInt)
    }
  )

  /** The pathname stays /café while the stage changes in the query. */
  private def unicodeQueryRouter(hold: RouteHold)(implicit ec: ExecutionContext) = Router[Future, Int](
    { case stage => PathAndQuery.fromString("/café").withParam("stage", stage.toString) },
    { case path if URLDecoder.decode(path.asPath.mkString, StandardCharsets.UTF_8) == "/café" =>
      _ => hold.await.map(_ => path.param("stage").flatMap(_.toIntOption).getOrElse(0))
    }
  )

  private final class Run(val scenario: String, val presetIds: Boolean, val fault: String, timer: Option[InMemoryLease.Timer],
                          paired: Boolean)(
    implicit ec: ExecutionContext
  ) {
    val counters  = new RendererAcceptanceDocuments.Counters
    val storage   = new ForgettingStorage
    val routeHold = new RouteHold
    private val unicode = scenario == "resume-unicode" || scenario == "resume-unicode-query"
    private val resume  = scenario == "resume" || scenario == "resume-heartbeat" || scenario == "resume-long" || unicode
    private val mounted = scenario == "bootstrap"
    private val root    = if (mounted) PathAndQuery.Root / "a&b" else PathAndQuery.Root

    // Like a reverse proxy, strip the public prefix once, for both HTTP and upgrades.
    def local(request: HttpRequest[Future]): HttpRequest[Future] =
      if (mounted && request.pq.startsWith("a&b"))
        request.copy(pq = PathAndQuery.fromString(request.pq.mkString.stripPrefix(root.mkString)))
      else request

    private val config =
      SpoonbillServiceConfig[Future, Int, Any](
        stateLoader = StateLoader.default(0),
        document = RendererAcceptanceDocuments.document(scenario, counters),
        webSocketEnabled = scenario != "csp-polling",
        contentSecurityPolicy = scenario match {
          case "csp" | "csp-polling" | "csp-report" | "csp-eval" | "csp-live" =>
            Some { nonce =>
              val eval = if (scenario == "csp-eval") " 'unsafe-eval'" else ""
              val policy = s"script-src 'self' ${nonce.source}$eval; object-src 'none'; base-uri 'self'"
              if (scenario == "csp-report") ContentSecurityPolicy.reportOnly(policy)
              else ContentSecurityPolicy.enforced(policy)
            }
          case "csp-live-strict" =>
            Some(nonce => ContentSecurityPolicy.enforced(s"script-src ${nonce.source} 'strict-dynamic'"))
          case _ => None
        },
        rootPath = root,
        connectionLostWidget =
          if (mounted) RendererAcceptanceDocuments.bootstrapNotice
          else SpoonbillServiceConfig.defaultConnectionLostWidget[Context.Binding[Future, Int, Any]],
        router =
          if (scenario == "resume-unicode-query") unicodeQueryRouter(routeHold)
          else if (scenario == "resume-unicode") unicodeRouter(routeHold)
          else if (resume) resumeRouter(routeHold)
          else Router.empty[Future, Int],
        presetIds = presetIds,
        // Exercise all 10,000 transitions without sending 10,000 individual DOM frames.
        delayedRender = if (scenario == "burst") 1.millis else Duration.Zero,
        // `resume-heartbeat` runs the heartbeat of long polling: a tick every
        // 500 ms and the default limit of two.
        heartbeatInterval = if (scenario == "resume-heartbeat") 500.millis else 1.minute,
        // A short idle timeout lets a case end a view by blocking its polls.
        // A poll waits half of it, and a navigation the deadline of a poll:
        // 4.5 s. `resume-long` gives a navigation 20 s, for the cases that hold
        // one on purpose, so that a slow run does not reach the bound, and so
        // does `resume-unicode`, the same page at `/café/<stage>`.
        sessionIdleTimeout =
          if (scenario == "resume-long" || unicode) 30.seconds
          else if (resume) 6.seconds
          else 60.seconds,
        reporter = silentReporter
      )
    private val pendingPolls = new AtomicInteger()
    private val managed = timer.map { clock =>
      val store = InMemoryStateRepository(
        Limits(Millis(60000), Millis(30000), Millis(5000), Millis(5000), 1, 16, 16, 256, 32, 65536)
      )
      ManagedPageService.open(config, store, InMemoryLease.Settings(Millis(5000), 8), clock)
    }
    val hosts = Option.when(paired)(new OwnedBrowserHosts(config))
    val service: SpoonbillService[Future] = hosts.getOrElse(managed.map(_.service).getOrElse {
      // These scenarios exercise the key-only protocol and inject storage faults.
      buildSpoonbillService(config, None, suppliedStorage = Some(storage))
    })
    def close(): Unit = {
      hosts.foreach(_.close())
      managed.foreach(_.close())
    }
    def http(request: HttpRequest[Future]): Future[HttpResponse[Future]] = {
      val response = service.http(request)
      if (managed.nonEmpty && request.pq.asPath.mkString.endsWith("/subscribe") && !response.isCompleted) {
        pendingPolls.incrementAndGet()
        response.onComplete(_ => pendingPolls.decrementAndGet())(ExecutionContext.parasitic)
      }
      response
    }
    def output(source: Stream[Future, Bytes]): Stream[Future, Bytes] =
      if (fault == "truncate-names") source.map(truncateNames) else source
    def metadata: String =
      s"""{"scenario":"$scenario","presetIds":$presetIds,"fault":"$fault","witnessesCollide":true,${counters.json},"routeWaits":${routeHold.waiting},"pendingPolls":${pendingPolls.get()},"storageExists":${storage.existsCalls.get()},"storageGets":${storage.gets.get()},"storageRemovals":${storage.removals.get()},"names":${RendererAcceptanceDocuments.Names.json}}"""
  }

  def main(args: Array[String]): Unit = {
    require(args.length == 1, "Pass the readiness file path")
    // Refuse to start when a witness no longer collides in the resolved avocet-core JAR.
    RendererCollisionWitnesses.requireStillCollide()
    val executor                      = Executors.newFixedThreadPool(6)
    val maintenance                   = Executors.newSingleThreadScheduledExecutor()
    implicit val ec: ExecutionContext = ExecutionContext.fromExecutor(executor)
    val group                         = AsynchronousChannelGroup.withFixedThreadPool(4, Executors.defaultThreadFactory())
    val current = new AtomicReference[Option[Run]](None)
    val stopped = new AtomicBoolean()
    def active: Run = current.get().getOrElse(throw new IllegalStateException("Start a run first"))
    val service = new SpoonbillService[Future] {
      def http(request: HttpRequest[Future]): Future[HttpResponse[Future]] = {
        val path = request.pq.asPath.mkString
        if (path == "/health") HttpResponse.ok[Future]("ready")
        else if (path.startsWith("/fixture/start/")) {
          // /fixture/start/<scenario>/<plain|preset>/<none|truncate-names>
          path.stripPrefix("/fixture/start/").split('/').toList match {
            case scenario :: ids :: fault :: Nil
                if RendererAcceptanceDocuments.scenarios(scenario) && idModes.contains(ids) && faults(fault) &&
                  request.method == Request.Method.Post =>
              val timer = Option.when(request.param("owned").contains("1"))(InMemoryLease.timer(maintenance))
              current.synchronized {
                require(!stopped.get(), "Fixture stopped")
                val run = new Run(scenario, idModes(ids), fault, timer, paired = request.param("owned").contains("pair"))
                current.getAndSet(Some(run)).foreach(_.close())
                HttpResponse.ok[Future](run.metadata)
              }
            case _ => Future.failed(new IllegalArgumentException("Unknown fixture run"))
          }
        } else if (path == "/fixture/status") HttpResponse.ok[Future](active.metadata)
        else if (path.startsWith("/fixture/owned/") && request.method == Request.Method.Post) {
          active.hosts.get.control(path.stripPrefix("/fixture/owned/"), request)
        } else if (path.startsWith("/fixture/forget/") && request.method == Request.Method.Post) {
          // The stored state of this session is gone, as after a removal.
          active.storage.forget(path.stripPrefix("/fixture/forget/"))
          HttpResponse.ok[Future]("forgotten")
        } else if (path.startsWith("/fixture/unreadable/") && request.method == Request.Method.Post) {
          // The stored state of this session is there and reads as no state from now on.
          active.storage.spoil(path.stripPrefix("/fixture/unreadable/"))
          HttpResponse.ok[Future]("unreadable")
        } else if (path == "/fixture/hold-route" && request.method == Request.Method.Post) {
          // Route changes wait from now on, until the release.
          active.routeHold.hold()
          HttpResponse.ok[Future]("held")
        } else if (path == "/fixture/release-route" && request.method == Request.Method.Post) {
          active.routeHold.release()
          HttpResponse.ok[Future]("released")
        } else {
          val run = active
          run.http(run.local(request))
        }
      }
      def ws(request: WebSocketRequest[Future]): Future[WebSocketResponse[Future]] = {
        val run = active
        run.service.ws(request.copy(httpRequest = run.local(request.httpRequest))).map(_.mapOutput(run.output))
      }
    }
    val server  = new AtomicReference[Option[ServerSocket.ServerSocketHandler[Future]]](None)
    def cleanup(): Unit = if (stopped.compareAndSet(false, true)) {
      try Await.result(server.get().fold(Future.unit)(_.stopServingRequests()), 10.seconds)
      finally {
        try current.synchronized(current.getAndSet(None)).foreach(_.close())
        finally {
          maintenance.shutdownNow()
          group.shutdownNow()
          executor.shutdownNow()
        }
      }
    }
    Runtime.getRuntime.addShutdownHook(new Thread(() => cleanup(), "renderer-fixture-cleanup"))
    try {
      val handler = Await.result(
        buildServer[Future, Array[Byte]](
          service,
          new InetSocketAddress("127.0.0.1", 0),
          Some(group),
          gracefulShutdown = false
        ),
        15.seconds
      )
      server.set(Some(handler))
      val port = handler.localAddress.asInstanceOf[InetSocketAddress].getPort
      Files.writeString(Path.of(args(0)), s"http://127.0.0.1:$port")
      Await.result(Promise[Unit]().future, Duration.Inf)
    } finally cleanup()
  }
}
