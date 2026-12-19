package spoonbill.state.ownership.jdbc

import avocet.Id
import avocet.dsl.*
import avocet.dsl.html.*
import java.util.concurrent.{Executors, TimeUnit}
import java.util.concurrent.atomic.AtomicBoolean
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.concurrent.{Await, ExecutionContext, Future, Promise}
import scala.concurrent.duration.*
import scala.util.Using
import spoonbill.{Context, Extension}
import spoonbill.data.Bytes
import spoonbill.effect.{Queue, Stream}
import spoonbill.server.{SpoonbillService, SpoonbillServiceConfig, WebSocketRequest, WebSocketResponse}
import spoonbill.server.internal.services.ManagedPageService
import spoonbill.state.javaSerialization.*
import spoonbill.state.ownership.{InMemoryLease, RemoteLease, RemoteOwnership, RemotePageStore, RemoteRender, StateRepository}
import spoonbill.state.ownership.StorageProtocol.*
import spoonbill.web.{PathAndQuery, Request}

final class PostgresRemotePageServiceSpec extends AnyFlatSpec with Matchers {
  private def await[A](future: Future[A]): A = Await.result(future, 15.seconds)

  for (stop <- List("shutdown", "invalid clock")) {
    "An unguarded page" should s"resume only on its PostgreSQL owner and lose replay on $stop" in {
      Using.Manager { use =>
        val db = use(new StateDatabase())
        val limits = Limits(Millis(120000), Millis(60000), Millis(30000), Millis(60000), 2, 2, 2, 64, 4, 4096)
        val store = PostgresStateRepository.create(db.source, limits)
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

        val settings = RemotePageStore.Settings(
          RemoteLease.Settings(Millis(5000), Millis(5000)),
          RemoteRender.Settings(2, Millis(30000), 2),
          RemoteOwnership.Settings(2, 1, Millis(30000), Millis(30000))
        )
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
          val workers = RemotePageStore.Workers(worker(), worker(), worker(), worker(), worker())
          use(ManagedPageService.openRemote(config, clients, workers, settings, timer))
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
