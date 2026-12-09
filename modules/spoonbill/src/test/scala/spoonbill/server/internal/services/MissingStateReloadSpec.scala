package spoonbill.server.internal.services

import avocet.Id
import avocet.dsl.*
import avocet.dsl.html.*
import java.io.{IOException, InvalidObjectException}
import java.nio.charset.StandardCharsets.UTF_8
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.collection.concurrent.TrieMap
import scala.concurrent.{Await, ExecutionContext, Future, Promise}
import scala.concurrent.duration.*
import scala.util.{Failure, Success}
import spoonbill.{Metrics, Qsid, Router}
import spoonbill.core.security.{DeviceId, SessionId}
import spoonbill.effect.{Effect, Queue, Reporter}
import spoonbill.internal.TimerTestSupport.Worker
import spoonbill.server.{SessionMode, SpoonbillServiceConfig, StateLoader}
import spoonbill.state.{StateDeserializer, StateManager, StateSerializer, StateStorage, javaSerialization}
import spoonbill.state.javaSerialization.*
import spoonbill.web.{PathAndQuery, Request}

/**
 * An unguarded attach never builds a state. When the stored state of its
 * session is missing, the page is told to reload: it loads again, is rendered
 * from its own address, and stores a new state. ADR 0006 records the decision
 * and its cost. A state that is there and reads as no state, as the Java codec
 * answers for a stream whose serial version changed, is answered the same way.
 */
class MissingStateReloadSpec extends AnyFlatSpec with Matchers {
  private given Effect[Future]              = Effect.futureEffect
  private def await[A](value: Future[A]): A = Await.result(value, 5.seconds)

  private val missing = "the page is told to reload"

  /** Records the debug lines, warnings and errors of one service. */
  private final class Recording extends Reporter {
    @volatile var debugs   = Vector.empty[String]
    @volatile var warnings = Vector.empty[String]
    @volatile var errors   = Vector.empty[String]
    def error(message: String, cause: Throwable): Unit                = synchronized(errors :+= message)
    def error(message: String): Unit                                  = synchronized(errors :+= message)
    def warning(message: String, cause: Throwable): Unit              = synchronized(warnings :+= message)
    def warning(message: String): Unit                                = synchronized(warnings :+= message)
    def info(message: String): Unit                                   = ()
    def debug(message: String): Unit                                  = synchronized(debugs :+= message)
    def debug(message: String, arg1: Any): Unit                       = ()
    def debug(message: String, arg1: Any, arg2: Any): Unit            = ()
    def debug(message: String, arg1: Any, arg2: Any, arg3: Any): Unit = ()
    def reloads: Int = debugs.count(_.contains(missing))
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
  private final class Repository {
    val rows = TrieMap.empty[String, TrieMap[Id, Array[Byte]]]
    // While it is set, a snapshot cannot be loaded: the repository is down.
    @volatile var down = false
    // While it is set, a snapshot is loaded only once the promise completes.
    @volatile var gate: Option[Promise[Unit]] = None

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
      removeRepository = key => Future.successful { rows.remove(key); () }
    )
    val storage: StateStorage[Future, String] = newStorage()

    /** Puts a stream in place of the stored top-level state of the one row. */
    def replaceState(stream: Array[Byte]): Unit = { rows.values.foreach(_.put(Id.TopLevel, stream)); () }
  }

