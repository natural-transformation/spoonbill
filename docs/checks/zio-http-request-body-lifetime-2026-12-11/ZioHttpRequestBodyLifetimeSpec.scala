package spoonbill.zio.http

import java.io.{BufferedInputStream, ByteArrayOutputStream, EOFException}
import java.net.{InetSocketAddress, Socket, SocketTimeoutException}
import java.nio.charset.StandardCharsets.US_ASCII
import java.util.concurrent.atomic.{AtomicInteger, AtomicLong, AtomicReference}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import spoonbill.data.Bytes
import spoonbill.effect.Stream
import spoonbill.server.{HttpRequest, HttpResponse}
import zio.{Duration, Exit, Promise, Scope, Task, Unsafe, ZIO}
import zio.http.{Body, Handler, Path, Request, Response, Routes, Server}
import zio.stream.ZStream
import ZioHttpKeepAliveFixture.{AppTask, effect, runtime}

/** Real loopback-server characterization. No production hooks or modified adapter. */
final class ZioHttpRequestBodyLifetimeSpec extends AnyFlatSpec with Matchers {
  private val small = 16
  private val large = 256 * 1024
  private def run[A](task: Task[A]): A = Unsafe.unsafe { implicit unsafe =>
    runtime.unsafe.run(task).getOrThrowFiberFailure()
  }

  private final class Observed {
    val acquired = new AtomicInteger()
    val released = new AtomicInteger()
    val consumed = new AtomicLong()
    val bodyKind = new AtomicReference[String]("")
    val stream = new AtomicReference[Stream[AppTask, Bytes]]()
  }

  // Use the same scope marker for native and converted readers. The
  // untouched-body cases control for any effect of wrapping the stream.
  private def tracked(body: Body, seen: Observed): ZStream[Any, Throwable, Byte] =
    ZStream.unwrapScoped {
      ZIO.acquireRelease(ZIO.succeed { seen.acquired.incrementAndGet(); () })(_ =>
        ZIO.succeed { seen.released.incrementAndGet(); () }
      ).as(body.asStream)
    }

  private def nonempty(body: Stream[AppTask, Bytes]): Task[Option[Bytes]] =
    body.pull().flatMap {
      case Some(bytes) if bytes.length == 0 => nonempty(body)
      case other => ZIO.succeed(other)
    }

  private def drain(body: Stream[AppTask, Bytes], seen: Observed): Task[Long] =
    body.pull().flatMap {
      case None => ZIO.succeed(seen.consumed.get())
      case Some(bytes) => ZIO.succeed(seen.consumed.addAndGet(bytes.length)) *> drain(body, seen)
    }

  private def routes(mode: String, seen: Observed, instrument: Boolean,
    finished: Promise[Nothing, Exit[Throwable, Long]]): Routes[Any, Response] = {
    val http: PartialFunction[HttpRequest[AppTask], AppTask[HttpResponse[AppTask]]] = {
      case request if request.pq.mkString == "/health" => HttpResponse.ok[AppTask]("ok")
      case request =>
        ZIO.succeed(seen.stream.set(request.body)) *> (mode match {
          case "unread" => HttpResponse.ok[AppTask]("ok")
          case "partial" => nonempty(request.body).flatMap { part =>
            ZIO.succeed(seen.consumed.set(part.fold(0L)(_.length))) *> HttpResponse.ok[AppTask]("ok")
          }
          case "drain" => drain(request.body, seen).onExit(exit => finished.succeed(exit).unit) *>
            HttpResponse.ok[AppTask]("ok")
        })
    }
    val app = ZioHttpKeepAliveFixture.routes(ZioHttpKeepAliveFixture.config(http = Some(http))).toHandler
    Routes.singleton(Handler.fromFunctionZIO[(Path, Request)] { case (_, request) =>
      if (request.method == zio.http.Method.POST) {
        seen.bodyKind.set(request.body.getClass.getSimpleName)
        val body = if (instrument) Body.fromStream(tracked(request.body, seen), request.body.knownContentLength.get)
          else request.body
        ZIO.scoped(app.runZIO(request.copy(body = body)))
      } else ZIO.scoped(app.runZIO(request))
    })
  }

