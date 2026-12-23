package spoonbill.zio.http

import ZioHttpKeepAliveFixture.{AppTask, ec, effect, runtime, silentReporter, withServer}
import avocet.dsl.*
import avocet.dsl.html.*
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.concurrent.Promise
import spoonbill.Extension
import spoonbill.server.{ManagedSpoonbillService, SpoonbillServiceConfig}
import spoonbill.server.internal.services.ManagedPageService
import spoonbill.state.javaSerialization.*
import spoonbill.state.ownership.{InMemoryLease, InMemoryStateRepository}
import spoonbill.state.ownership.StorageProtocol.{Limits, Millis}
import zio.{Duration, Exit, NonEmptyChunk, Scope, Task, Unsafe, ZIO}
import zio.http.*

private[http] final class ManagedPageFixture {
  val registrations = new AtomicInteger()
  val cancellations = new AtomicInteger()
  val attached = Promise[Unit]()
  val destroyed = Promise[Int]()
  private val store = InMemoryStateRepository(
    Limits(Millis(60000), Millis(30000), Millis(1000), Millis(5000), 1, 4, 4, 32, 8, 65536)
  )
  private val timer = new InMemoryLease.Timer {
    def every(period: Millis)(tick: () => Unit): () => Unit = {
      registrations.incrementAndGet()
      () => { cancellations.incrementAndGet(); () }
    }
  }
  val config = SpoonbillServiceConfig[AppTask, Int, Unit](
    stateLoader = (_, _) => ZIO.succeed(7),
    document = n => Html(body(p(s"count $n"))),
    reporter = silentReporter,
    webSocketProtocolsEnabled = false,
    extensions = List(Extension[AppTask, Int, Unit]("observe") { _ =>
      ZIO.succeed {
        attached.trySuccess(())
        Extension.Handlers[AppTask, Int, Unit](
          onDestroy = state => ZIO.succeed(destroyed.trySuccess(state)).unit
        )
      }
    })
  )
  def open(actual: SpoonbillServiceConfig[AppTask, Int, Unit]): ManagedPageService[AppTask] =
    ManagedPageService.open(actual, store, InMemoryLease.Settings(Millis(5000), 4), timer)
}

final class ZioHttpPageHostSpec extends AnyFlatSpec with Matchers {
  private val cookie = "Cookie" -> "deviceId=zio-host"

  private def get(port: Int, path: String): Task[RawHttpConnection.RawResponse] =
    ZIO.scoped(RawHttpConnection.open(port).flatMap(_.exchange("GET", path, Seq(cookie))))

  private def socket(port: Int, path: String): ZIO[Client & Scope, Throwable, Task[Unit]] =
    for {
      first <- zio.Promise.make[Throwable, (String, WebSocketChannel)]
      client = Handler.webSocket { channel =>
        channel.receiveAll {
          case ChannelEvent.Read(WebSocketFrame.Binary(bytes)) =>
            first.succeed((new String(bytes.toArray, StandardCharsets.UTF_8), channel)).unit
          case _ => ZIO.unit
        }
      }
      headers = Headers(Header.Cookie(NonEmptyChunk(Cookie.Request("deviceId", "zio-host"))))
      _ <- client.connect(s"ws://127.0.0.1:$port$path", headers).tapError(first.fail(_)).forkScoped
      frame <- first.await
      _ <- ZIO.attempt(frame._1 shouldBe "@0")
    } yield frame._2.awaitShutdown.unit

  for ((ws, loss) <- Seq((false, false), (true, false), (true, true))) {
    val stop = if (loss) "lease loss" else "scope exit"
    "A managed ZIO HTTP application" should s"share pages across listeners and retire a live view on $stop (ws=$ws)" in {
      val fixture = new ManagedPageFixture
      val lost = Promise[Unit]()
      val failure = new IllegalStateException("Lease lost")
      val acquire = new ZioHttpSpoonbill[Any].managedService(fixture.config) { config =>
        val pages = fixture.open(config)
        if (!loss) pages
        else new ManagedSpoonbillService[AppTask] {
          export pages.{service, started, isReady}
          def termination = lost.future
          def close(): Unit = { pages.close(); lost.trySuccess(()) }
        }
      }
      val program = ZIO.scoped {
        for {
          owner <- ZIO.acquireRelease(Scope.make)(_.close(Exit.unit))
          handle <- owner.extend[Any](acquire)
          routes = handle.routes
          port <- Server.install(routes)
          // The rendering listener and its request scope both end before attachment.
          page <- withServer(ZIO.succeed(routes))(other => get(other, "/"))
          _ <- ZIO.attempt {
            page.status shouldBe 200
            page.text should include("count 7")
            fixture.registrations.get() shouldBe 1
            fixture.cancellations.get() shouldBe 0
          }
          field = (name: String) => (name + ":'([^']+)'").r.findFirstMatchIn(page.text)
            .getOrElse(fail(s"Missing $name in rendered page")).group(1)
          session = field("sid")
          cursor = s"page=${UUID.randomUUID()}&seen=0&__spoonbill_render=${field("render")}"
          closed <- if (ws) socket(port, s"/bridge/web-socket/$session?$cursor&resume=1")
                    else get(port, s"/bridge/long-polling/$session/subscribe?$cursor").map { poll =>
                      poll.status shouldBe 200
                      poll.header("spoonbill-frame") shouldBe Some("1")
                      ZIO.unit
                    }
          _ <- ZIO.fromFuture(_ => fixture.attached.future)
          _ <- ZIO.attempt(fixture.destroyed.isCompleted shouldBe false)
          // On lease loss the scope and the underlying service remain live.
          // The adapter must abort the socket and refuse new work itself.
          _ <- if (loss) ZIO.succeed(lost.failure(failure)) else owner.close(Exit.unit)
          result <- handle.awaitTermination.either
          ready <- handle.isReady
          _ <- closed
          stale <- get(port, "/")
          // A missing view could still send a reload independently of the closed store.
          upgrade <- RawHttpConnection.open(port).flatMap(_.exchange("GET", "/bridge/web-socket/missing-view", Seq(
            cookie, "Connection" -> "Upgrade", "Upgrade" -> "websocket",
            "Sec-WebSocket-Version" -> "13", "Sec-WebSocket-Key" -> "dGhlIHNhbXBsZSBub25jZQ=="
          )))
          _ <- owner.close(Exit.unit)
          state <- ZIO.fromFuture(_ => fixture.destroyed.future)
        } yield {
          result shouldBe (if (loss) Left(failure) else Right(()))
          ready shouldBe false
          state shouldBe 7
          stale.status shouldBe 503
          upgrade.status shouldBe 503
        }
      }.provide(Client.default, Server.defaultWith(_.binding("127.0.0.1", 0)))
      val bounded = program.timeoutFail(new RuntimeException("Page host did not finish"))(Duration.fromSeconds(25))
      Unsafe.unsafe(implicit unsafe => runtime.unsafe.run(bounded).getOrThrowFiberFailure())
      fixture.registrations.get() shouldBe 1
      fixture.cancellations.get() shouldBe 1
    }
  }
}
