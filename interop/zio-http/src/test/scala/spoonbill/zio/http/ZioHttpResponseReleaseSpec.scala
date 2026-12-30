package spoonbill.zio.http

import java.io.Closeable
import java.net.{InetSocketAddress, Socket}
import java.nio.charset.StandardCharsets.US_ASCII
import java.util.concurrent.{ConcurrentLinkedQueue, CountDownLatch, TimeUnit}
import java.util.concurrent.atomic.AtomicInteger
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import spoonbill.data.Bytes
import spoonbill.effect.{Reporter, Stream}
import spoonbill.web.Response as SpoonbillResponse
import zio.{Duration, Promise, Task, Unsafe, ZIO}
import zio.http.{Path, Request, URL}

final class ZioHttpResponseReleaseSpec extends AnyFlatSpec with Matchers {
  import ZioHttpKeepAliveFixture.*

  private def run[A](program: Task[A]): A =
    Unsafe.unsafe(implicit unsafe => runtime.unsafe.run(program).getOrThrowFiberFailure())

  private def download(stream: AppTask[Stream[AppTask, Bytes]], length: Option[Long]) =
    config(http = Some { case _ =>
      stream.map(body => SpoonbillResponse(SpoonbillResponse.Status.Ok, body, Nil, length))
    })

  // Read a real body prefix before closing the socket. Neither connecting
  // nor waiting for the server to send data can block the test indefinitely.
  private def disconnect(port: Int): Task[Unit] = ZIO.attemptBlocking {
    val socket = new Socket()
    try {
      socket.connect(new InetSocketAddress("127.0.0.1", port), 5000)
      socket.setSoTimeout(5000)
      socket.getOutputStream.write("GET /report HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n".getBytes(US_ASCII))
      val prefix = new String(socket.getInputStream.readNBytes(4096), US_ASCII)
      prefix should startWith("HTTP/1.1 200")
      prefix should include("x" * 1024)
      ()
    } finally socket.close()
  }

  for (fixed <- List(false, true)) {
    val framing = if (fixed) "fixed-length" else "chunked"
    s"A $framing response" should "release its source once when the client disconnects mid-body" in {
      val closes = new AtomicInteger
      val released = new CountDownLatch(1)
      val file = new Closeable {
        def close(): Unit = { closes.incrementAndGet(); released.countDown() }
      }
      // Even at full speed this body needs over 20 seconds to reach EOF.
      val chunks = 4096
      val size = 8192
      val chunk = Bytes.wrap(("x" * size).getBytes(US_ASCII))
      val stream = Stream.unfoldResource[AppTask, Closeable, Int, Bytes](
        ZIO.succeed(file), chunks,
        (_, left) => ZIO.succeed((left - 1, Option.when(left > 0)(chunk))).delay(Duration.fromMillis(5))
      )
      val service = download(stream, Option.when(fixed)(chunks.toLong * size))
      val closed = run(withServer(routes(service)) { port =>
        disconnect(port) *> ZIO.attemptBlocking(released.await(5, TimeUnit.SECONDS))
      })
      closed shouldBe true
      closes.get() shouldBe 1
    }

    it should "leave natural EOF cleanup with the source" in {
      val resource = new TrackedResource
      val stream = Stream.unfoldResource[AppTask, TrackedResource, Boolean, Bytes](
        ZIO.succeed(resource), false,
        (file, sent) => ZIO.succeed {
          file.pulls.incrementAndGet()
          (true, Option.unless(sent)(Bytes.wrap("complete".getBytes(US_ASCII))))
        }
      )
      val service = download(stream, Option.when(fixed)(8L))
      val response = run(withServer(routes(service)) { port =>
        RawHttpConnection.open(port).flatMap(_.exchange("GET", "/report"))
      })
      response.text shouldBe "complete"
      resource.pulls.get() shouldBe 2
      resource.released.get() shouldBe 1
    }
  }

  private val request = Request.get(URL(Path.decode("/report")))

  "An interrupted response" should "let the pending pull unwind before canceling its source" in {
    val events = new ConcurrentLinkedQueue[String]
    val interrupted = ZIO.scoped {
      for {
        entered <- Promise.make[Nothing, Unit]
        source = new Stream[AppTask, Bytes] {
          def pull(): AppTask[Option[Bytes]] =
            (entered.succeed(()) *> ZIO.never).ensuring(ZIO.succeed(events.add("pull exited")))
          def cancel(): AppTask[Unit] = ZIO.succeed { events.add("canceled"); () }
        }
        app <- routes(download(ZIO.succeed(source), None))
        response <- app.toHandler.runZIO(request)
        reader <- response.body.asStream.runDrain.fork
        _ <- entered.await
        exit <- reader.interrupt
      } yield exit.isInterrupted
    }
    run(interrupted.timeoutFail(new Exception("Pending pull did not exit"))(Duration.fromSeconds(5))) shouldBe true
    events.toArray.toList shouldBe List("pull exited", "canceled")
  }

  for (kind <- List("failure", "defect", "throw", "same error")) {
    "A failed response pull" should s"keep its error and report only a distinct cleanup error ($kind)" in {
      val primary = new Exception("read")
      val cleanup = new Exception("cancel")
      val attempts = new AtomicInteger
      val reports = new ConcurrentLinkedQueue[Throwable]
      val reporter = new Reporter {
        export silentReporter.{warning, info, debug}
        def error(message: String): Unit = ()
        def error(message: String, cause: Throwable): Unit = {
          reports.add(cause)
          throw new IllegalStateException("reporter failed")
        }
      }
      val source = new Stream[AppTask, Bytes] {
        def pull(): AppTask[Option[Bytes]] = ZIO.fail(primary)
        def cancel(): AppTask[Unit] = {
          attempts.incrementAndGet()
          kind match {
            case "failure"    => ZIO.fail(cleanup)
            case "defect"     => ZIO.die(cleanup)
            case "throw"      => throw cleanup
            case "same error" => ZIO.fail(primary)
          }
        }
      }
      val service = download(ZIO.succeed(source), None).copy(reporter = reporter)
      val result = run(ZIO.scoped {
        routes(service).flatMap(_.toHandler.runZIO(request)).flatMap(_.body.asStream.runDrain).either
      })
      result shouldBe Left(primary)
      attempts.get() shouldBe 1
      reports.toArray.toList shouldBe Option.unless(kind == "same error")(cleanup).toList
    }
  }
}