  /**
   * A storage of the application's own whose reads answer no state from the
   * time it is spoiled, as a codec does for a stream that it cannot read.
   */
  private final class SpoiledReads(underlying: StateStorage[Future, String]) extends StateStorage[Future, String] {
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
          def delete(nodeId: Id): Future[Unit]                        = manager.delete(nodeId)
          def write[T: StateSerializer](nodeId: Id, value: T): Future[Unit] = manager.write(nodeId, value)
        }: StateManager[Future]
      }(ExecutionContext.parasitic)
  }

  /**
   * One service of an application with a route `/orders/<id>`. The state
   * loader gives the home page; the router makes the order of the address.
   *
   * @param qsid
   *   the session; one that another service rendered, for a server after a restart
   */
  private final class Fixture(
    storage: Option[StateStorage[Future, String]] = None,
    val qsid: Qsid = Qsid.of("missing-state", UUID.randomUUID().toString)
  ) {
    val worker   = new Worker
    val reporter = new Recording
    val loads    = new AtomicInteger()
    private val order = "/orders/([0-9]+)".r
    private val config = SpoonbillServiceConfig[Future, String, Any](
      stateLoader = StateLoader.default("the home page").andThenLoaded(loads),
      router = Router[Future, String](
        PartialFunction.empty,
        { case path if order.matches(path.mkString) =>
            _ => Future.successful(s"order ${order.findFirstMatchIn(path.mkString).get.group(1)}")
        }
      ),
      document = state => Html(body(div(state))),
      reporter = reporter,
      sessionMode = SessionMode.Legacy(storage)
    )(worker)
    val service = new SessionsService(config, new PageService(config))
    private val bridge = Request(Request.Method.Get, PathAndQuery.fromString("/bridge/web-socket/session"), Nil, None, ())

    def render(path: String): String = {
      val rendered = service.initAppState(qsid, Request(Request.Method.Get, PathAndQuery.fromString(path), Nil, None, ()))
      worker.drain()
      await(rendered)
    }

    def attach(): Future[SessionStart[Future]] = {
      val start = service.createAppIfNeeded(qsid, bridge, Queue[Future, String]().stream)
      worker.drain()
      start
    }

    /** A first poll of the session, as the long-polling bridge makes it. */
    def poll(): Future[SessionStart[Future]] = {
      val start = service.createAppIfNeeded(
        qsid, bridge, Queue[Future, String]().stream, PollAdmissionMachine.Transport.Poll, Some(UUID.randomUUID())
      )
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

  extension (loader: StateLoader[Future, String]) {
    /** Counts the states that the loader makes. */
    private def andThenLoaded(loads: AtomicInteger): StateLoader[Future, String] =
      (device, request) => { loads.incrementAndGet(); loader(device, request) }
  }

  private def isReload(start: Future[SessionStart[Future]]): Boolean = start.value match {
    case Some(Success(SessionStart.Reload())) => true
    case _                                    => false
  }

  "A page rendered on a route whose stored state is gone" should "be told to reload at its first attach" in {
    val repository = new Repository
    val fixture    = new Fixture(Some(repository.storage))
    val before     = Metrics.MissingStateReloads.get
    fixture.render("/orders/42") shouldBe "order 42"
    // The row is deleted before the page connects: by another server, or by a
    // cleanup of the repository.
    repository.storage.remove(fixture.qsid.deviceId, fixture.qsid.sessionId)
    repository.rows shouldBe empty

    val start = fixture.attach()
    withClue(start.value)(isReload(start) shouldBe true)
    fixture.registered shouldBe false
    // The state loader ran once, for the render. No state was built for the
    // bridge request, which matches no route: it would be the home page.
    fixture.loads.get() shouldBe 1
    repository.rows shouldBe empty
    fixture.reporter.reloads shouldBe 1
    fixture.reporter.missingStates shouldBe 1
    Metrics.MissingStateReloads.get - before should be >= 1L
  }

  "A WebSocket page whose socket closed" should "reload at its reconnect when a repository holds its state" in {
    val repository = new Repository
    val fixture    = new Fixture(Some(repository.storage))
    fixture.render("/orders/42")
    fixture.attach().value match {
      case Some(Success(SessionStart.Attached(_, release))) =>
        await(release())
        fixture.worker.drain()
      case other => fail(s"The first attach got no view: $other")
    }
    // The retirement of the view deleted the row.
    fixture.registered shouldBe false
    repository.rows shouldBe empty

    isReload(fixture.attach()) shouldBe true
    fixture.reporter.reloads shouldBe 1
  }

  it should "go on from its state with the default storage" in {
    val fixture = new Fixture()
    fixture.render("/orders/42")
    fixture.attach().value match {
      case Some(Success(SessionStart.Attached(_, release))) =>
        await(release())
        fixture.worker.drain()
      case other => fail(s"The first attach got no view: $other")
    }
    fixture.registered shouldBe false

    fixture.attach().value match {
      case Some(Success(SessionStart.Attached(_, _))) => fixture.viewState shouldBe Some("order 42")
      case other                                      => fail(s"The reconnect got no view: $other")
    }
    fixture.reporter.reloads shouldBe 0
  }

  "Two attaches of a session without a stored state" should "both be told to reload, and store nothing" in {
    val repository = new Repository
    val fixture    = new Fixture(Some(repository.storage))
    val first      = fixture.service.createAppIfNeeded(fixture.qsid, Request(Request.Method.Get, PathAndQuery.Root, Nil, None, ()), Queue[Future, String]().stream)
    val second     = fixture.service.createAppIfNeeded(fixture.qsid, Request(Request.Method.Get, PathAndQuery.Root, Nil, None, ()), Queue[Future, String]().stream)
    fixture.worker.drain()
    isReload(first) shouldBe true
    isReload(second) shouldBe true
    repository.rows shouldBe empty
    fixture.registered shouldBe false
    fixture.loads.get() shouldBe 0
    fixture.reporter.reloads shouldBe 2
  }

  "An attach that finds its state" should "not count as a reload for a missing state" in {
    val fixture = new Fixture()
    fixture.render("/orders/7")
    fixture.attach().value match {
      case Some(Success(SessionStart.Attached(_, _))) => fixture.viewState shouldBe Some("order 7")
      case other                                      => fail(s"The attach got no view: $other")
    }
    fixture.reporter.reloads shouldBe 0
    fixture.reporter.missingStates shouldBe 0
  }

  "A reload of another cause" should "not count as a reload for a missing state" in {
    // A poll of a page that this server did not render: it has no fresh-page
    // record, and is told to reload before the storage is asked.
    val fixture = new Fixture()
    isReload(fixture.poll()) shouldBe true
    fixture.reporter.reloads shouldBe 1
    fixture.reporter.missingStates shouldBe 0
  }

  /** A page rendered by one server, and a server after a restart over the same repository. */
  private def restartedWith(stream: Option[Array[Byte]], down: Boolean = false): (Repository, Fixture) = {
    val repository = new Repository
    val rendered   = new Fixture(Some(repository.storage))
    rendered.render("/orders/42") shouldBe "order 42"
    stream.foreach(repository.replaceState)
    repository.down = down
    (repository, new Fixture(Some(repository.newStorage()), rendered.qsid))
  }

  "A page whose stored state cannot be read" should "be told to reload when it connects after a restart" in {
    // A release changed the serial version of the state's class: the row holds a stream that
    // the codec of this release answers with no state.
    val stream = MissingStateReloadSpec.streamOfAChangedClass()
    javaSerialization.deserializer[String].deserialize(stream) shouldBe None
    val (repository, restarted) = restartedWith(Some(stream))

    val start = restarted.attach()
    withClue(start.value)(isReload(start) shouldBe true)
    restarted.registered shouldBe false
    // No state was built for the bridge request.
    restarted.loads.get() shouldBe 0
    restarted.reporter.unreadable shouldBe 1
    restarted.reporter.missingStates shouldBe 0
    restarted.reporter.errors shouldBe empty
    // The row stays: one read does not delete from a storage that servers may share.
    repository.rows.values.toList.map(_.get(Id.TopLevel).map(_.toSeq)) shouldBe List(Some(stream.toSeq))
  }

  it should "be told to reload at its first poll" in {
    val spoiled = new SpoiledReads(new Repository().storage)
    val fixture = new Fixture(Some(spoiled))
    fixture.render("/orders/42")
    spoiled.spoiled = true

    val start = fixture.poll()
    withClue(start.value)(isReload(start) shouldBe true)
    fixture.registered shouldBe false
    fixture.loads.get() shouldBe 1
    fixture.reporter.unreadable shouldBe 1
    fixture.reporter.missingStates shouldBe 0
  }

  it should "be told to reload at an attach that waited for the one that read it" in {
    val (repository, restarted) = restartedWith(Some(MissingStateReloadSpec.streamOfAChangedClass()))
    // The first attach waits for its snapshot, so the second one waits in the
    // table of views for the outcome of the first.
    val loaded = Promise[Unit]()
    repository.gate = Some(loaded)
    def bridge = Request(Request.Method.Get, PathAndQuery.Root, Nil, None, ())
    val first  = restarted.service.createAppIfNeeded(restarted.qsid, bridge, Queue[Future, String]().stream)
    restarted.worker.drain()
    val second = restarted.service.createAppIfNeeded(restarted.qsid, bridge, Queue[Future, String]().stream)
    restarted.worker.drain()
    (first.value, second.value) shouldBe ((None, None))
    restarted.reporter.creates shouldBe 1

    loaded.success(())
    restarted.worker.drain()
    withClue(first.value)(isReload(first) shouldBe true)
    withClue(second.value)(isReload(second) shouldBe true)
    // One read for both.
    restarted.reporter.creates shouldBe 1
    restarted.registered shouldBe false
    restarted.loads.get() shouldBe 0
    restarted.reporter.unreadable shouldBe 2
    restarted.reporter.errors shouldBe empty
  }

  "A page whose stored state cannot be loaded" should "get the error of the storage, not a reload" in {
    // A storage that is down must not make a page drop its state.
    val (repository, restarted) = restartedWith(None, down = true)
    restarted.attach().value match {
      case Some(Failure(error: IOException)) => error.getMessage shouldBe "The repository is down"
      case other                             => fail(s"The attach did not fail with the storage's error: $other")
    }
    restarted.reporter.unreadable shouldBe 0
    repository.rows should have size 1
  }

  it should "get the error when the codec refuses the stream" in {
    // A stream that a class refuses when it is read back is no state of a
    // changed class: the codec throws, and the attach fails with it.
    val stream = MissingStateReloadSpec.streamThatIsRefused()
    an[InvalidObjectException] should be thrownBy javaSerialization.deserializer[String].deserialize(stream)
    val (_, restarted) = restartedWith(Some(stream))
    restarted.attach().value match {
      case Some(Failure(_: InvalidObjectException)) => succeed
      case other                                    => fail(s"The attach did not fail with the codec's error: $other")
    }
    restarted.reporter.unreadable shouldBe 0
  }
}

object MissingStateReloadSpec {
  /** A state of an earlier release of the application. */
  final case class EarlierState(text: String)

  /** A state that refuses its stream when it is read back, as a class with a check in `readResolve` does. */
  final case class RefusingState(text: String) {
    @throws[java.io.ObjectStreamException]
    private def readResolve(): AnyRef = throw new InvalidObjectException("The stream is refused")
  }

  /** A stream of an [[EarlierState]] with another serial version: of a class that changed since it was written. */
  def streamOfAChangedClass(): Array[Byte] = {
    val stream = javaSerialization.serializer[EarlierState].serialize(EarlierState("order 42"))
    // The descriptor of a class holds its name and then its serial version, in eight bytes.
    val name  = classOf[EarlierState].getName.getBytes(UTF_8).toSeq
    val start = stream.indexOfSlice(name)
    require(start >= 0, "The stream names no class EarlierState")
    val version = start + name.length
    stream(version) = (stream(version) ^ 1).toByte
    stream
  }

  def streamThatIsRefused(): Array[Byte] = javaSerialization.serializer[RefusingState].serialize(RefusingState("order 42"))
}
