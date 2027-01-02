package spoonbill.zio.http

import java.io.{EOFException, IOException}
import java.nio.charset.StandardCharsets.US_ASCII
import java.util.concurrent.{ConcurrentLinkedQueue, CountDownLatch, TimeUnit}
import java.util.concurrent.atomic.AtomicInteger
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import spoonbill.data.Bytes
import spoonbill.effect.{Reporter, Stream}
import spoonbill.server.HttpResponse
import spoonbill.web.PathAndQuery.{/, Root}
import spoonbill.web.Response
import zio.{Duration, Promise, Task, Unsafe, ZEnvironment, ZIO}
import zio.http.{Handler, HandlerAspect, Method, Path, Request, Routes, Server, Status, URL}

final class ZioHttpResponseBoundarySpec extends AnyFlatSpec with Matchers {
  import ZioHttpKeepAliveFixture.*

  private def run[A](program: Task[A]): A =
    Unsafe.unsafe(implicit u => runtime.unsafe.run(program).getOrThrowFiberFailure())

  private final class Source(chunks: List[String], error: Option[Throwable] = None) extends Stream[AppTask, Bytes] {
    val pulls = new AtomicInteger
    val cancels = new AtomicInteger
    val canceled = scala.concurrent.Promise[Unit]()
    def pull(): AppTask[Option[Bytes]] =
      ZIO.succeed(chunks.lift(pulls.getAndIncrement()).map(value => Bytes.wrap(value.getBytes(US_ASCII))))
    def cancel(): AppTask[Unit] =
      ZIO.succeed { cancels.incrementAndGet(); canceled.trySuccess(()) } *> error.fold(ZIO.unit)(ZIO.fail(_))
  }

  private final class Reports extends Reporter {
    export silentReporter.{debug, info, warning}
    val errors = new ConcurrentLinkedQueue[Throwable]
    def error(message: String): Unit = ()
    def error(message: String, cause: Throwable): Unit = {
      errors.add(cause)
      throw new IllegalStateException("reporter unavailable")
    }
  }

  private def service(
    source: Source,
    length: Option[Long],
    reporter: Reporter = silentReporter,
    fields: Seq[(String, String)] = Seq("X-Test" -> "kept"),
    status: Response.Status = Response.Status.Ok
  ) =
    routes(config(http = Some {
      case req if req.pq.asPath == Root / "next" => HttpResponse.ok[AppTask]("next")
      case _ => ZIO.succeed(Response(status, source, fields, length))
    }).copy(reporter = reporter))

  private val request = Request.get(URL(Path.decode("/file")))

  "Framing metadata" should "leave the wire encoder as the single owner of framing fields" in {
    val other = List("X-First" -> "a", "X-Last" -> "b")
    val known = ("cOnTeNt-LeNgTh" -> "4") :: other
    val streamed = ("Transfer-Encoding" -> "chunked") :: other
    ResponseBoundary.metadata(known, Some(4L)) shouldBe ResponseBoundary.Metadata(other, Some(4L))
    ResponseBoundary.metadata(streamed, None) shouldBe ResponseBoundary.Metadata(other, None)
    intercept[IllegalArgumentException](ResponseBoundary.metadata(other, Some(-1L)))
    intercept[IllegalArgumentException](ResponseBoundary.metadata(List("Transfer-Encoding" -> "gzip"), None))
    intercept[IllegalArgumentException](ResponseBoundary.metadata(("Transfer-Encoding" -> "chunked") :: streamed, None))
    for (bad <- List("", "+4"))
      intercept[IllegalArgumentException](ResponseBoundary.metadata(List("Content-Length" -> bad), None))
    intercept[IOException](ResponseBoundary.metadata(List("Content-Length" -> "99999999999999999999"), None))
    ResponseBoundary.metadata(List("Content-Length" -> " 04 "), None).length shouldBe Some(4L)
    ResponseBoundary.metadata(List("Transfer-Encoding" -> " Chunked "), None).length shouldBe None
  }

