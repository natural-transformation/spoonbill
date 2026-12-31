package spoonbill.zio.http

import java.io.{EOFException, IOException}
import java.nio.charset.StandardCharsets.US_ASCII
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import spoonbill.data.Bytes
import spoonbill.effect.{Reporter, Stream}
import spoonbill.server.HttpResponse
import spoonbill.web.PathAndQuery.{/, Root}
import spoonbill.web.Response
import zio.{Duration, Promise, Task, Unsafe, ZEnvironment, ZIO}
import zio.http.{Path, Request, Server, URL}

final class ZioHttpResponseBoundarySpec extends AnyFlatSpec with Matchers {
  import ZioHttpKeepAliveFixture.*

  private def run[A](program: Task[A]): A =
    Unsafe.unsafe(implicit u => runtime.unsafe.run(program).getOrThrowFiberFailure())

  private final class Source(chunks: List[String], error: Option[Throwable] = None) extends Stream[AppTask, Bytes] {
    val pulls = new AtomicInteger
    val cancels = new AtomicInteger
    def pull(): AppTask[Option[Bytes]] =
      ZIO.succeed(chunks.lift(pulls.getAndIncrement()).map(value => Bytes.wrap(value.getBytes(US_ASCII))))
    def cancel(): AppTask[Unit] =
      ZIO.succeed(cancels.incrementAndGet()) *> error.fold(ZIO.unit)(ZIO.fail(_))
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
    fields: Seq[(String, String)] = Seq("X-Test" -> "kept")
  ) =
    routes(config(http = Some {
      case req if req.pq.asPath == Root / "next" => HttpResponse.ok[AppTask]("next")
      case _ => ZIO.succeed(Response(Response.Status.Ok, source, fields, length))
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

  for (size <- List(None, Some(4L))) {
    "An interrupted request" should s"withdraw the unstarted response with size $size" in {
      val source = new Source(List("file"))
      run(ZIO.scoped {
        for {
          app <- service(source, size)
          ready <- Promise.make[Nothing, zio.http.Response]
          writer <- ZIO.scoped {
            app.toHandler.runZIO(request).flatMap(answer => ready.succeed(answer) *> ZIO.never)
          }.fork
          response <- ready.await
          _ <- writer.interrupt
          late <- response.body.asString.either
          _ <- ZIO.attempt {
            late.left.toOption.get shouldBe an[IllegalStateException]
            source.pulls.get() shouldBe 0
            source.cancels.get() shouldBe 1
          }
        } yield ()
      }.timeoutFail(new IOException("Request did not withdraw its body"))(Duration.fromSeconds(5)))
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

  "An unread response" should "still cancel if another response ended early in the same scope" in {
    val unread = new Source(List("held"))
    val short = new Source(List("abc"))
    val reports = new Reports
    val result = run(ZIO.scoped {
      for {
        first  <- service(unread, None, reports)
        second <- service(short, Some(4L), reports)
        _      <- first.toHandler.runZIO(request)
        reply  <- second.toHandler.runZIO(request)
        body   <- reply.body.asString
      } yield body
    }.either)
    result.left.toOption.get shouldBe a[ResponseBoundary.ShortBody]
    reports.errors.size() shouldBe 1
    unread.pulls.get() shouldBe 0
    unread.cancels.get() shouldBe 1
    short.cancels.get() shouldBe 0
  }

  for (length <- List(None, Some(8L))) {
    for (count <- List(1L, 8L)) {
      "A body consumer" should s"release a successful prefix of $count bytes without waiting for EOF (length=$length)" in {
        val source = new Source(List("abcd", "efgh"))
        val (prefix, repeat) = run(ZIO.scoped {
          for {
            body   <- new ResponseSource(source, silentReporter).body(length)
            bytes  <- body.asStream.take(count).runCollect
            second <- body.asString.either
          } yield (bytes, second)
        })
        new String(prefix.toArray, US_ASCII) shouldBe "abcdefgh".take(count.toInt)
        repeat.left.toOption.get shouldBe an[IllegalStateException]
        source.pulls.get() shouldBe (if (count == 1) 1 else 2)
        source.cancels.get() shouldBe 1
      }
    }

    it should s"keep a successful runHead result and report its cleanup failure (length=$length)" in {
      val failed = new IOException("cancel")
      val source = new Source(List("abcd", "efgh"), Some(failed))
      val reports = new Reports
      val first = run(ZIO.scoped {
        new ResponseSource(source, reports).body(length).flatMap(_.asStream.runHead)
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
          a <- new ResponseSource(first, reports).body(length)
          b <- new ResponseSource(short, reports).body(Some(4L))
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
    "A response with a surplus" should s"send the declared prefix then close after ${parts.head}" in {
      val source = new Source(parts)
      val reports = new Reports
      val (response, next) = run(withServer(service(source, Some(4L), reports)) { port =>
        for {
          client <- RawHttpConnection.open(port)
          first  <- client.exchange("GET", "/file")
          after  <- client.nextByte
        } yield (first, after)
      })
      response.text shouldBe "abcd"
      next shouldBe -1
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