  private def withServer[A](app: Routes[Any, Response], streaming: Boolean)(
    use: Int => ZIO[Scope, Throwable, A]
  ): Task[A] = ZIO.scoped(Server.install(app).flatMap(use))
    .provide(Server.defaultWith { config =>
      val local = config.binding("127.0.0.1", 0).gracefulShutdownTimeout(Duration.fromSeconds(1))
      if (streaming) local.enableRequestStreaming else local
    }).timeoutFail(new RuntimeException("Investigation exceeded 15 seconds"))(Duration.fromSeconds(15))

  private final class Wire(val socket: Socket) {
    private val input = new BufferedInputStream(socket.getInputStream)
    def send(text: String): Task[Unit] = send(text.getBytes(US_ASCII))
    def send(bytes: Array[Byte]): Task[Unit] = ZIO.attemptBlocking {
      socket.getOutputStream.write(bytes)
      socket.getOutputStream.flush()
    }
    def postHead(size: Int): Task[Unit] =
      send(s"POST /probe HTTP/1.1\r\nHost: localhost\r\nContent-Length: $size\r\n\r\n")
    // In a staged upload the handler must respond before the rest is sent.
    def post(size: Int, staged: Boolean): Task[Int] =
      postHead(size) *> send(Array.fill[Byte](if (staged) small else size)(65)) *> response()
    def sendRemainder(): Task[Unit] = send(Array.fill[Byte](large - small)(65))
    def checkReuse(): Task[Either[Throwable, Int]] =
      send("GET /health HTTP/1.1\r\nHost: localhost\r\n\r\n") *> response(500).either
    private def line(): String = {
      val out = new ByteArrayOutputStream()
      var previous = -1
      var next = input.read()
      while (!(previous == 13 && next == 10)) {
        if (next < 0) throw new EOFException("Connection ended inside response")
        if (previous >= 0) out.write(previous)
        previous = next
        next = input.read()
      }
      out.toString(US_ASCII)
    }
    def response(timeout: Int = 2000): Task[Int] = ZIO.attemptBlocking {
      socket.setSoTimeout(timeout)
      val status = line().split(' ')(1).toInt
      val headers = Iterator.continually(line()).takeWhile(_.nonEmpty).toVector
      require(!headers.exists(_.toLowerCase.startsWith("transfer-encoding:")), "Probe expects fixed-length responses")
      val length = headers.find(_.toLowerCase.startsWith("content-length:"))
        .map(_.split(":", 2)(1).trim.toInt).getOrElse(throw new IllegalStateException("Response has no length"))
      val bytes = input.readNBytes(length)
      require(bytes.length == length, "Truncated response")
      status
    }
    def close: Task[Unit] = ZIO.attemptBlocking(socket.close())
  }

  private def open(port: Int): ZIO[Scope, Throwable, Wire] = ZIO.acquireRelease(ZIO.attemptBlocking {
    val socket = new Socket()
    socket.setSoTimeout(2000)
    socket.connect(new InetSocketAddress("127.0.0.1", port), 2000)
    new Wire(socket)
  })(_.close.ignore)