  it should "suppress both a 205 with a declared size and a zero-length 200" in {
    ResponseBoundary.Metadata(Nil, Some(4L)).delivery(205, head = false) shouldBe ResponseBoundary.Delivery.Empty
    ResponseBoundary.Metadata(Nil, Some(0L)).delivery(200, head = false) shouldBe ResponseBoundary.Delivery.Empty
  }

  "A fixed-length response" should "preserve a held final piece when the producer reuses its array at EOF" in {
    val shared = "abc".getBytes(US_ASCII)
    val pulls = new AtomicInteger
    val source = new Stream[AppTask, Bytes] {
      def pull(): AppTask[Option[Bytes]] = ZIO.succeed {
        if (pulls.getAndIncrement() == 0) Some(Bytes.wrap(shared))
        else {
          java.util.Arrays.fill(shared, 'z'.toByte)
          None
        }
      }
      def cancel(): AppTask[Unit] = ZIO.unit
    }
    val out = run(ResponseBoundary.bytes(source, Some(3L), ZIO.unit, _ => ZIO.unit).runCollect)
    new String(out.toArray, US_ASCII) shouldBe "abc"
    pulls.get() shouldBe 2
  }

  for ((code, length, expected) <- List(
    (304, Some(4L), Some("4")), (304, None, None), (204, Some(4L), None), (205, Some(4L), Some("0"))
  )) {
    "A bodyless response" should s"keep the next request usable after $code with size $length" in {
      val source = new Source(Nil)
      val reports = new Reports
      val app = service(source, length, reports, status = Response.Status(code, "no body"))
      val (first, next) = run(withServer(app) { port =>
        for {
          client <- RawHttpConnection.open(port)
          answer <- client.exchange("GET", "/file")
          next   <- client.exchange("GET", "/next")
        } yield (answer, next)
      })
      first.status shouldBe code
      first.header("X-Test") shouldBe Some("kept")
      first.header("Content-Length") shouldBe expected
      first.body shouldBe empty
      first.chunked shouldBe false
      next.text shouldBe "next"
      source.pulls.get() shouldBe 0
      source.cancels.get() shouldBe 1
      reports.errors.size() shouldBe 0
    }
  }

  for (code <- List(-1, 0, 42, 99, 100, 101, 102, 103, 199, 600)) {
    it should s"reject status $code before the driver can lose the source" in {
      val source = new Source(List("file"))
      val reports = new Reports
      val app = service(source, None, reports, status = Response.Status(code, "invalid"))
      val answer = run(ZIO.scoped(app.flatMap(_.toHandler.runZIO(request))))
      answer.status.code shouldBe 500
      source.pulls.get() shouldBe 0
      source.cancels.get() shouldBe 1
      reports.errors.size() shouldBe 1
    }
  }

  it should "return a final error instead of leaving a client waiting after a lone 103" in {
    val source = new Source(List("file"))
    val reports = new Reports
    val app = service(source, Some(0L), reports, status = Response.Status(103, "Early Hints"))
    val response = run(withServer(app)(port => RawHttpConnection.open(port).flatMap(_.exchange("GET", "/file"))))
    response.status shouldBe 500
    source.pulls.get() shouldBe 0
    source.cancels.get() shouldBe 1
    reports.errors.size() shouldBe 1
  }

  it should "report the original cleanup error and return 500 regardless of its class" in {
    for (cause <- List(
      new java.io.FileNotFoundException, new java.nio.file.AccessDeniedException("x"),
      new IllegalArgumentException, new java.net.SocketTimeoutException
    )) {
      val source = new Source(Nil, Some(cause))
      val reports = new Reports
      val response = run(ZIO.scoped(service(source, Some(0L), reports).flatMap(_.toHandler.runZIO(request))))
      withClue(cause.getClass.getName) {
        response.status.code shouldBe 500
        reports.errors.toArray.toList shouldBe List(cause)
        source.cancels.get() shouldBe 1
      }
    }
  }

