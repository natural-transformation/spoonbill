package spoonbill.zio.http

import ZioHttpKeepAliveFixture.{AppTask, effect, runtime}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.concurrent.duration.*
import spoonbill.data.Bytes
import spoonbill.effect.Stream
import spoonbill.server.{HttpRequest, HttpResponse, SpoonbillService, WebSocketRequest, WebSocketResponse}
import zio.{Duration, Promise, Ref, Task, Unsafe, ZIO}
import zio.http.{Header, Path, Request, Response, Status, TestWebSocket, URL}

final class ZioHttpUpgradeShutdownSpec extends AnyFlatSpec with Matchers {
  private def run[A](program: Task[A]): A = {
    val bounded = program.timeoutFail(new RuntimeException("Upgrade did not settle"))(Duration.fromSeconds(15))
    Unsafe.unsafe(implicit unsafe => runtime.unsafe.run(bounded).getOrThrowFiberFailure())
  }

  private def upgrade(stopped: Promise[Nothing, Unit], timeout: FiniteDuration = 1.hour, ready: Task[Boolean] = ZIO.succeed(true))(
    respond: WebSocketRequest[AppTask] => Task[WebSocketResponse[AppTask]]
  ): Task[Response] = {
    val service = new SpoonbillService[AppTask] {
      def http(request: HttpRequest[AppTask]): Task[HttpResponse[AppTask]] = ZIO.dieMessage("Expected an upgrade")
      def ws(request: WebSocketRequest[AppTask]): Task[WebSocketResponse[AppTask]] = respond(request)
    }
    val routes = new ZioHttpSpoonbill[Any].routes(ZioHttpKeepAliveFixture.config(), service, timeout, 1024, 4, Some(stopped), ready)
    val request = Request.get(URL(Path.decode("/bridge/web-socket/view")))
      .addHeader(Header.Custom("Connection", "Upgrade"))
      .addHeader(Header.Custom("Upgrade", "websocket"))
    ZIO.scoped(routes.toHandler.runZIO(request))
  }

  for (attached <- Seq(false, true)) {
    val phase = if (attached) "after" else "before"
    "A managed terminal upgrade" should s"release once when shutdown arrives $phase handler attachment" in {
      val result = run {
        for {
          stopped <- Promise.make[Nothing, Unit]
          closed <- Promise.make[Nothing, Unit]
          pulled <- Promise.make[Nothing, Unit]
          released <- Promise.make[Nothing, Unit]
          count <- Ref.make(0)
          output = new Stream[AppTask, Bytes] {
            def pull(): Task[Option[Bytes]] = pulled.succeed(()) *> ZIO.never
            def cancel(): Task[Unit] = ZIO.unit
          }
          response <- upgrade(stopped)(_ => ZIO.succeed(WebSocketResponse.SendThenClose[AppTask](
            output, "json", () => count.update(_ + 1) *> released.succeed(()).unit
          )))
          _ <- ZIO.attempt(response.status shouldBe Status.SwitchingProtocols)
          // Without a handler, only the setup deadline can release the prepared response.
          _ <- ZIO.unless(attached)(stopped.succeed(()) *> released.await)
          socket <- TestWebSocket.run(response, closed).fork
          // Once output is pulling, the deadline is disarmed and input was already discarded.
          _ <- ZIO.when(attached)(pulled.await *> stopped.succeed(()))
          _ <- socket.join
          didClose <- closed.isDone
          didPull <- pulled.isDone
          releases <- count.get
        } yield (didClose, didPull, releases)
      }
      result shouldBe (true, attached, 1)
    }
  }

  it should "release a prepared socket when readiness is lost before attachment" in {
    run {
      for {
        stopped <- Promise.make[Nothing, Unit]
        closed <- Promise.make[Nothing, Unit]
        ready <- Ref.make(true)
        releases <- Ref.make(0)
        output = new Stream[AppTask, Bytes] {
          def pull(): Task[Option[Bytes]] = ZIO.dieMessage("An unready handler must not pull output")
          def cancel(): Task[Unit] = ZIO.unit
        }
        response <- upgrade(stopped, ready = ready.get)(_ => ZIO.succeed(
          WebSocketResponse.Duplex[AppTask](output, "json", () => releases.update(_ + 1))))
        _ <- ready.set(false)
        _ <- TestWebSocket.run(response, closed)
        aborted <- closed.isDone
        count <- releases.get
      } yield (aborted, count)
    } shouldBe (true, 1)
  }

  for ((shutdown, waitForInput) <- Seq((true, true), (true, false), (false, true))) {
    val cause = if (shutdown) "host shutdown" else "the setup timeout"
    "A pending upgrade" should s"release a late response and report $cause (wait for input closure=$waitForInput)" in {
      val result = run {
        for {
          stopped <- Promise.make[Nothing, Unit]
          releases <- Ref.make(0)
          response <- upgrade(stopped, if (shutdown) 1.hour else 100.millis) { request =>
            // Return immediately or wait until the deadline fiber has already abandoned setup.
            ZIO.when(shutdown)(stopped.succeed(())) *>
              ZIO.when(waitForInput)(request.httpRequest.body.pull()).as(
                WebSocketResponse.Duplex[AppTask](Stream.empty[AppTask, Bytes], "json", () => releases.update(_ + 1))
              )
          }
          count <- releases.get
        } yield (response.status, count)
      }
      result shouldBe (if (shutdown) Status.ServiceUnavailable else Status.InternalServerError, 1)
    }
  }
}
