package spoonbill.state.ownership.jdbc

import avocet.Id
import java.util.UUID
import java.util.concurrent.{Executors, TimeUnit}
import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger, AtomicLong}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.concurrent.{Await, ExecutionContext, Future, Promise}
import scala.concurrent.duration.*
import scala.util.Using
import spoonbill.{Context, Extension, Qsid}
import spoonbill.data.Bytes
import spoonbill.effect.{Queue, Reporter, Stream}
import spoonbill.server.{PageStorage, SpoonbillService, SpoonbillServiceConfig, WebSocketRequest, WebSocketResponse}
import spoonbill.server.internal.services.ManagedPageService
import spoonbill.state.javaSerialization.*
import spoonbill.state.ownership.{InMemoryLease, PageStore, RemotePageStore, RemoteStorage, StateRepository}
import spoonbill.state.ownership.StorageProtocol.*
import spoonbill.web.{PathAndQuery, Request}

final class PostgresRemotePageServiceSpec extends AnyFlatSpec with Matchers {
  private def await[A](future: Future[A]): A = Await.result(future, 15.seconds)

  private val limits = Limits(Millis(120000), Millis(60000), Millis(30000), Millis(60000),
    2, 2, 2, 64, 4, 4096, renewals = 40, releases = 8)
  private val settings = RemoteStorage.Settings(
    RemoteStorage.LeaseSettings(Millis(5000), Millis(5000)),
    RemoteStorage.RenderSettings(2, Millis(30000), 2),
    RemoteStorage.OwnershipSettings(2, 1, Millis(30000), Millis(30000))
  )

  private final class Fixture(use: Using.Manager) {
    val db = use(new StateDatabase())
    private val store = PostgresStateRepository.create(db.source, limits)
    def open() = PostgresStateRepository.open(StateDatabase.source(db.schema), store)
    def worker(): ExecutionContext = {
      val executor = Executors.newSingleThreadExecutor()
      use(new AutoCloseable {
        def close(): Unit = {
          executor.shutdown()
          if (!executor.awaitTermination(15, TimeUnit.SECONDS)) executor.shutdownNow()
        }
      })
      ExecutionContext.fromExecutor(executor)
    }
    def workers() = RemoteStorage.Workers(worker(), worker(), worker(), worker(), worker())
  }

  "Remote service construction" should "reject mixed store identities and an unguarded host on a guarded store" in {
    Using.Manager { use =>
      val fixture = new Fixture(use)
      val db = fixture.db
      def provision(mode: Namespace) = PostgresStateRepository.open(db.source,
        PostgresStateRepository.create(db.source, limits.copy(namespace = mode)))
      val other = provision(Namespace.Unguarded)
      val store = fixture.open()
      val pages = store.client[Future](fixture.worker(), ExecutionContext.global)
      intercept[IllegalArgumentException] {
        RemotePageStore.Clients[Future](other, other, other, other, other, pages)
      }
      val timer = new InMemoryLease.Timer {
        def every(period: Millis)(run: () => Unit): () => Unit = fail("registration started")
      }
      for (mode <- List(Namespace.Guarded, Namespace.Projected)) {
        val guarded = provision(mode)
        val clients = RemotePageStore.Clients[Future](guarded, guarded, guarded, guarded, guarded,
          guarded.client[Future](fixture.worker(), ExecutionContext.global))
        val unidentified = new StateRepository[[A] =>> A] {
          export guarded.{admit, cancel, commit, expiredCandidates, limits, read, resolve}
        }
        intercept[IllegalArgumentException](clients.copy(cleanup = unidentified))
        intercept[IllegalArgumentException] {
          RemotePageStore.open(clients, fixture.workers(), settings, timer, Reporter.PrintReporter)(identity)
        }
      }
    }.get
  }

  it should "refuse a duplicate instance until the first service stops and leave the host timer running" in {
    Using.Manager { use =>
      val fixture = new Fixture(use)
      import fixture.{open, worker, workers}
      val timer = use(Executors.newSingleThreadScheduledExecutor())
      val instance = InstanceId(UUID.randomUUID())
      val reported = Promise[Throwable]()
      val reports = new Reporter {
        export Reporter.PrintReporter.{debug, info, warning}
        def error(message: String): Unit = error(message, new IllegalStateException(message))
        def error(message: String, cause: Throwable): Unit = { reported.trySuccess(cause); () }
      }
      val config = SpoonbillServiceConfig[Future, Int, Unit](
        stateLoader = (_, _) => Future.successful(7), reporter = reports)(ExecutionContext.global)
      def start() = {
        val clients = RemoteStorage.Clients[Future](open(), open(), open(), open(), open(),
          open().client[Future](worker(), ExecutionContext.global))
        val storage = PageStorage.remote[Future, Int](clients, workers(), settings, instance = Some(instance))
        val host = storage.open(config, timer)
        use(new AutoCloseable {
          def close(): Unit = {
            host.close()
            Await.ready(host.termination, 15.seconds)
          }
        })
        host
      }

      val first = start()
      await(first.started)
      val duplicate = start()
      val refusal = intercept[StateRepository.Rejected](await(duplicate.started))
      refusal.reason shouldBe Rejection.AlreadyActive
      await(duplicate.termination.failed) should be theSameInstanceAs refusal
      await(reported.future) should be theSameInstanceAs refusal
      duplicate.isReady shouldBe false
      first.isReady shouldBe true
      first.close()
      await(first.termination)
      first.isReady shouldBe false
      val replacement = start()
      await(replacement.started)
      replacement.isReady shouldBe true
      replacement.close()
      await(replacement.termination)
      timer.isShutdown shouldBe false
    }.get
  }