  "Explicit framing" should "reject invalid metadata before any pull and cancel the source" in {
    val length = "Content-Length" -> "4"
    for (fields <- List(
      List(length, length), List("content-length" -> "3"), List("Content-Length" -> "-1"),
      List("Transfer-Encoding" -> "chunked"), List("Bad Header" -> "x"), List("Content-Length" -> "4\r")
    )) {
      val source = new Source(List("file"))
      val reports = new Reports
      val response = run(ZIO.scoped(service(source, Some(4L), reports, fields).flatMap(_.toHandler.runZIO(request))))
      response.status.code shouldBe 500
      reports.errors.size() shouldBe 1
      source.cancels.get() shouldBe 1
      source.pulls.get() shouldBe 0
    }
  }

  it should "use an explicit header once and skip trailing empty chunks on the same connection" in {
    val source = new Source(List("ab", "cd", "", ""))
    val app = service(source, None, fields = Seq("content-length" -> "4"))
    val (first, next) = run(withServer(app) { port =>
      for {
        client <- RawHttpConnection.open(port)
        first  <- client.exchange("GET", "/file")
        next   <- client.exchange("GET", "/next")
      } yield (first, next)
    })
    first.all("Content-Length") shouldBe Seq("4")
    first.text shouldBe "abcd"
    next.text shouldBe "next"
    source.pulls.get() shouldBe 5
    source.cancels.get() shouldBe 0
  }

  it should "hold a stable last piece through empty reads, stop at EOF and never cancel an exhausted body" in {
    val shared = "last".getBytes(US_ASCII)
    val calls = new AtomicInteger
    val canceled = new AtomicInteger
    val source = new Stream[AppTask, Bytes] {
      def pull(): AppTask[Option[Bytes]] = ZIO.succeed {
        val n = calls.incrementAndGet()
        if (n == 1) Some(Bytes.wrap(shared))
        else {
          shared(0) = 'x'.toByte
          if (n < 50002) Some(Bytes.empty) else None
        }
      }
      def cancel(): AppTask[Unit] = ZIO.succeed(canceled.incrementAndGet()).unit
    }
    run(new ResponseSource(source, silentReporter).body(Some(4L), None).flatMap(_.asString)) shouldBe "last"
    calls.get() shouldBe 50002
    canceled.get() shouldBe 0
  }

  "HEAD with response compression" should "send no entity and honor a later request to close" in {
    val source = new Source(List("file"))
    val test = ZIO.scoped[Server] {
      for {
        app    <- service(source, None)
        port   <- Server.install(app)
        client <- RawHttpConnection.open(port)
        head   <- client.exchange("HEAD", "/file", Seq("Accept-Encoding" -> "gzip"))
        next   <- client.exchange("GET", "/next", Seq("Connection" -> "close"))
        eof    <- client.nextByte
      } yield (head, next, eof)
    }.provide(Server.defaultWith(_.binding("127.0.0.1", 0).responseCompression()))
    val (head, next, eof) = run(test.timeoutFail(new IOException("HEAD with compression timed out"))(Duration.fromSeconds(20)))
    head.header("Content-Length") shouldBe None
    head.chunked shouldBe false
    next.text shouldBe "next"
    eof shouldBe -1
    source.cancels.get() shouldBe 1
  }

  "A waiting HTTP route" should "receive an interrupt before it returns a response" in {
    val result = run(ZIO.scoped {
      for {
        started <- Promise.make[Nothing, Unit]
        stopped <- Promise.make[Nothing, Unit]
        finish  <- Promise.make[Nothing, Unit]
        app <- routes(config(http = Some { case _ =>
          (started.succeed(()) *> finish.await).onInterrupt(stopped.succeed(())) *> HttpResponse.ok[AppTask]("late")
        }))
        handler <- app.toHandler.runZIO(request).fork
        // Let even an incorrectly masked handler exit after the bound.
        result <- (started.await *> handler.interruptAsFork(zio.FiberId.None) *> stopped.await)
                    .timeout(Duration.fromSeconds(3)).ensuring(finish.succeed(()))
      } yield result
    })
    result shouldBe Some(())
  }

