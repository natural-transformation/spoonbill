package spoonbill.state.ownership.jdbc

import avocet.dsl.*
import avocet.dsl.html.{Html, body, p}
import java.util.UUID
import java.util.concurrent.{Executors, LinkedBlockingQueue, TimeUnit}
import java.util.concurrent.atomic.{AtomicInteger, AtomicLong, AtomicReference}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.concurrent.{Await, ExecutionContext, Future, Promise}
import scala.concurrent.duration.*
import scala.util.Using
import sessionconsumer.RemotePageHost
import spoonbill.{Context, Extension, Qsid}
import spoonbill.core.auth.BrowserPolicy
import spoonbill.core.security.Identifiers.ConnectionId
import spoonbill.core.security.Versions.ViewOwnershipEpoch
import spoonbill.data.Bytes
import spoonbill.effect.{Queue, Stream}
import spoonbill.server.*
import spoonbill.server.internal.BadRequestException
import spoonbill.snapshot.ViewSnapshotSession
import spoonbill.state.{javaSerialization, StateDeserializer, StateSerializer}
import spoonbill.state.ownership.StateRepository
import spoonbill.state.ownership.StorageProtocol.*
import spoonbill.web.{PathAndQuery, Request}

final class PostgresGuardedPageServiceSpec extends AnyFlatSpec with Matchers {
  private given ExecutionContext = ExecutionContext.global
  private def await[A](future: Future[A]): A = Await.result(future, 15.seconds)
  private val origin = "http://localhost"
  private val completion = AuthenticationCompletionConfig[Future](
    policy = BrowserPolicy.parse("test-binding", "test-session", Set(origin), false, 60L, None).toOption.get,
    deliver = (_, _) => Future.successful(None),
    logout = (_, _) => Future.unit
  )

  private final class Pair(use: Using.Manager, mode: Namespace, sourceId: Option[InstanceId] = None) {
    private val db = use(new StateDatabase())
    private val timer = use(Executors.newSingleThreadScheduledExecutor())
    private val limits = Limits(Millis(120000), Millis(60000), Millis(30000), Millis(60000),
      2, 2, 2, 192, 4, 4096, renewals = 40, releases = 16, namespace = mode)
    private val store = PostgresStateRepository.create(db.source, limits)
    private def client() = PostgresStateRepository.open(StateDatabase.source(db.schema), store)
    private def worker(): ExecutionContext = {
      val pool = Executors.newSingleThreadExecutor()
      use(new AutoCloseable {
        def close(): Unit = {
          pool.shutdown()
          if (!pool.awaitTermination(15, TimeUnit.SECONDS)) pool.shutdownNow()
        }
      })
      ExecutionContext.fromExecutor(pool)
    }
    private val projected = mode == Namespace.Projected
    private given StateSerializer[Int] =
      if (projected) _ => fail("Serialized a projected root") else javaSerialization.serializer[Int]
    private given StateDeserializer[Int] =
      if (projected) _ => fail("Decoded a marker") else javaSerialization.deserializer[Int]

    val snapshot = new AtomicReference(Option.empty[Int])
    private val epochs = new AtomicLong()
    final class Host(instance: Option[InstanceId] = None) extends SessionAccessControl[Future, Int] {
      @volatile var allowResume = true
      @volatile var denied = Option.empty[Int]
      @volatile var beforeResume: () => Future[Unit] = () => Future.unit
      @volatile var reconstruct = false
      @volatile var acknowledge: () => Future[Unit] = () => Future.unit
      val opens, resumes, closes, acknowledgements = new AtomicInteger()
      val initialized = new LinkedBlockingQueue[Int]()
      def authorizeHttp(request: Request.Head, state: Int): Future[Unit] = Future.unit
      private def guard(recovering: Boolean) = new SessionGuard[Future, Int] {
        private val epoch = ViewOwnershipEpoch.fromLong(epochs.incrementAndGet()).toOption.get
        override val ownershipEpoch = Option.when(!projected && (reconstruct || recovering))(epoch)
        val applicationStateInitialization =
          if (reconstruct) ApplicationStateInitialization.Reconstructed[Future](() => {
            acknowledgements.incrementAndGet()
            acknowledge()
          }) else ApplicationStateInitialization.Retained[Future]()
        override val viewSnapshots = Option.when(projected)(new ViewSnapshotSession[Future, Int] {
          def ownerEpoch = epoch
          def initialize(fresh: Int) = {
            initialized.add(fresh)
            Future.successful(snapshot.get().getOrElse(fresh))
          }
          def commit(candidate: Int) = { snapshot.set(Some(candidate)); Future.unit }
        })
        def connected(state: Int) = Future.successful(state)
        def authorize(state: Int) =
          if (denied.contains(state)) Future.failed(new SessionAccessDenied) else Future.unit
        def close() = { closes.incrementAndGet(); Future.unit }
      }
      def open(id: Qsid, request: Request.Head, connection: ConnectionId) = {
        opens.incrementAndGet()
        Future.successful(guard(recovering = false))
      }
      override def resume(id: Qsid, request: Request.Head, connection: ConnectionId) = {
        resumes.incrementAndGet()
        Option.when(allowResume)(beforeResume().map(_ => guard(recovering = true)))
      }