  "A full ordinary receipt window" should "leave both hosts renewing and allow a peer to release a view" in {
    Using.Manager { use =>
      val fixture = new Fixture(use)
      import fixture.{db, open, worker, workers}
      val now = new AtomicLong()
      val setup = new PageStore.Setup[Future] {
        def begin(cancel: () => Future[Unit]): Boolean = true
        def lost(): Unit = fail("unexpected owner loss")
      }

      final class Host extends InMemoryLease.Timer {
        private var tick: () => Unit = () => fail("missing lease timer")
        def every(period: Millis)(run: () => Unit): () => Unit = {
          tick = run
          () => tick = () => ()
        }

        private def counted(repo: PostgresStateRepository, expected: Result, successes: AtomicInteger) =
          new StateRepository[[A] =>> A] {
            export repo.{admit, cancel, expiredCandidates, limits, read, resolve}
            def commit(id: OperationId): Result = {
              val result = repo.commit(id)
              if (result == expected) successes.incrementAndGet()
              result
            }
          }

        private val renewed = new AtomicInteger()
        val released = new AtomicInteger()
        val pools = workers()
        private val clients = RemotePageStore.Clients[Future](
          counted(open(), Result.Renewed, renewed), open(), open(), open(),
          counted(open(), Result.Released, released), open().client[Future](worker(), ExecutionContext.global))
        val pages = use(RemotePageStore.open(clients, pools, settings, this, Reporter.PrintReporter,
          nanoTime = () => now.get())(identity))
        await(pages.registration)

        def renew(step: Int): Unit = {
          tick()
          await(Future(())(pools.control))
          await(Future(())(pools.cleanup))
          renewed.get() shouldBe step
        }
        def render(name: String) = await(pages.renderLoaded(Qsid.of("device", name).viewKey, Millis(30000))(
          Future.successful(7))((ref, _) => Future.successful(ref)))
      }

      val front = new Host
      val peer = new Host
      final class Scope(name: String) {
        val page = front.render(name).toOption.get
        private val attached = Promise[PageStore.View[Future]]()
        private val exit = Promise[Unit]()
        private val result = peer.pages.attach(page, setup) { view => attached.success(view); exit.future }
        val view = await(attached.future)
        def finish(): Unit = {
          exit.success(())
          await(result) shouldBe Right(())
          await(Future(())(peer.pools.release))
        }
      }

      val idle = new Scope("idle")
      val active = new Scope("active")
      // Two registrations and two reserve/publish/claim sequences used
      // eight of the sixteen ordinary slots. Refusals at commit use the rest.
      def conflict() = await(front.pages.attach(active.page, setup)(_ => fail("competing claim succeeded")))
      for (_ <- 1 to (limits.ordinary - 8)) conflict() shouldBe Left(Rejection.AlreadyOwned)
      conflict() shouldBe Left(Rejection.Capacity)
      front.render("later") shouldBe Left(Rejection.Capacity)
      val manager = active.view.attachedManager
      intercept[StateRepository.Rejected](await(manager.write(Id.TopLevel, 8))).reason shouldBe Rejection.Capacity
      await(manager.read[Int](Id.TopLevel)) shouldBe Some(7)
      idle.finish()
      peer.released.get() shouldBe 1

      for (step <- 1 to 18) {
        val millis = step * settings.lease.period.value
        db.at(millis)
        now.set(millis.millis.toNanos)
        front.renew(step)
        peer.renew(step)
      }
      // At 90 s the initial receipts have expired, but 36 renewals
      // remain. Counting those against ordinary capacity would block both.
      await(active.view.live) shouldBe true
      await(manager.write(Id.TopLevel, 8))
      await(manager.read[Int](Id.TopLevel)) shouldBe Some(8)
      front.render("later").isRight shouldBe true
      active.finish()
      peer.released.get() shouldBe 2
    }.get
  }