  // Queue interruption after the route has returned but before conversion
  // has chosen whether to register the response or discard it immediately.
  private final class MetadataGate {
    private val entered = new CountDownLatch(1)
    private val resume = new CountDownLatch(1)
    val fields = LazyList.fill(1) {
      entered.countDown()
      require(resume.await(10, TimeUnit.SECONDS), "Interruption was never queued")
      "X-Test" -> "kept"
    }

    def interrupt[R](call: ZIO[R, Nothing, zio.http.Response]) =
      for {
        handler <- ZIO.blocking(call).fork
        reached <- ZIO.attemptBlocking(entered.await(5, TimeUnit.SECONDS)).orDie
        _       <- handler.interruptAsFork(zio.FiberId.None).ensuring(ZIO.succeed(resume.countDown()))
        exit    <- handler.await
      } yield (reached, exit.isInterrupted)
  }

  for ((method, code, size) <- List(
    (Method.HEAD, 200, Some(4L)), (Method.HEAD, 200, None), (Method.GET, 304, Some(4L)),
    (Method.GET, 204, None), (Method.GET, 200, Some(0L))
  )) {
    "An interruption during metadata conversion" should s"release the unused source ($method $code, size=$size)" in {
      val source = new Source(List("file"))
      val gate = new MetadataGate
      val app = service(source, size, fields = gate.fields, status = Response.Status(code, "no body"))
      // A direct call has no server withdrawal to hide an interrupted discard.
      val seen = run(ZIO.scoped {
        app.flatMap(routes => gate.interrupt(routes.toHandler.runZIO(request.copy(method = method))))
      })
      seen shouldBe (true, true)
      source.pulls.get() shouldBe 0
      source.cancels.get() shouldBe 1
    }
  }

  for (size <- List(None, Some(4L))) {
    "An interruption during metadata conversion" should s"leave the body with its request (size=$size)" in {
      val source = new Source(List("file"))
      val gate = new MetadataGate
      val held = service(source, size, fields = gate.fields).map { app =>
        val inner = app.provideEnvironment(ZEnvironment.empty).toHandler
        Routes.singleton(Handler.scoped[Any](Handler.fromFunctionZIO[(Path, Request)] { case (_, req) =>
          gate.interrupt(inner.runZIO(req)).map { case (reached, interrupted) =>
            zio.http.Response.text(s"reached=$reached interrupted=$interrupted")
          }
        }))
      }
      val reply = run(withServer(held) { port =>
        for {
          reply <- RawHttpConnection.open(port).flatMap(_.exchange("GET", "/file"))
          _     <- ZIO.fromFuture(_ => source.canceled.future)
                     .timeoutFail(new IOException("The interrupted handoff lost the source"))(Duration.fromSeconds(3))
        } yield reply
      })
      reply.text shouldBe "reached=true interrupted=true"
      source.pulls.get() shouldBe 0
      source.cancels.get() shouldBe 1
    }
  }