      private val views = new LinkedBlockingQueue[Context.BaseAccess[Future, Int, Unit]]()
      private val config = SpoonbillServiceConfig[Future, Int, Unit](
        stateLoader = (_, head) => Future.successful(head.param("start").fold(7)(_.toInt)),
        sessionMode = SessionMode.CustomGuard(this, Some(completion)),
        document = state => Html(body(p(s"count $state"))),
        extensions = List(Extension.pure[Future, Int, Unit]("view") { view =>
          views.add(view)
          Extension.Handlers[Future, Int, Unit]()
        })
      )

      // Transport cleanup only initiates release. Wait for the database
      // receipt before letting another host observe the retained revision.
      private val releases = new LinkedBlockingQueue[Result]()
      private val backend = client()
      private val release = new StateRepository[[A] =>> A] {
        export backend.{admit, cancel, expiredCandidates, limits, read, resolve}
        override def storeId = backend.storeId
        def commit(id: OperationId): Result = {
          val result = backend.commit(id)
          releases.add(result)
          result
        }
      }
      private val application = new RemotePageHost(client, worker, release)
      private val host = application.open(config, timer, instance)
      use(new AutoCloseable { def close(): Unit = stop() })
      await(host.started)
      host.isReady shouldBe true
      val service = host.service
      def stop(): Unit = {
        host.close()
        await(host.termination)
      }

      def released(): Unit = {
        releases.poll(15, TimeUnit.SECONDS) shouldBe Result.Released
        await(Future(())(application.releaseWorker))
      }

      def attach(start: Int = 7, from: String = origin): Future[WebSocketResponse[Future]] = {
        val path = PathAndQuery.fromString(s"/bridge/web-socket/$session?__spoonbill_render=$render")
          .withParam("__spoonbill_location", s"/?start=$start")
        val request = Request(Request.Method.Get, path, Seq("Origin" -> from), None, Queue[Future, Bytes]().stream, cookie)
        service.ws(WebSocketRequest(request, Seq("json")))
      }
      def withSocket(expected: Int, reset: Boolean, start: Int)(check: Context.BaseAccess[Future, Int, Unit] => Unit): Unit = {
        val response = await(attach(start))
        try {
          response shouldBe a[WebSocketResponse.Duplex[?]]
          val view = Option(views.poll()).getOrElse(fail("No guarded application"))
          await(view.state) shouldBe expected
          if (reset) {
            val frame = Iterator.fill(6)(await(response.output.pull()).get.asUtf8String).find(_.startsWith("[19,")).get
            frame should include(render)
            frame should include(s"count $expected")
          }
          check(view)
        } finally await(response.release())
      }
      def live(expected: Int, reset: Boolean, start: Int = 7)(check: Context.BaseAccess[Future, Int, Unit] => Unit): Unit = {
        withSocket(expected, reset, start)(check)
        released()
      }
      def reload(response: WebSocketResponse[Future]): Unit = {
        try {
          response shouldBe a[WebSocketResponse.SendThenClose[?]]
          await(response.output.pull()).get.asUtf8String shouldBe "[1]"
          await(response.output.pull()) shouldBe None
        } finally await(response.release())
      }
    }

    val source = new Host(sourceId)
    val peer = new Host()
    private val page = await(source.service.http(Request(Request.Method.Get, PathAndQuery.Root, Nil, None, Stream.empty)))
    private val cookie = page.header("Set-Cookie").map(_.takeWhile(_ != ';'))
    private val html = await(page.body.fold(Bytes.empty)(_ ++ _)).asUtf8String
    html should include("count 7")
    private val session = "sid:'([^']+)'".r.findFirstMatchIn(html).get.group(1)
    private val render = "render:'([^']+)'".r.findFirstMatchIn(html).get.group(1)

    def register(instance: InstanceId): Result = {
      val repo = client()
      val id = repo.admit(Command.Register(instance)).fold(reason => fail(reason.toString), identity)
      repo.commit(id)
    }

