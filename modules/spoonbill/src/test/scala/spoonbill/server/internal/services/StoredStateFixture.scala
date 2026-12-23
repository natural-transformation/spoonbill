package spoonbill.server.internal.services

import avocet.Id
import avocet.dsl.*
import avocet.dsl.html.*
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import scala.collection.concurrent.TrieMap
import scala.concurrent.{Await, ExecutionContext, Future, Promise}
import scala.concurrent.duration.*
import scala.util.Success
import spoonbill.{Qsid, Router}
import spoonbill.core.security.{DeviceId, SessionId}
import spoonbill.effect.{Effect, Queue, Reporter, Stream}
import spoonbill.internal.TimerTestSupport.Worker
import spoonbill.server.{SessionMode, SpoonbillServiceConfig, StateLoader}
import spoonbill.state.{StateDeserializer, StateManager, StateSerializer, StateStorage}
import spoonbill.state.javaSerialization.*
import spoonbill.web.{PathAndQuery, Request}

/** What the specs of an unguarded attach without a usable stored state share. */
private[services] object StoredStateFixture {
  given Effect[Future]              = Effect.futureEffect
  def await[A](value: Future[A]): A = Await.result(value, 5.seconds)

  /**
   * Records the debug lines, warnings and errors of one service.
   *
   * @param throwsOn
   *   the lines that it throws on, once it has recorded them
   */
  final class Recording(throwsOn: String => Boolean = _ => false) extends Reporter {
    @volatile var debugs   = Vector.empty[String]
    @volatile var warnings = Vector.empty[String]
    @volatile var errors   = Vector.empty[String]
    private def record(line: String)(add: => Unit): Unit = {
      synchronized(add)
      if (throwsOn(line)) throw new IllegalStateException(s"The reporter refuses: $line")
    }
    def error(message: String, cause: Throwable): Unit                = record(message)(errors :+= message)
    def error(message: String): Unit                                  = record(message)(errors :+= message)
    def warning(message: String, cause: Throwable): Unit              = record(message)(warnings :+= message)
    def warning(message: String): Unit                                = record(message)(warnings :+= message)
    def info(message: String): Unit                                   = ()
    def debug(message: String): Unit                                  = record(message)(debugs :+= message)
    def debug(message: String, arg1: Any): Unit                       = ()
    def debug(message: String, arg1: Any, arg2: Any): Unit            = ()
    def debug(message: String, arg1: Any, arg2: Any, arg3: Any): Unit = ()
    def reloads: Int = debugs.count(_.contains("the page is told to reload"))
    // The line that is written in the same step as the counter of missing
    // states. The counter is one for the whole JVM, and suites run in
    // parallel, so its exact count is read through this line of one service.
    def missingStates: Int = debugs.count(_.startsWith("State is missing for"))
    // The warning of an attach whose stored state reads as no state.
    def unreadable: Int = warnings.count(_ == "A stored state cannot be read; the page is told to reload")
    // The line of an attach that reads the stored state and builds a view.
    def creates: Int = debugs.count(_.startsWith("Create session"))
  }

  /** A repository in memory, under a storage of `StateStorage.fromRepository`. */
  final class Repository {
    val rows = TrieMap.empty[String, TrieMap[Id, Array[Byte]]]
    // While it is set, a snapshot cannot be loaded: the repository is down.
    @volatile var down = false
    // While it is set, a snapshot is loaded only once the promise completes.
    @volatile var gate: Option[Promise[Unit]] = None
    // While it is set, a deletion ends only once the promise completes, and fails if the promise does.
    @volatile var deletion: Option[Promise[Unit]] = None

    /** A storage over these rows, as one server has it. A second one is a server after a restart. */
    def newStorage(): StateStorage[Future, String] = StateStorage.fromRepository[Future, String](
      repositoryExists = key => Future.successful(rows.contains(key)),
      loadSnapshot = key =>
        if (down) Future.failed(new IOException("The repository is down"))
        else {
          val loaded = rows.getOrElse(key, TrieMap.empty).toMap
          gate.fold(Future.successful(loaded))(_.future.map(_ => loaded)(ExecutionContext.parasitic))
        },
      createSnapshot = (key, snapshot) => Future.successful { rows.put(key, TrieMap.from(snapshot)); () },
      writeNode = (key, node, bytes) => Future.successful { rows.getOrElseUpdate(key, TrieMap.empty).put(node, bytes); () },
      deleteNode = (key, node) => Future.successful { rows.get(key).foreach(_.remove(node)); () },
      removeRepository = key =>
        deletion.fold(Future.successful { rows.remove(key); () })(_.future.map { _ => rows.remove(key); () }(ExecutionContext.parasitic)),
      onRemoveError = _ => ()
    )
    val storage: StateStorage[Future, String] = newStorage()

    /** Puts a stream in place of the stored top-level state of the one row. */
    def replaceState(stream: Array[Byte]): Unit = { rows.values.foreach(_.put(Id.TopLevel, stream)); () }
  }

  /**
   * A storage of the application's own whose reads answer no state from the
   * time it is spoiled, as a codec does for a stream that it cannot read.
   */
  final class SpoiledReads(underlying: StateStorage[Future, String]) extends StateStorage[Future, String] {
    @volatile var spoiled = false
    override private[spoonbill] def localToProcess: Boolean = underlying.localToProcess
    def exists(deviceId: DeviceId, sessionId: SessionId): Future[Boolean] = underlying.exists(deviceId, sessionId)
    def create(deviceId: DeviceId, sessionId: SessionId, state: String): Future[StateManager[Future]] =
      underlying.create(deviceId, sessionId, state)
    def remove(deviceId: DeviceId, sessionId: SessionId): Unit = underlying.remove(deviceId, sessionId)
    def get(deviceId: DeviceId, sessionId: SessionId): Future[StateManager[Future]] =
      underlying.get(deviceId, sessionId).map { manager =>
        new StateManager[Future] {
          def snapshot: Future[StateManager.Snapshot] = manager.snapshot
          def read[T: StateDeserializer](nodeId: Id): Future[Option[T]] =
            if (spoiled) Future.successful(None) else manager.read[T](nodeId)
          def delete(nodeId: Id): Future[Unit]                             = manager.delete(nodeId)
          def write[T: StateSerializer](nodeId: Id, value: T): Future[Unit] = manager.write(nodeId, value)
        }: StateManager[Future]
      }(ExecutionContext.parasitic)
  }

  /**
   * The input of one attach, which counts how often it is cancelled.
   *
   * @param failing
   *   what its cancel does instead, for one that cannot close
   */
  final class Input(failing: Option[() => Future[Unit]] = None) extends Stream[Future, String] {
    val cancels             = new AtomicInteger()
    private val stream      = Queue[Future, String]().stream
    def pull(): Future[Option[String]] = stream.pull()
    def cancel(): Future[Unit] = {
      cancels.incrementAndGet()
      failing.fold(stream.cancel())(_())
    }
  }

  /**
   * One service of an application with a route `/orders/<id>`. The state
   * loader gives the home page; the router makes the order of the address.
   *
   * @param qsid
   *   the session; one that another service rendered, for a server after a restart
   */
  final class Fixture(
    val storage: Option[StateStorage[Future, String]] = None,
    val qsid: Qsid = Qsid.of("missing-state", UUID.randomUUID().toString),
    val reporter: Recording = new Recording
  ) {
    val worker = new Worker
    val loads  = new AtomicInteger()
    private val order                             = "/orders/([0-9]+)".r
    private val home: StateLoader[Future, String] = StateLoader.default("the home page")
    private val config = SpoonbillServiceConfig[Future, String, Any](
      // Counts the states that the loader makes.
      stateLoader = (device, request) => { loads.incrementAndGet(); home(device, request) },
      router = Router[Future, String](
        PartialFunction.empty,
        { case path if order.matches(path.mkString) =>
            _ => Future.successful(s"order ${order.findFirstMatchIn(path.mkString).get.group(1)}")
        }
      ),
      document = state => Html(body(div(state))),
      reporter = reporter,
      sessionMode = SessionMode.Legacy()
    )(worker)
    val service = new SessionsService(config, new PageService(config), suppliedStorage = storage)
    private val bridge = Request(Request.Method.Get, PathAndQuery.fromString("/bridge/web-socket/session"), Nil, None, ())

    def render(path: String): String = {
      val rendered = service.initAppState(qsid, Request(Request.Method.Get, PathAndQuery.fromString(path), Nil, None, ()))
      worker.drain()
      await(rendered)
    }

    /** Starts a WebSocket attach, and does not run it. */
    def startAttach(input: Stream[Future, String] = Queue[Future, String]().stream): Future[SessionStart[Future]] =
      service.createAppIfNeeded(qsid, bridge, input)

    def attach(input: Stream[Future, String] = Queue[Future, String]().stream): Future[SessionStart[Future]] = {
      val start = startAttach(input)
      worker.drain()
      start
    }

    /** A first poll of the session, as the long-polling bridge makes it. */
    def poll(input: Stream[Future, String] = Queue[Future, String]().stream): Future[SessionStart[Future]] = {
      val start = service.createAppIfNeeded(qsid, bridge, input, PollAdmissionMachine.Transport.Poll, Some(UUID.randomUUID()))
      worker.drain()
      start
    }

    def registered: Boolean = { val app = service.getApp(qsid); worker.drain(); await(app).nonEmpty }

    /** The state of the view that the session has now. */
    def viewState: Option[String] = {
      val app = service.getApp(qsid)
      worker.drain()
      await(app).flatMap { view =>
        val read = view.topLevelComponentInstance.browserAccess.state
        worker.drain()
        Some(await(read))
      }
    }
  }

  def isReload(start: Future[SessionStart[Future]]): Boolean = start.value match {
    case Some(Success(SessionStart.Reload())) => true
    case _                                    => false
  }
}