  for (size <- List(None, Some(4L))) {
    "An interrupted request" should s"withdraw the unstarted response with size $size" in {
      val source = new Source(List("file"))
      val made = scala.concurrent.Promise[zio.http.Response]()
      // Disconnect after handoff. No handler scope can withdraw this body.
      val held = service(source, size).map { app =>
        val inner = app.provideEnvironment(ZEnvironment.empty).toHandler
        Routes.singleton(Handler.fromFunctionZIO[(Path, Request)] { case (_, req) =>
          ZIO.scoped(inner.runZIO(req).flatMap(answer => ZIO.succeed(made.success(answer)) *> ZIO.never))
        })
      }
      run(withServer(held) { port =>
        for {
          _ <- ZIO.attemptBlocking {
            val socket = new java.net.Socket("127.0.0.1", port)
            try {
              socket.getOutputStream.write("GET /file HTTP/1.1\r\nHost: localhost\r\n\r\n".getBytes(US_ASCII))
              socket.getOutputStream.flush()
              scala.concurrent.Await.ready(made.future, scala.concurrent.duration.Duration(5, "s"))
            } finally socket.close()
          }
          response <- ZIO.fromFuture(_ => made.future)
          _ <- ZIO.fromFuture(_ => source.canceled.future)
                 .timeoutFail(new IOException("Request did not withdraw its body"))(Duration.fromSeconds(5))
          late <- response.body.asString.either
          _ <- ZIO.attempt {
            late.left.toOption.get shouldBe an[IllegalStateException]
            source.pulls.get() shouldBe 0
            source.cancels.get() shouldBe 1
          }
        } yield ()
      })
    }
  }

  for ((name, status, aspect) <- List(
    ("replace", 200, HandlerAspect.updateResponse(_ => zio.http.Response.text("replacement"))),
    ("rewrite to 304", 304, HandlerAspect.updateResponse(_.status(Status.Custom(304, "Not Modified")))),
    ("fail", 502, HandlerAspect.patchZIO(_ => ZIO.fail(zio.http.Response.status(Status.BadGateway))))
  )) {
    "The HTTP server" should s"withdraw an unclaimed body when middleware changes the response ($name)" in {
      val source = new Source(List("file"))
      val response = run(withServer(service(source, Some(4L)).map(_ @@ aspect)) { port =>
        for {
          client <- RawHttpConnection.open(port)
          answer <- client.exchange("GET", "/file")
          // Check before client disconnect or server shutdown can release it.
          _ <- ZIO.fromFuture(_ => source.canceled.future)
                 .timeoutFail(new IOException("The server left a discarded response open"))(Duration.fromSeconds(3))
        } yield answer
      })
      response.status shouldBe status
      if (status == 200) response.text shouldBe "replacement"
      if (status == 304) response.header("Content-Length") shouldBe Some("4")
      source.pulls.get() shouldBe 0
      source.cancels.get() shouldBe 1
    }
  }

  for (replace <- List(false, true)) {
    it should s"keep the writer responsible across a nested handler scope (replace=$replace)" in {
      val source = new Source(List("file"))
      val nested = service(source, None).map { app =>
        Routes.singleton(Handler.fromFunctionZIO[(Path, Request)] { case (_, req) =>
          ZIO.scoped(app.toHandler.runZIO(req)).map { reply =>
            if (replace) zio.http.Response.text("replacement") else reply
          }
        })
      }
      val response = run(withServer(nested) { port =>
        RawHttpConnection.open(port).flatMap(_.exchange("GET", "/file"))
      })
      response.text shouldBe (if (replace) "replacement" else "file")
      source.pulls.get() shouldBe (if (replace) 0 else 2)
      source.cancels.get() shouldBe (if (replace) 1 else 0)
    }
  }

  for (provided <- List(false, true)) {
    "A direct handler" should s"hand its response to a single consumer after successful return (provided=$provided)" in {
      val source = new Source(List("file"))
      val (first, again) = run(ZIO.scoped {
        for {
          app <- service(source, None)
          selected = if (provided) app.provideEnvironment(ZEnvironment.empty) else app
          response <- ZIO.scoped(selected.toHandler.runZIO(request))
          first <- response.body.asString
          again <- response.body.asString.either
        } yield (first, again)
      })
      first shouldBe "file"
      again.left.toOption.get shouldBe an[IllegalStateException]
      source.cancels.get() shouldBe 0
      source.pulls.get() shouldBe 2
    }
  }

