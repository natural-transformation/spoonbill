package spoonbill.zio.http

import avocet.dsl.*
import avocet.dsl.html.*
import java.util.UUID
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger
import org.scalatest.funsuite.AnyFunSuite
import scala.concurrent.duration.*
import spoonbill.{Context, Extension}
import spoonbill.data.Bytes
import spoonbill.effect.Stream
import spoonbill.internal.DownloadHandoff
import spoonbill.server.*
import spoonbill.state.javaSerialization.*
import zio.{Duration, Promise, Unsafe, ZIO}
import zio.http.{Handler, Header, Headers, Method, Path, Request, Response, Routes, URL}

/** Hold the response after the real bridge GET spends the descriptor,
  * while the request is still interruptible. The page stays alive.
  */
final class ZioHttpDownloadHandoffSpec extends AnyFunSuite {
  import ZioHttpKeepAliveFixture.{AppTask, ec, effect, runtime, silentReporter}

  test("a custom service without the page bridge still receives ordinary HTTP requests") {
    val service = new SpoonbillService[AppTask] {
      def http(request: HttpRequest[AppTask]): AppTask[HttpResponse[AppTask]] = HttpResponse.ok("custom")
      def ws(request: WebSocketRequest[AppTask]): AppTask[WebSocketResponse[AppTask]] = ZIO.dieMessage("No socket")
    }
    val routes = new ZioHttpSpoonbill[Any].routes(ZioHttpKeepAliveFixture.config(), service, 5.seconds, 65536, 16, None)
    val result = ZIO.scoped(routes.toHandler.runZIO(Request.get("/")).flatMap(_.body.asString))
    Unsafe.unsafe { implicit unsafe => assert(runtime.unsafe.run(result).getOrThrowFiberFailure() == "custom") }
  }

  private enum Result { case Interrupted, Replaced, Delivered, WireInterrupted, WireAbandoned }

  for (outcome <- Result.values) {
    test(s"the claimed page download follows its request ($outcome)") {
      val attached = scala.concurrent.Promise[Context.BaseAccess[AppTask, Int, Unit]]()
      val config = SpoonbillServiceConfig[AppTask, Int, Unit](
        stateLoader = (_, _) => ZIO.succeed(7),
        document = n => Html(body(p(s"count $n"))),
        reporter = silentReporter,
        webSocketProtocolsEnabled = false,
        extensions = List(Extension[AppTask, Int, Unit]("download") { access =>
          ZIO.succeed { attached.trySuccess(access); Extension.Handlers[AppTask, Int, Unit]() }
        })
      )
      val pulls, cancels = new AtomicInteger
      val cookie = Headers(Header.Custom("Cookie", "deviceId=handoff"))
      def request(target: String) =
        Request(method = Method.GET, url = URL.decode(target).toOption.get, headers = cookie)

      val program = ZIO.scoped {
        for {
          claimed <- Promise.make[Nothing, Unit]
          proceed <- Promise.make[Nothing, Unit]
          released <- Promise.make[Nothing, Unit]
          pages <- ZIO.acquireRelease(ZIO.attempt(spoonbillService(config)))(s => ZIO.succeed(s.close()))
          service = new SpoonbillService[AppTask] {
            private val underlying = pages.service
            export underlying.{http, ws}
            override private[spoonbill] def httpWithHandoff(
              req: HttpRequest[AppTask], handoff: DownloadHandoff[AppTask]
            ): AppTask[HttpResponse[AppTask]] =
              underlying.httpWithHandoff(req, handoff).flatMap { reply =>
                if (!req.pq.endsWith("download") || reply.status.code != 200) ZIO.succeed(reply)
                else outcome match {
                  case Result.Interrupted | Result.WireInterrupted => claimed.succeed(()) *> proceed.await.as(reply)
                  case Result.Replaced => HttpResponse.ok[AppTask]("replacement")
                  case _ => ZIO.succeed(reply)
                }
              }
          }
          handler = new ZioHttpSpoonbill[Any].routes(config, service, 5.seconds, 65536, 16, None).toHandler
          html <- handler.runZIO(request("/")).flatMap(_.body.asString)
          field = (name: String) => (name + ":'([^']+)'").r.findFirstMatchIn(html).get.group(1)
          session = field("sid")
          render = "__spoonbill_render=" + field("render")
          browser = UUID.randomUUID()
          poll = (seen: Int) => handler.runZIO(request(
            s"/bridge/long-polling/$session/subscribe?page=$browser&seen=$seen&$render"
          )).flatMap(_.body.asString)
          _ <- poll(0)
          access <- ZIO.fromFuture(_ => attached.future)
          source = new Stream[AppTask, Bytes] {
            def pull(): AppTask[Option[Bytes]] = ZIO.succeed {
              Option.when(pulls.getAndIncrement() == 0)(Bytes.wrap("payload".getBytes("UTF-8")))
            }
            def cancel(): AppTask[Unit] = ZIO.succeed(cancels.incrementAndGet()) *> released.succeed(()).unit
          }
          _ <- access.uploadFile("report", source, None, "text/plain")
          frame <- poll(1)
          id = "\\[15,\"([^\"]+)\"".r.findFirstMatchIn(frame).get.group(1)
          url = s"/bridge/$session/file/$id/download?$render"
          get = handler.runZIO(request(url))
          _ <- outcome match {
            case Result.Interrupted => for {
              fiber <- get.fork
              exit <- (claimed.await *> fiber.interrupt).timeout(Duration.fromSeconds(4)).ensuring(proceed.succeed(()))
              _ <- ZIO.attempt(assert(exit.exists(_.isInterrupted)))
            } yield ()
            case Result.WireInterrupted | Result.WireAbandoned =>
              // A live request interrupts the pending child, or drops a
              // response after the body has transferred to the driver.
              val outer = Handler.fromFunctionZIO[(Path, Request)] { case (_, incoming) =>
                val child = handler.runZIO(incoming)
                val drop = if (outcome == Result.WireInterrupted)
                  child.fork.flatMap(fiber => (claimed.await *> fiber.interrupt).ensuring(proceed.succeed(())))
                else child
                drop.as(Response.text("substituted"))
              }
              val wire = Routes.singleton(Handler.scoped[Any](outer))
              ZioHttpKeepAliveFixture.withServer(ZIO.succeed(wire)) { port =>
                for {
                  socket <- RawHttpConnection.open(port)
                  response <- socket.exchange("GET", url, Seq("Cookie" -> "deviceId=handoff"))
                  _ <- ZIO.attempt(assert(response.text == "substituted"))
                  _ <- released.await.timeoutFail(new TimeoutException("Driver retained the claim"))(Duration.fromSeconds(4))
                } yield ()
              }
            case _ =>
              get.flatMap(_.body.asString).map { text =>
                assert(text == (if (outcome == Result.Replaced) "replacement" else "payload"))
              }
          }
          _ <- ZIO.when(outcome != Result.Delivered) {
            released.await.timeoutFail(new TimeoutException("Download was never withdrawn"))(Duration.fromSeconds(4))
          }
          second <- get
          _ <- second.body.asStream.runDrain
          _ <- ZIO.attempt {
            assert(second.status.code == 404)
            assert(pulls.get() == (if (outcome == Result.Delivered) 2 else 0))
            assert(cancels.get() == (if (outcome == Result.Delivered) 0 else 1))
          }
        } yield ()
      }
      Unsafe.unsafe { implicit unsafe =>
        runtime.unsafe.run(program.timeoutFail(new TimeoutException("Page handoff"))(Duration.fromSeconds(20)))
          .getOrThrowFiberFailure()
      }
    }
  }
}