    def checkMarker(): Unit = Using.resource(db.source.getConnection) { connection =>
      Using.resource(connection.prepareStatement("SELECT payload FROM spoonbill_state_node WHERE store_id = ?")) { query =>
        query.setObject(1, store.value)
        Using.resource(query.executeQuery()) { rows =>
          rows.next() shouldBe true
          rows.getBytes(1) shouldBe empty
          rows.next() shouldBe false
        }
      }
    }
  }

  private def withPair(mode: Namespace)(check: Pair => Unit): Unit =
    Using.Manager(use => check(new Pair(use, mode))).get

  "Guarded PostgreSQL pages" should "require independent authority to resume a peer's committed root" in
    withPair(Namespace.Guarded) { pair =>
      import pair.*
      intercept[BadRequestException](await(peer.attach(from = "http://elsewhere")))
      peer.opens.get() shouldBe 0
      peer.live(7, reset = false) { view =>
        source.reload(await(source.attach()))
        source.opens.get() shouldBe 0
        source.resumes.get() shouldBe 0
        await(view.transitionForce(_ + 4))
      }
      source.allowResume = false
      source.reload(await(source.attach()))
      source.allowResume = true
      source.denied = Some(11)
      intercept[SessionAccessDenied](await(source.attach()))
      source.released()
      source.denied = None
      source.live(11, reset = true)(_ => ())
      source.resumes.get() shouldBe 3
      source.opens.get() shouldBe 0
      peer.opens.get() shouldBe 1
    }

  it should "reserve the guarded host's configured instance id in PostgreSQL" in {
    Using.Manager { use =>
      val instance = InstanceId(UUID.randomUUID())
      val pair = new Pair(use, Namespace.Guarded, Some(instance))
      pair.register(instance) shouldBe Result.Rejected(Rejection.AlreadyActive)
    }.get
  }

  for (mode <- List(Namespace.Guarded, Namespace.Projected)) {
    it should s"let a peer recover a live $mode edit and reuse the instance id at shutdown" in {
      Using.Manager { use =>
        val instance = InstanceId(UUID.randomUUID())
        val pair = new Pair(use, mode, Some(instance))
        import pair.*
        source.reconstruct = mode == Namespace.Guarded
        source.withSocket(13, reset = true, start = 13) { view =>
          await(view.transitionForce(_ + 2))
          // Keep the socket unreleased and the database clock at zero.
          // Neither a transport release nor lease expiry can help the peer.
          source.stop()
          peer.live(15, reset = true, start = 27)(_ => ())
          peer.resumes.get() shouldBe 1
          if (mode == Namespace.Projected) checkMarker()
          val restarted = new Host(Some(instance))
          restarted.live(15, reset = true, start = 31)(_ => ())
        }
      }.get
    }
  }

  it should "reject a delayed resume when a peer acquired and retired the same generation again" in
    withPair(Namespace.Guarded) { pair =>
      import pair.*
      peer.live(7, reset = false)(_ => ())
      val waiting = Promise[Unit]()
      val proceed = Promise[Unit]()
      source.beforeResume = () => { waiting.success(()); proceed.future }
      val delayed = source.attach()
      try {
        await(waiting.future)
        peer.live(7, reset = true)(view => await(view.transitionForce(_ + 1)))
      } finally proceed.trySuccess(())
      source.reload(await(delayed))
      source.closes.get() shouldBe 1
      source.beforeResume = () => Future.unit
      source.live(8, reset = true)(_ => ())
    }

  it should "retain a confirmed reconstruction and discard the whole generation after failed acknowledgement" in
    withPair(Namespace.Guarded) { pair =>
      import pair.*
      peer.reconstruct = true
      peer.live(19, reset = true, start = 19)(_ => ())
      source.live(19, reset = true, start = 99)(_ => ())
      val refused = new IllegalStateException("guard refused reconstruction")
      peer.acknowledge = () => Future.failed(refused)
      intercept[IllegalStateException](await(peer.attach(start = 21))) should be theSameInstanceAs refused
      peer.released()
      peer.acknowledgements.get() shouldBe 2
      source.reload(await(source.attach()))
      source.resumes.get() shouldBe 1
    }

  it should "restore the provider projection on a peer and keep only a marker in PostgreSQL" in
    withPair(Namespace.Projected) { pair =>
      import pair.*
      checkMarker()
      peer.live(13, reset = true, start = 13) { view =>
        await(view.transitionForce(_ + 2))
        snapshot.get() shouldBe Some(15)
        checkMarker()
      }
      source.live(15, reset = true, start = 27)(_ => ())
      source.initialized.poll() shouldBe 27
      source.resumes.get() shouldBe 1
      checkMarker()
    }
}
