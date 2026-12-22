package spoonbill.server.internal.services

import avocet.dsl.*
import avocet.dsl.html.*
import java.util.UUID
import java.util.concurrent.atomic.{AtomicInteger, AtomicLong}
import scala.collection.concurrent.TrieMap
import scala.concurrent.{Await, ExecutionContext, Future}
import scala.concurrent.duration.*
import spoonbill.Qsid
import spoonbill.core.security.{DeviceId, SessionId}
import spoonbill.core.security.Identifiers.ConnectionId
import spoonbill.effect.{Effect, Queue, Scheduler, Stream}
import spoonbill.internal.TimerTestSupport.{Reports, Worker}
import spoonbill.server.*
import spoonbill.state.{StateManager, StateStorage}
import spoonbill.state.javaSerialization.*
import spoonbill.web.{PathAndQuery, Request}

/**
 * One server whose pages have a custom guard, for the cases of a page that no
 * attach has claimed. The worker runs the tasks of the service when a case
 * drains it. The clock of the fresh-page records moves only when a case moves
 * it, and no timer of the service ever fires.
 *
 * @param lifetime
 *   the idle timeout of a session, which is the lifetime of an unclaimed page
 * @param storage
 *   the storage that the service makes for the guard, or the one that it makes
 *   outside the tests
 * @param brought
 *   the storage that the application brings instead
 * @param resume
 *   what `resume` of the guard answers for a page without a local state
 */
private[services] final class GuardedPageFixture(
  storage: Option[StateStorage.DefaultStateStorage[Future, Int]],
  lifetime: FiniteDuration = 10.seconds,
  resume: Option[() => Future[Unit]] = None,
  brought: Option[StateStorage[Future, Int]] = None
) {
  import GuardedPageFixture.*
  private given Effect[Future] = Effect.futureEffect

  val worker  = new Worker
  val reports = new Reports
  /** How often a guard was asked to open a page, to resume one, and to register one. */
  val opened, resumed, registered = new AtomicInteger()

  /** What an attach waits for while its guard opens, and at each check of an opened guard. */
  @volatile var opening, checking: () => Future[Unit] = () => Future.unit

  /** The HTTP checks and the id offered to the guard before rendering the document. */
  @volatile var authorizingHttp: () => Future[Unit] = () => Future.unit
  @volatile var prepared: Option[Qsid] = None

  /** How the guard registers a page that is rendered, if it does. */
  @volatile var registering: Option[() => Future[Unit]] = None

  /** Runs when the service reads the clock of the records. */
  @volatile var readingClock: () => Unit = () => ()
  private val nanos                      = new AtomicLong()

  private def guard: SessionGuard[Future, Int] = new SessionGuard[Future, Int] {
    val applicationStateInitialization: ApplicationStateInitialization[Future] =
      ApplicationStateInitialization.Retained[Future]()
    def authorize(state: Int): Future[Unit] = checking()
    def connected(state: Int): Future[Int]  = Future.successful(state)
    def close(): Future[Unit]               = Future.unit
  }
  private val control = new SessionAccessControl[Future, Int] {
    def authorizeHttp(request: Request.Head, state: Int): Future[Unit] = authorizingHttp()
    override def prepareHttp(qsid: Qsid, request: Request.Head, state: Int): Option[Future[Unit]] = {
      prepared = Some(qsid)
      registering.map { register =>
        registered.incrementAndGet()
        register()
      }
    }
    def open(qsid: Qsid, request: Request.Head, connection: ConnectionId): Future[SessionGuard[Future, Int]] = {
      opened.incrementAndGet()
      opening().map(_ => guard)(ExecutionContext.parasitic)
    }
    override def resume(
      qsid: Qsid,
      request: Request.Head,
      connection: ConnectionId
    ): Option[Future[SessionGuard[Future, Int]]] = GuardedPageFixture.this.resume.map { answer =>
      resumed.incrementAndGet()
      answer().map(_ => guard)(ExecutionContext.parasitic)
    }
  }
  private val config = SpoonbillServiceConfig[Future, Int, Unit](
    stateLoader = StateLoader.default(0),
    document = state => Html(body(p(s"count $state"))),
    reporter = reports,
    sessionMode = SessionMode.CustomGuard(control),
    sessionIdleTimeout = lifetime
  )(worker)
  val sessions = new SessionsService(
    config,
    new PageService(config),
    requiredTiming = Some(NoTimer),
    idleTiming = Some(NoTimer),
    nanoTime = () => { readingClock(); nanos.get() },
    drainTiming = Some(NoTimer),
    ownStorage = storage,
    suppliedStorage = brought
  )

  private def request(path: String): Request[Unit] =
    Request(Request.Method.Get, PathAndQuery.fromString(path), Nil, None, ())

  /** Run the entire HTTP render, including both checks around the document. */
  def renderHttp(): Future[HttpResponse[Future]] = {
    val http = new ServerSideRenderingService(sessions, sessions.pageService, config)
    val request: HttpRequest[Future] = Request(Request.Method.Get, PathAndQuery.Root, Nil, None, Stream.empty)
    val response = http.serverSideRenderedPage(request)
    worker.drain()
    response
  }

  /** A render of `page`, as a browser loads it before it connects. */
  def rendering(page: Qsid): Future[Int] = {
    val rendered = sessions.initAppState(page, request("/"))
    worker.drain()
    rendered
  }

  /** Renders a new page. A render also ends the records that have expired. */
  def render(): Qsid = {
    val page = Qsid.of("guarded-page", UUID.randomUUID().toString)
    await(rendering(page))
    page
  }

  /** An attach of `page`, with the input that it comes through. */
  def attach(
    page: Qsid,
    input: Queue[Future, String] = Queue[Future, String](),
    transport: PollAdmissionMachine.Transport = PollAdmissionMachine.Transport.WebSocket
  ): Future[SessionStart[Future]] = {
    val start = sessions.createAppIfNeeded(page, request("/bridge/web-socket/x"), input.stream, transport)
    worker.drain()
    start
  }

  /** The connection of a view closes. */
  def close(input: Queue[Future, String]): Unit = {
    await(input.close())
    worker.drain()
  }

  /** Whether `page` has a view. */
  def hasView(page: Qsid): Boolean = {
    val app = sessions.getApp(page)
    worker.drain()
    await(app).nonEmpty
  }

  /** Moves the clock of the fresh-page records, and nothing else. */
  def advance(by: FiniteDuration): Unit = { nanos.addAndGet(by.toNanos); () }
}

