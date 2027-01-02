package spoonbill.zio.http

import java.io.Closeable
import java.net.{InetSocketAddress, Socket}
import java.nio.charset.StandardCharsets.US_ASCII
import java.util.concurrent.{ConcurrentLinkedQueue, CountDownLatch, TimeUnit, TimeoutException}
import java.util.concurrent.atomic.AtomicInteger
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import spoonbill.data.Bytes
import spoonbill.effect.{Queue, Reporter, Stream, StreamOpeningException}
import spoonbill.internal.Frontend
import spoonbill.server.HttpResponse
import spoonbill.web.PathAndQuery.{/, Root}
import spoonbill.web.Response as SpoonbillResponse
import zio.{Duration, Promise, Task, Unsafe, ZIO}
import zio.http.{Handler, Path, Request, Response, Routes, URL}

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
          // Confirm the source saw EOF and the next request can use the connection.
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

  "A disconnected client" should "release a source blocked on the next pull before the server stops" in {
    val waiting = new CountDownLatch(1)
    val file = new ResponseFile
    val source = new Stream[AppTask, Bytes] {
      private val pulls = new AtomicInteger
      def pull(): AppTask[Option[Bytes]] = ZIO.suspendSucceed {
        if (pulls.getAndIncrement() == 0) ZIO.some(Bytes.wrap(("x" * 8192).getBytes(US_ASCII)))
        else ZIO.succeed(waiting.countDown()) *> ZIO.never
      }
      def cancel(): AppTask[Unit] = ZIO.succeed(file.close())
    }
    run(withServer(routes(download(ZIO.succeed(source), None))) { port =>
      ZIO.attemptBlocking {
        val socket = new Socket()
        try {
          socket.connect(new InetSocketAddress("127.0.0.1", port), 3000)
          socket.setSoTimeout(5000)
          socket.getOutputStream.write("GET /report HTTP/1.1\r\nHost: localhost\r\n\r\n".getBytes(US_ASCII))
          new String(socket.getInputStream.readNBytes(4096), US_ASCII) should include("x" * 1024)
          assert(waiting.await(5, TimeUnit.SECONDS))
          socket.setSoLinger(true, 0)
        } finally socket.close()
      } *> file.awaitRelease
    })
    file.closes.get() shouldBe 1
  }

  for (blockUntilReply <- List(false, true)) {
    "A handler reading its own failed response" should
      s"return the permit for retry before request end (cleanup waits for reply=$blockUntilReply)" in {
      val cancels = new AtomicInteger
      val primary = new java.io.IOException("reader")
      val program = for {
        permit <- Promise.make[Nothing, Unit]
        clientDone <- Promise.make[Nothing, Unit]
        finished <- Promise.make[Nothing, Unit]
        atEnd <- Promise.make[Nothing, Boolean]
        source = new Stream[AppTask, Bytes] {
          def pull(): AppTask[Option[Bytes]] = ZIO.fail(primary)
          def cancel(): AppTask[Unit] =
            ZIO.succeed(cancels.incrementAndGet()) *> permit.succeed(()) *>
              ZIO.when(blockUntilReply)(clientDone.await) *> finished.succeed(()).unit
        }
        // Middleware consumes the failed body. Its fallback needs the same
        // permit, while the rest of the cleanup may need the reply first.
        app = routes(download(ZIO.succeed(source), None)).map { underlying =>
          val inner = underlying.toHandler
          Routes.singleton(Handler.scoped[Any](Handler.fromFunctionZIO[(Path, Request)] { case (_, req) =>
            ZIO.addFinalizer(finished.isDone.flatMap(atEnd.succeed(_))) *>
              inner.runZIO(req).flatMap(_.body.asStream.runDrain.either).flatMap {
                case Left(e) if e eq primary =>
                  permit.await.timeout(Duration.fromSeconds(2)).map {
                    case Some(_) => Response.text("retried")
                    case None    => Response.text("permit still held")
                  }
                case _ => ZIO.succeed(Response.text("lost original error"))
              }
          }))
        }
        reply <- withServer(app) { port =>
          for {
            socket <- RawHttpConnection.open(port, timeoutMillis = 5000)
            response <- socket.exchange("GET", "/report").ensuring(clientDone.succeed(()))
            wasReleased <- atEnd.await.timeoutFail(new TimeoutException("request did not finish"))(Duration.fromSeconds(3))
            _ <- ZIO.succeed(assert(wasReleased, "the request must join the owed cleanup before finalization"))
          } yield response
        }
      } yield reply
      run(program).text shouldBe "retried"
      cancels.get() shouldBe 1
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

  for (size <- List(None, Some(4L))) {
    "A failed opening" should s"report its original cause exactly once with a failing reporter (size=$size)" in {
      val cause = new java.util.concurrent.CancellationException("factory dependency")
      val source = Stream.onFirstPull[AppTask, Bytes](ZIO.fail(cause))
      val reports = new Reports(fail = true)
      val service = download(ZIO.succeed(source), size).copy(reporter = reports)
      val result = run(ZIO.scoped {
        routes(service).flatMap(_.toHandler.runZIO(request)).flatMap(_.body.asStream.runDrain).either
      })
      val opening = result.left.toOption.get
      opening shouldBe a[StreamOpeningException]
      opening.getCause should be theSameInstanceAs cause
      reports.errors.toArray.toList shouldBe List(opening)
    }

    it should s"mask reporting of an observed error while keeping the pull interruptible (size=$size)" in {
      val status = new ConcurrentLinkedQueue[Boolean]
      val observe = ZIO.checkInterruptible(value => ZIO.succeed(status.add(value.isInterruptible)).unit)
      val opening = new StreamOpeningException(new java.io.IOException("gone"))
      val source = new Stream[AppTask, Bytes] {
        def pull(): AppTask[Option[Bytes]] = observe *> ZIO.fail(opening)
        def cancel(): AppTask[Unit] = ZIO.unit
      }
      val result = run(ResponseBoundary.bytes(source, size, ZIO.unit, _ => observe).runDrain.either)
      result shouldBe Left(opening)
      status.toArray.toList shouldBe List(true, false)
    }

    it should s"keep explicit application cancellation silent (size=$size)" in {
      val reports = new Reports
      val source = Stream.onFirstPull[AppTask, Bytes](ZIO.dieMessage("Opened after cancellation"))
      val result = run(source.cancel() *> new ResponseSource(source, reports).body(size, None)
        .flatMap(_.asStream.runDrain).either)
      result.left.toOption.get shouldBe a[java.util.concurrent.CancellationException]
      reports.errors.isEmpty shouldBe true
    }
  }

  for {
    size <- List(None, Some(4L))
    (throughPage, failure) <- List(
      (true, "error"), (true, "defect"), (false, "error"), (false, "defect"), (false, "interruption"))
  } {
    "A failed response" should s"close the wire before joining cleanup (size=$size, page=$throughPage, $failure)" in {
      given Reporter = silentReporter
      val calls = new AtomicInteger
      val test = for {
        peerDone <- Promise.make[Nothing, Unit]
        cleaned <- Promise.make[Nothing, Unit]
        page = new Frontend[AppTask](Queue[AppTask, String]().stream, None)
        source = new Stream[AppTask, Bytes] {
          private val pulls = new AtomicInteger
          def pull(): AppTask[Option[Bytes]] = ZIO.suspendSucceed {
            if (pulls.getAndIncrement() == 0) ZIO.some(Bytes.wrap("abcd".getBytes(US_ASCII)))
            else failure match {
              case "defect" => ZIO.dieMessage("defective pull")
              case "interruption" => ZIO.interrupt
              case _ => ZIO.fail(new java.io.IOException("download failed"))
            }
          }
          def cancel(): AppTask[Unit] =
            ZIO.succeed(calls.incrementAndGet()) *> peerDone.await *> cleaned.succeed(()).unit
        }
        transfer <- if (!throughPage) ZIO.succeed(source) else for {
          _ <- page.downloadFile("f", source, size, "text/plain")
          frame <- page.outgoingMessages.pull()
          id = "\"([^\"]+)\"".r.findFirstMatchIn(frame.get).get.group(1)
          file <- page.resolveFileDownload(id)
        } yield file.get.stream
        reply <- withServer(routes(download(ZIO.succeed(transfer), size))) { port =>
          for {
            socket <- RawHttpConnection.open(port, timeoutMillis = 2500)
            result <- socket.exchange("GET", "/report").either.ensuring(peerDone.succeed(()))
            _ <- cleaned.await.timeoutFail(new TimeoutException("release never ran"))(Duration.fromSeconds(3))
          } yield result
        }
        _ <- page.close()
      } yield reply
      run(test).left.toOption.get shouldBe a[java.io.EOFException]
      calls.get() shouldBe 1
    }
  }

  for (timing <- List("before offer", "during read", "after failure")) {
    "An owed release" should s"survive request completion $timing" in {
      val request = new zio.http.netty.server.TestRequest
      val primary = new java.io.IOException("reader")
      val calls = new AtomicInteger
      val source = new Stream[AppTask, Bytes] {
        def pull(): AppTask[Option[Bytes]] =
          ZIO.when(timing == "during read")(request.end) *> ZIO.fail(primary)
        def cancel(): AppTask[Unit] = ZIO.succeed(calls.incrementAndGet()).unit
      }
      val (error, beforeEnd) = run {
        for {
          _ <- ZIO.when(timing == "before offer")(request.end)
          body <- new ResponseSource(source, silentReporter).body(None, Some(request.scope))
          error <- body.asStream.runDrain.either
          before <- ZIO.succeed(calls.get())
          _ <- request.end *> request.end
        } yield (error, before)
      }
      error shouldBe Left(primary)
      beforeEnd shouldBe (if (timing == "after failure") 0 else 1)
      calls.get() shouldBe 1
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