  "An unread response" should "still cancel if another response ended early in the same request" in {
    val unread = new Source(List("held"))
    val short = new Source(List("abc"))
    val reports = new Reports
    val seen = scala.concurrent.Promise[Either[Throwable, String]]()
    // Catch the short read inside the scope so the failed body cannot trigger scope cleanup.
    val both = for {
      first  <- service(unread, None, reports)
      second <- service(short, Some(4L), reports)
    } yield Routes.singleton(Handler.fromFunctionZIO[(Path, Request)] { case (_, req) =>
      ZIO.scoped(first.toHandler.runZIO(req) *> second.toHandler.runZIO(req).flatMap(_.body.asString).either)
        .flatMap(result => ZIO.succeed(seen.success(result)))
        .as(zio.http.Response.text("done"))
    })
    val result = run(withServer(both) { port =>
      for {
        _      <- RawHttpConnection.open(port).flatMap(_.exchange("GET", "/file"))
        result <- ZIO.fromFuture(_ => seen.future)
        // Check before client disconnect or server shutdown can release it.
        _ <- ZIO.fromFuture(_ => unread.canceled.future)
               .timeoutFail(new IOException("The request left an unread response open"))(Duration.fromSeconds(3))
      } yield result
    })
    result.left.toOption.get shouldBe a[ResponseBoundary.ShortBody]
    reports.errors.size() shouldBe 1
    unread.pulls.get() shouldBe 0
    unread.cancels.get() shouldBe 1
    short.cancels.get() shouldBe 0
  }

  for (length <- List(None, Some(8L))) {
    for (count <- List(1L, 8L)) {
      "A body consumer" should s"release a prefix of $count bytes unless the final piece already confirmed EOF (length=$length)" in {
        val source = new Source(List("abcd", "efgh"))
        val (prefix, repeat) = run(ZIO.scoped {
          for {
            body   <- new ResponseSource(source, silentReporter).body(length, None)
            bytes  <- body.asStream.take(count).runCollect
            second <- body.asString.either
          } yield (bytes, second)
        })
        new String(prefix.toArray, US_ASCII) shouldBe "abcdefgh".take(count.toInt)
        repeat.left.toOption.get shouldBe an[IllegalStateException]
        val confirmed = length.contains(count)
        source.pulls.get() shouldBe (if (confirmed) 3 else if (count == 1) 1 else 2)
        source.cancels.get() shouldBe (if (confirmed) 0 else 1)
      }
    }

    it should s"keep a successful runHead result and report its cleanup failure (length=$length)" in {
      val failed = new IOException("cancel")
      val source = new Source(List("abcd", "efgh"), Some(failed))
      val reports = new Reports
      val first = run(ZIO.scoped {
        new ResponseSource(source, reports).body(length, None).flatMap(_.asStream.runHead)
      })
      first shouldBe Some('a'.toByte)
      reports.errors.toArray.toList shouldBe List(failed)
      source.cancels.get() shouldBe 1
      source.pulls.get() shouldBe 1
    }

    it should s"keep another body's short read separate from its own cleanup (length=$length)" in {
      val first = new Source(List("abcd", "efgh"))
      val short = new Source(List("abc"))
      val reports = new Reports
      val result = run(ZIO.scoped {
        for {
          a <- new ResponseSource(first, reports).body(length, None)
          b <- new ResponseSource(short, reports).body(Some(4L), None)
          _ <- a.asStream.mapZIO(_ => b.asString).runDrain
        } yield ()
      }.either)
      val failure = result.left.toOption.get
      failure shouldBe a[ResponseBoundary.ShortBody]
      reports.errors.toArray.toList shouldBe List(failure)
      first.pulls.get() shouldBe 1
      first.cancels.get() shouldBe 1
      short.cancels.get() shouldBe 0
    }
  }