private[services] object GuardedPageFixture {
  def await[A](value: Future[A]): A = Await.result(value, 5.seconds)

  /** What an attach came to. */
  def outcome(start: Future[SessionStart[Future]]): String = start.value match {
    case None                                                      => "waits"
    case Some(scala.util.Success(SessionStart.Attached(_, _)))     => "view"
    case Some(scala.util.Success(SessionStart.Reload()))           => "reload"
    case Some(scala.util.Success(other))                           => other.toString
    case Some(scala.util.Failure(_: SessionAccessDenied))          => "denied"
    case Some(scala.util.Failure(error))                           => s"failed: ${error.getMessage}"
  }

  /** A scheduler of jobs that never run. */
  private object NoTimer extends SessionsService.RequiredTiming[Future] with SessionsService.IdleTiming[Future] {
    private val handle = new Scheduler.JobHandler[Future, Unit] {
      def unsafeCancel(): Unit   = ()
      def cancel(): Future[Unit] = Future.unit
      def result: Future[Unit]   = Future.unit
    }
    def scheduleOnce(delay: FiniteDuration)(job: => Future[Unit]): Future[Scheduler.JobHandler[Future, Unit]] =
      Future.successful(handle)
    def unsafeScheduleOnce(delay: FiniteDuration)(job: => Future[Unit]): Scheduler.JobHandler[Future, Unit] = handle
  }

  /**
   * The storage that a custom guard gets by default, with a record of what the
   * service asks of it. A case can hold a read, or run code in a write or a
   * removal.
   */
  final class Memory(capacity: Int = 5000)(using Effect[Future])
      extends StateStorage.DefaultStateStorage[Future, Int](capacity, allowDevMode = false) {
    val reads                                       = new AtomicInteger()
    val created, removed, dropped                   = TrieMap.empty[String, Int]
    @volatile var dropping, putting: () => Unit     = () => ()
    @volatile var reading: () => Future[Unit]       = () => Future.unit
    private def count(table: TrieMap[String, Int], session: SessionId): Unit = {
      table.updateWith(session.value)(n => Some(n.getOrElse(0) + 1))
      ()
    }
    override def exists(device: DeviceId, session: SessionId): Future[Boolean] = {
      reads.incrementAndGet()
      reading().flatMap(_ => super.exists(device, session))(ExecutionContext.parasitic)
    }
    override private[spoonbill] def getAtOnce(device: DeviceId, session: SessionId): StateManager[Future] = {
      reads.incrementAndGet()
      super.getAtOnce(device, session)
    }
    override def create(device: DeviceId, session: SessionId, state: Int): Future[StateManager[Future]] = {
      count(created, session)
      super.create(device, session, state)
    }
    override private[spoonbill] def putAtOnce(device: DeviceId, session: SessionId, state: Int): Unit = {
      putting()
      count(created, session)
      super.putAtOnce(device, session, state)
    }
    override def remove(device: DeviceId, session: SessionId): Unit = {
      count(removed, session)
      super.remove(device, session)
    }
    override private[spoonbill] def drop(device: DeviceId, session: SessionId): Unit = {
      dropping()
      count(dropped, session)
      super.drop(device, session)
    }
    /** Whether the storage has the state of `page`. */
    def holds(page: Qsid): Boolean = await(super.exists(page.deviceId, page.sessionId))
  }
}