  for (stop <- List("shutdown", "invalid clock")) {
    "An unguarded page" should s"resume only on its PostgreSQL owner and lose replay on $stop" in {
      Using.Manager { use =>
        import avocet.dsl.*
        import avocet.dsl.html.{a as _, *}
        val fixture = new Fixture(use)
        import fixture.{db, open, worker, workers}
        val timer = new InMemoryLease.Timer {
          def every(period: Millis)(tick: () => Unit): () => Unit = () => ()
        }
        // A stalled reply executor must not extend access to the cached frame.
        val paused = new AtomicBoolean()
        val resume = Promise[Unit]()
        val replies = ExecutionContext.fromExecutor { task =>
          if (paused.get()) resume.future.foreach(_ => task.run())(ExecutionContext.global)
          else ExecutionContext.global.execute(task)
        }
        val claimed = Promise[Owner]()
        val access = Promise[Context.BaseAccess[Future, Int, Unit]]()
        val destroyed = Promise[Unit]()
        def host(renderer: Boolean) = {
          val config = SpoonbillServiceConfig[Future, Int, Unit](
            stateLoader = (_, _) => if (renderer) Future.successful(7) else fail("Receiver ran the loader"),
            document = state => Html(body(p(s"count $state"))),
            extensions = List(Extension.pure[Future, Int, Unit]("view") { view =>
              access.success(view)
              Extension.Handlers[Future, Int, Unit](onDestroy = _ => { destroyed.success(()); Future.unit })
            })
          )(ExecutionContext.global)
          // Observe the verified token for a separate, uncached read of the edited root.
          val backend = open()
          val acquiring = new StateRepository[[A] =>> A] {
            export backend.{admit, cancel, commit, expiredCandidates, limits, resolve}
            def read(owner: Owner, revision: Option[Long]): ReadResult = {
              val result = backend.read(owner, revision)
              claimed.trySuccess(owner)
              result
            }
          }
          val pages = open().client[Future](worker(), replies)
          val clients = RemotePageStore.Clients[Future](open(), open(), open(), acquiring, open(), pages)
          use(ManagedPageService.openRemote(config, clients, workers(), settings, timer))
        }

        val source = host(renderer = true)
        val target = host(renderer = false)
        val renderer = await(source.registration)
        val receiver = await(target.registration)
        receiver should not be renderer
        val page = await(source.service.http(Request(Request.Method.Get, PathAndQuery.Root, Nil, None, Stream.empty)))
        val cookie = page.header("Set-Cookie").map(_.takeWhile(_ != ';'))
        val html = await(page.body.fold(Bytes.empty)(_ ++ _)).asUtf8String
        html should include("count 7")
        val session = "sid:'([^']+)'".r.findFirstMatchIn(html).get.group(1)
        val render = "render:'([^']+)'".r.findFirstMatchIn(html).get.group(1)
        val browser = "34b15d4d-a152-44b2-a0db-be6b4b1f0042"
        def socket[A](service: SpoonbillService[Future], attempt: Int)(check: WebSocketResponse[Future] => A): A = {
          val query = s"page=$browser&seen=0&resume=$attempt&__spoonbill_render=$render"
          val path = PathAndQuery.fromString(s"/bridge/web-socket/$session?$query")
          val input = Queue[Future, Bytes]()
          val request = Request(Request.Method.Get, path, Nil, None, input.stream, cookie)
          val response = await(service.ws(WebSocketRequest(request, Seq("json"))))
          try check(response)
          finally await(response.release())
        }
        def pull(response: WebSocketResponse[Future]): String = await(response.output.pull()).get.asUtf8String
        def reload(response: WebSocketResponse[Future]): Unit = {
          response shouldBe a[WebSocketResponse.SendThenClose[?]]
          pull(response) shouldBe "[1]"
          await(response.output.pull()) shouldBe None
        }

        val frame = socket(target.service, 1) { live =>
          pull(live) shouldBe "@0"
          pull(live)
        }
        val owner = await(claimed.future)
        owner.lease shouldBe receiver
        socket(source.service, 1)(reload)
        socket(source.service, 2)(reload)
        val view = await(access.future)
        await(view.state) shouldBe 7
        await(view.transitionForce(_ + 1))
        open().read(owner, None) shouldBe ReadResult.Snapshot(2, Map(Id.TopLevel -> serializer[Int].serialize(8).toVector))
        destroyed.isCompleted shouldBe false

        socket(target.service, 2) { resumed =>
          pull(resumed) shouldBe "@0"
          pull(resumed) shouldBe frame
          if (stop == "shutdown") {
            target.close()
            await(target.termination)
            await(resumed.output.pull()) shouldBe None
          } else {
            paused.set(true)
            db.at(-1)
            val read = view.state
            try {
              val failure = intercept[PostgresStateRepository.Failure](await(target.termination))
              failure.invalidatesLease shouldBe true
              read.isCompleted shouldBe false
              await(resumed.output.pull()) shouldBe None
            } finally resume.trySuccess(())
            await(read.failed) shouldBe a[PostgresStateRepository.Failure]
          }
        }
        await(destroyed.future)
        socket(target.service, 3)(reload)
        db.at(limits.leaseFor.value)
        open().read(owner, None) shouldBe ReadResult.Lost
      }.get
    }
  }
}