  for {
    streaming <- List(false, true)
    size <- List(small, large)
    mode <- List("unread", "partial", "drain")
    instrument <- List(false, true)
  } {
    s"A ${if (streaming) "streaming" else "default"} $size-byte request ($mode, observed=$instrument)" should
      "record response, reuse and release" in {
        val seen = new Observed
        val result = run(for {
          finished <- Promise.make[Nothing, Exit[Throwable, Long]]
          result <- withServer(routes(mode, seen, instrument, finished), streaming) { port =>
            for {
              wire <- open(port)
              staged = streaming && size == large && mode != "drain"
              status <- wire.post(size, staged)
              beforeCancel = (seen.acquired.get(), seen.released.get(), seen.consumed.get())
              _ <- ZIO.when(staged)(wire.sendRemainder())
              health <- wire.checkReuse()
              held = seen.released.get()
              resumed <- health match {
                case Left(_: SocketTimeoutException) =>
                  drain(seen.stream.get(), seen)
                    .timeoutFail(new RuntimeException("Drain did not finish"))(Duration.fromSeconds(3)) *>
                    wire.response().map(Some(_))
                case _ => ZIO.none
              }
              _ <- ZIO.foreachDiscard(Option(seen.stream.get()))(_.cancel())
              afterCancel = seen.released.get()
              _ <- wire.close
            } yield (status, beforeCancel, health, held, resumed, afterCancel)
          }
        } yield result)
        val (status, before, health, held, resumed, after) = result
        val reuse = health.fold(_.getClass.getSimpleName, _.toString)
        println(s"BODY streaming=$streaming size=$size mode=$mode instrument=$instrument kind=${seen.bodyKind.get()} status=$status acquired=${before._1} released=${before._2} consumed=${before._3} reuse=$reuse releasedBeforeCleanup=$held afterDrain=$resumed releasedAfterCleanup=$after")
        if (!streaming && size == large) status shouldBe 413
        else status shouldBe 200
        if (status == 200 && instrument && mode == "partial") {
          before._1 shouldBe 1
          before._2 shouldBe 0
          held shouldBe 0
          after shouldBe 1
        }
        if (streaming && size == large && mode != "drain") {
          health.left.toOption.get shouldBe a[SocketTimeoutException]
          resumed shouldBe Some(200)
          seen.consumed.get() shouldBe size
          if (mode == "partial") before._3 shouldBe small
        } else health shouldBe Right(200)
        if (instrument && mode == "unread") before._1 shouldBe 0
        if (status == 200 && mode == "drain") {
          before._3 shouldBe size
          if (instrument) before._2 shouldBe 1
        }
        health.left.foreach(error => error shouldBe a[SocketTimeoutException])
      }
  }

  for (mode <- List("unread", "partial", "drain"); instrument <- List(false, true)) {
    s"A native streaming $large-byte request ($mode, observed=$instrument)" should
      "check reuse without converting the body to a Spoonbill stream" in {
        val seen = new Observed
        val app = Routes.singleton(Handler.fromFunctionZIO[(Path, Request)] { case (_, request) =>
          if (request.method == zio.http.Method.POST) {
            def bytes = if (instrument) tracked(request.body, seen) else request.body.asStream
            val read = mode match {
              case "unread"  => ZIO.succeed(0L)
              case "partial" => bytes.take(small.toLong).runCount
              case "drain"   => bytes.runCount
            }
            read.map { count =>
              seen.consumed.set(count)
              Response.text("ok")
            }.orDie
          } else ZIO.succeed(Response.text("ok"))
        })
        val staged = mode != "drain"
        val (status, consumed, acquired, released, health) = run(withServer(app, streaming = true) { port =>
          for {
            wire <- open(port)
            status <- wire.post(large, staged)
            // Sample before sending more bytes, closing the socket or stopping the server.
            consumed = seen.consumed.get()
            acquired = seen.acquired.get()
            released = seen.released.get()
            _ <- ZIO.when(staged)(wire.sendRemainder())
            health <- wire.checkReuse()
          } yield (status, consumed, acquired, released, health)
        })
        val reuse = health.fold(_.getClass.getSimpleName, _.toString)
        println(s"NATIVE-BODY mode=$mode instrument=$instrument status=$status consumed=$consumed acquired=$acquired released=$released reuse=$reuse")
        status shouldBe 200
        consumed shouldBe (mode match {
          case "unread"  => 0L
          case "partial" => small.toLong
          case "drain"   => large.toLong
        })
        val acquisitions = if (instrument && mode != "unread") 1 else 0
        acquired shouldBe acquisitions
        released shouldBe acquisitions
        if (staged) health.left.toOption.get shouldBe a[SocketTimeoutException]
        else health shouldBe Right(200)
      }
  }