  for {
    size <- List(None, Some(4L))
    (name, method, status) <- List(
      ("HEAD", Method.HEAD, Response.Status.Ok),
      ("304", Method.GET, Response.Status(304, "Not Modified"))
    )
  } {
    s"A direct $name" should s"release the source before returning only the GET metadata for size $size" in {
      // The server also suppresses HEAD and 304 writes and withdraws unclaimed
      // responses. Neither safeguard is present for a direct caller.
      val source = new Source(List("file"))
      val direct = request.copy(method = method)
      run(ZIO.scoped {
        for {
          app   <- service(source, size, status = status)
          reply <- app.toHandler.runZIO(direct)
          _ = source.cancels.get() shouldBe 1
          body  <- reply.body.asString
        } yield {
          reply.status.code shouldBe status.code
          reply.body.knownContentLength shouldBe size
          body shouldBe empty
        }
      })
      source.pulls.get() shouldBe 0
      source.cancels.get() shouldBe 1
    }
  }

  for (size <- List(None, Some(4L), Some(0L))) {
    "A HEAD request" should s"release the unused source and preserve the next response for size $size" in {
      val source = new Source(List("file"))
      val (head, next) = run(withServer(service(source, size)) { port =>
        for {
          client <- RawHttpConnection.open(port)
          head   <- client.exchange("HEAD", "/file")
          next   <- client.exchange("GET", "/next")
        } yield (head, next)
      })
      head.status shouldBe 200
      head.header("X-Test") shouldBe Some("kept")
      head.header("Content-Length") shouldBe size.map(_.toString)
      head.chunked shouldBe false
      next.text shouldBe "next"
      source.pulls.get() shouldBe 0
      source.cancels.get() shouldBe 1
    }
  }

  for (method <- List("GET", "HEAD")) {
    "An unused body" should s"report failure to cancel once before sending a 500 for $method" in {
      val cause = new IOException("close")
      val reports = new Reports
      val source = new Source(Nil, Some(cause))
      val result = run(withServer(service(source, Some(0L), reports)) { port =>
        RawHttpConnection.open(port).flatMap(_.exchange(method, "/file"))
      })
      result.status shouldBe 500
      reports.errors.toArray.toList shouldBe List(cause)
      source.cancels.get() shouldBe 1
    }
  }

  for (parts <- List(List("abc", "def", "unread"), List("abcd", "extra", "unread"))) {
    "A direct body reader" should s"reject surplus bytes after ${parts.head} without reaching EOF" in {
      val source = new Source(parts)
      val reports = new Reports
      val body = new ResponseSource(source, reports).body(Some(4L), None)
      val result = run(body.flatMap(_.asString).either)
      val error = result.swap.getOrElse(fail(s"Accepted a response with surplus bytes: $result"))
      error shouldBe a[ResponseBoundary.SurplusBody]
      reports.errors.toArray.toList shouldBe List(error)
      source.pulls.get() shouldBe 2
      source.cancels.get() shouldBe 1
    }

    "A response with a surplus" should s"fail visibly on the wire after ${parts.head}" in {
      val source = new Source(parts)
      val reports = new Reports
      val result = run(withServer(service(source, Some(4L), reports)) { port =>
        RawHttpConnection.open(port).flatMap(_.exchange("GET", "/file").either)
      })
      result.left.toOption.get shouldBe a[EOFException]
      source.pulls.get() shouldBe 2
      source.cancels.get() shouldBe 1
      reports.errors.size() shouldBe 1
    }
  }

  "An early EOF" should "close the connection before an incomplete body can borrow bytes from the next response" in {
    val source = new Source(List("abc"))
    val reports = new Reports
    val result = run(withServer(service(source, Some(4L), reports)) { port =>
      RawHttpConnection.open(port).flatMap(_.exchange("GET", "/file").either)
    })
    result.left.toOption.get shouldBe a[EOFException]
    source.pulls.get() shouldBe 2
    reports.errors.size() shouldBe 1
  }
}
