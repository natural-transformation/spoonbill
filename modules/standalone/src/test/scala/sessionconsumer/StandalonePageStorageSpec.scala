package sessionconsumer

import avocet.dsl.*
import avocet.dsl.html.{Html, body, p}
import java.net.{BindException, InetSocketAddress, ServerSocket, SocketAddress, URI}
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.util.concurrent.ScheduledThreadPoolExecutor
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.concurrent.{Await, ExecutionContext, Future, Promise}
import scala.concurrent.duration.*
import scala.util.Using
import spoonbill.server.{ManagedSpoonbillService, PageStorage, SpoonbillServiceConfig}
import spoonbill.standalone.{buildServer, SpoonbillApp}
import spoonbill.state.javaSerialization.*
import spoonbill.state.ownership.StorageProtocol.{Limits, Millis}

final class StandalonePageStorageSpec extends AnyFlatSpec with Matchers {
  private given ExecutionContext = ExecutionContext.global
  private val local = new InetSocketAddress("127.0.0.1", 0)
  private def await[A](future: Future[A]): A = Await.result(future, 8.seconds)
  private val application = SpoonbillServiceConfig[Future, Int, Unit](
    stateLoader = (_, _) => Future.successful(7),
    document = state => Html(body(p(s"count $state")))
  )

  "An application outside Spoonbill" should "reuse its only registration slot for two listeners after a failed bind" in {
    val limits = Limits(Millis(120000), Millis(30000), Millis(1000), Millis(5000), 1, 4, 4, 32, 8, 65536)
    val storage = PageStorage.inMemory[Future, Int](limits, Millis(60000), sweepLimit = 4)
    val timer = new ScheduledThreadPoolExecutor(1)
    timer.setRemoveOnCancelPolicy(true)
    try {
      Using.resource(new ServerSocket()) { occupied =>
        occupied.bind(local)
        val opened = Promise[ManagedSpoonbillService[Future]]()
        val app = new SpoonbillApp[Future, Array[Byte], Int, Unit](occupied.getLocalSocketAddress) {
          val config = Future.successful(application)
          override protected def openPages(cfg: SpoonbillServiceConfig[Future, Int, Unit]) = {
            val handle = storage.open(cfg, timer)
            opened.success(handle)
            Some(handle)
          }
        }
        try {
          intercept[BindException](await(app.runServer()))
          await(opened.future).termination.isCompleted shouldBe true
        } finally {
          app.channelGroup.shutdownNow()
          app.executionContext.shutdown()
        }
      }

      Using.resource(storage.open(application, timer)) { pages =>
        await(pages.started)
        def listen(check: SocketAddress => Unit): Unit = {
          val listener = await(buildServer[Future, Array[Byte]](pages.service, local, gracefulShutdown = false))
          try check(listener.localAddress)
          finally {
            await(listener.stopServingRequests())
            await(listener.awaitShutdown())
          }
        }
        Using.resource(HttpClient.newHttpClient()) { client =>
          def render(address: SocketAddress): Unit = {
            val port = address.asInstanceOf[InetSocketAddress].getPort
            val request = HttpRequest.newBuilder(URI.create(s"http://127.0.0.1:$port/"))
              .timeout(java.time.Duration.ofSeconds(5)).build()
            val html = client.send(request, HttpResponse.BodyHandlers.ofString()).body()
            html should include("count 7")
            html should include(",render:'")
          }
          listen { remaining =>
            listen(render)
            pages.isReady shouldBe true
            render(remaining)
          }
        }
        pages.termination.isCompleted shouldBe false
      }
      timer.isShutdown shouldBe false
      timer.getQueue.isEmpty shouldBe true
    } finally timer.shutdownNow()
  }
}