  for (instrument <- List(false, true)) {
    s"A client disconnecting mid-body (observed=$instrument)" should "record the reading handler's exit" in {
      val seen = new Observed
      val (exit, beforeCancel, afterCancel) = run(for {
        finished <- Promise.make[Nothing, Exit[Throwable, Long]]
        exit <- withServer(routes("drain", seen, instrument, finished), streaming = true) { port =>
          for {
            wire <- open(port)
            _ <- wire.postHead(large)
            _ <- wire.send(Array.fill[Byte](small)(65))
            _ <- ZIO.succeed(seen.consumed.get()).repeatUntil(_ == small)
              .timeoutFail(new RuntimeException("Handler did not consume prefix"))(Duration.fromSeconds(3))
            _ <- wire.close
            result <- finished.await.timeoutFail(new RuntimeException("Handler did not finish on disconnect"))(Duration.fromSeconds(3))
            before = seen.released.get()
            _ <- seen.stream.get().cancel()
            after = seen.released.get()
          } yield (result, before, after)
        }
      } yield exit)
      println(s"DISCONNECT instrument=$instrument consumed=${seen.consumed.get()} acquired=${seen.acquired.get()} released=$beforeCancel interrupted=${exit.isInterrupted} failures=${exit.causeOption.toList.flatMap(_.failures).map(_.getClass.getSimpleName)} releasedAfterCancel=$afterCancel")
      exit.isInterrupted shouldBe true
      seen.consumed.get() shouldBe small
      if (instrument) {
        beforeCancel shouldBe 0
        afterCancel shouldBe 1
      }
    }
  }

  for (mode <- List("unread", "partial"); instrument <- List(false, true)) {
    s"Cancelling a large $mode body (observed=$instrument)" should "distinguish scope cleanup from connection recovery" in {
      val seen = new Observed
      val result = run(for {
        finished <- Promise.make[Nothing, Exit[Throwable, Long]]
        result <- withServer(routes(mode, seen, instrument, finished), streaming = true) { port =>
          for {
            wire <- open(port)
            status <- wire.post(large, staged = true)
            _ <- wire.sendRemainder()
            _ <- seen.stream.get().cancel()
            health <- wire.checkReuse()
          } yield (status, health)
        }
      } yield result)
      println(s"CANCEL mode=$mode instrument=$instrument status=${result._1} consumed=${seen.consumed.get()} acquired=${seen.acquired.get()} released=${seen.released.get()} reuse=${result._2.fold(_.getClass.getSimpleName, _.toString)}")
      result._1 shouldBe 200
      result._2.left.toOption.get shouldBe a[SocketTimeoutException]
      if (instrument && mode == "partial") seen.released.get() shouldBe 1
    }
  }

  "A native ZIO HTTP reader" should "close its stream scope when the client disconnects" in {
    val seen = new Observed
    val exit = run(for {
      finished <- Promise.make[Nothing, Exit[Throwable, Long]]
      app = Routes.singleton(Handler.fromFunctionZIO[(Path, Request)] { case (_, request) =>
        tracked(request.body, seen).tap(_ => ZIO.succeed(seen.consumed.incrementAndGet()))
          .runCount.onExit(exit => finished.succeed(exit).unit).as(Response.text("ok")).orDie
      })
      exit <- withServer(app, streaming = true) { port =>
        for {
          wire <- open(port)
          _ <- wire.postHead(large)
          _ <- wire.send(Array.fill[Byte](small)(65))
          _ <- ZIO.succeed(seen.consumed.get()).repeatUntil(_ == small)
            .timeoutFail(new RuntimeException("Native handler did not consume prefix"))(Duration.fromSeconds(3))
          _ <- wire.close
          result <- finished.await.timeoutFail(new RuntimeException("Native handler did not finish"))(Duration.fromSeconds(3))
        } yield result
      }
    } yield exit)
    println(s"NATIVE consumed=${seen.consumed.get()} acquired=${seen.acquired.get()} released=${seen.released.get()} interrupted=${exit.isInterrupted}")
    exit.isSuccess shouldBe false
    seen.consumed.get() shouldBe small
    seen.released.get() shouldBe 1
  }
}
