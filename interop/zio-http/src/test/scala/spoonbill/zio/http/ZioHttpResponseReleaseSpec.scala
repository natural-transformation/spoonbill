package spoonbill.zio.http

import java.io.Closeable
import java.net.{InetSocketAddress, Socket}
import java.nio.charset.StandardCharsets.US_ASCII
import java.util.concurrent.{ConcurrentLinkedQueue, CountDownLatch, TimeUnit, TimeoutException}
import java.util.concurrent.atomic.AtomicInteger
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import spoonbill.data.Bytes
import spoonbill.effect.{Reporter, Stream}
import spoonbill.server.HttpResponse
import spoonbill.web.PathAndQuery.{/, Root}
import spoonbill.web.Response as SpoonbillResponse
import zio.{Duration, Promise, Task, Unsafe, ZIO}
import zio.http.{Path, Request, URL}

final class ZioHttpResponseReleaseSpec extends AnyFlatSpec with Matchers {
  import ZioHttpKeepAliveFixture.*

  private def run[A](program: Task[A]): A =
    Unsafe.unsafe(implicit unsafe => runtime.unsafe.run(program).getOrThrowFiberFailure())

  private def download(stream: AppTask[Stream[AppTask, Bytes]], length: Option[Long]) =
    config(http = Some {
      case req if req.pq.asPath == Root / "health" => HttpResponse.ok[AppTask]("ok")
      case _ => stream.map(body => SpoonbillResponse(SpoonbillResponse.Status.Ok, body, Nil, length))
    })

  private final class ResponseFile extends Closeable {
    val closes = new AtomicInteger
    private val released = new CountDownLatch(1)
    def close(): Unit = { closes.incrementAndGet(); released.countDown() }
    def awaitRelease: Task[Unit] = ZIO.attemptBlocking {
      if (!released.await(5, TimeUnit.SECONDS)) throw new TimeoutException("Response file was not released")
    }
  }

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
      val file = new ResponseFile
      // Even at full speed this body needs over 20 seconds to reach EOF.
      val chunks = 4096
      val size = 8192
      val chunk = Bytes.wrap(("x" * size).getBytes(US_ASCII))
      val stream = Stream.unfoldResource[AppTask, Closeable, Int, Bytes](
        ZIO.succeed(file), chunks,
        (_, left) => ZIO.succeed((left - 1, Option.when(left > 0)(chunk))).delay(Duration.fromMillis(5))
      )
      val service = download(stream, Option.when(fixed)(chunks.toLong * size))
      run(withServer(routes(service))(port => disconnect(port) *> file.awaitRelease))
      file.closes.get() shouldBe 1
    }

    it should "leave natural EOF cleanup with the source" in {
      val file = new ResponseFile
      val pulls = new AtomicInteger
      val stream = Stream.unfoldResource[AppTask, Closeable, Boolean, Bytes](
        ZIO.succeed(file), false,
        (_, sent) => ZIO.succeed {
          pulls.incrementAndGet()
          (true, Option.unless(sent)(Bytes.wrap("complete".getBytes(US_ASCII))))
        }
      )
      val service = download(stream, Option.when(fixed)(8L))
      val (response, health) = run(withServer(routes(service)) { port =>
        for {
          socket <- RawHttpConnection.open(port)
          body   <- socket.exchange("GET", "/report")
          // Receiving Content-Length bytes can precede the server's EOF
          // pull. Keep the connection live through cleanup and the next reply.
          _      <- file.awaitRelease
          next   <- socket.exchange("GET", "/health")
        } yield (body, next)
      })
      response.text shouldBe "complete"
      health.text shouldBe "ok"
      pulls.get() shouldBe 2
      file.closes.get() shouldBe 1
    }
  }

  private val request = Request.get(URL(Path.decode("/report")))

  private final class Reports(fail: Boolean = false) extends Reporter {
    export silentReporter.{warning, info, debug}
    val errors = new ConcurrentLinkedQueue[Throwable]
    def error(message: String): Unit = ()
    def error(message: String, cause: Throwable): Unit = {
      errors.add(cause)
      if (fail) throw new IllegalStateException("reporter failed")
    }
  }

  for (fails <- List(false, true)) {
    "An interrupted response" should s"unwind before canceling and report cleanup failure (fails=$fails)" in {
      val events = new ConcurrentLinkedQueue[String]
      val cleanup = new Exception("cancel")
      val reporter = new Reports
      val interrupted = ZIO.scoped {
        for {
          entered <- Promise.make[Nothing, Unit]
          source = new Stream[AppTask, Bytes] {
            def pull(): AppTask[Option[Bytes]] =
              (entered.succeed(()) *> ZIO.never).ensuring(ZIO.succeed(events.add("pull exited")))
            def cancel(): AppTask[Unit] =
              ZIO.succeed(events.add("canceled")) *> (if (fails) ZIO.fail(cleanup) else ZIO.unit)
          }
          app <- routes(download(ZIO.succeed(source), None).copy(reporter = reporter))
          response <- app.toHandler.runZIO(request)
          reader <- response.body.asStream.runDrain.fork
          _ <- entered.await
          exit <- reader.interrupt
        } yield exit.isInterrupted
      }
      run(interrupted.timeoutFail(new Exception("Pending pull did not exit"))(Duration.fromSeconds(5))) shouldBe true
      events.toArray.toList shouldBe List("pull exited", "canceled")
      reporter.errors.toArray.toList shouldBe Option.when(fails)(cleanup).toList
    }
  }

  for (kind <- List("failure", "defect", "throw", "same error")) {
    "A failed response pull" should s"keep its error and report only a distinct cleanup error ($kind)" in {
      val primary = new Exception("read")
      val cleanup = new Exception("cancel")
      val attempts = new AtomicInteger
      val reporter = new Reports(fail = true)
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
        routes(service).flatMap(_.toHandler.runZIO(request)).flatMap(_.body.asStream.runDrain).exit
      })
      // Check the whole cause. A throwing reporter must add no defect.
      val cause = result.causeOption.getOrElse(fail("Expected the pull to fail"))
      cause.failures shouldBe List(primary)
      cause.defects shouldBe empty
      cause.isInterrupted shouldBe false
      attempts.get() shouldBe 1
      reporter.errors.toArray.toList shouldBe Option.unless(kind == "same error")(cleanup).toList
    }
  }

  "A response pull that dies" should "keep a single defect when cleanup dies with the same error" in {
    val primary = new Exception("read")
    val attempts = new AtomicInteger
    val reporter = new Reports
    val source = new Stream[AppTask, Bytes] {
      def pull(): AppTask[Option[Bytes]] = ZIO.die(primary)
      def cancel(): AppTask[Unit] = ZIO.succeed(attempts.incrementAndGet()) *> ZIO.die(primary)
    }
    val service = download(ZIO.succeed(source), None).copy(reporter = reporter)
    val result = run(ZIO.scoped {
      routes(service).flatMap(_.toHandler.runZIO(request)).flatMap(_.body.asStream.runDrain).exit
    })
    val cause = result.causeOption.getOrElse(fail("Expected the pull to die"))
    cause.defects shouldBe List(primary)
    cause.failures shouldBe empty
    attempts.get() shouldBe 1
    reporter.errors.isEmpty shouldBe true
  }
}
