package spoonbill.reactivestreams

import java.net.{Socket, SocketException, SocketTimeoutException}
import java.nio.charset.StandardCharsets.US_ASCII
import java.util.concurrent.atomic.AtomicInteger
import org.scalatest.funsuite.AnyFunSuite
import scala.concurrent.{Await, ExecutionContext, Future, Promise, TimeoutException}
import scala.concurrent.duration.*
import scala.util.Using
import spoonbill.data.Bytes
import spoonbill.effect.Stream
import spoonbill.server.*
import spoonbill.web.Response

/** TCP tests of the two owned listeners. No retries by a client or proxy. */
abstract class ActorConnectionContract extends AnyFunSuite {
  private given ExecutionContext = ExecutionContext.global
  protected def await[A](future: Future[A]): A = Await.result(future, 15.seconds)
  protected type Handler = HttpRequest[Future] => Future[HttpResponse[Future]]
  protected type Upgrade = WebSocketRequest[Future] => Future[WebSocketResponse[Future]]
  protected def run(
    service: ManagedSpoonbillService[Future],
    settings: String,
    strict: Option[Array[Byte]],
    budget: Option[Int]
  )(check: (ActorHttpBinding, () => Future[?]) => Unit): Unit

  private def serve(
    handle: Handler,
    settings: String = "",
    upgrade: Upgrade = _ => Future.failed(new IllegalStateException("unexpected upgrade")),
    strict: Option[Array[Byte]] = None,
    budget: Option[Int] = None
  )(check: (ActorHttpBinding, () => Future[?]) => Unit): Unit = {
    val service = new ManagedSpoonbillService[Future] {
      private val stopped = Promise[Unit]()
      def started = Future.unit
      def termination = stopped.future
      def isReady = !termination.isCompleted
      def close(): Unit = { stopped.trySuccess(()); () }
      val service = new SpoonbillService[Future] {
        def http(request: HttpRequest[Future]) = handle(request)
        def ws(request: WebSocketRequest[Future]) = upgrade(request)
      }
    }
    run(service, settings, strict, budget)(check)
  }

  private def socket[A](binding: ActorHttpBinding)(test: Socket => A): A = Using.resource(new Socket()) { s =>
    s.setReceiveBufferSize(65536)
    s.setSoTimeout(10000)
    s.connect(binding.localAddress)
    test(s)
  }

  private def send(s: Socket, text: String): Unit = s.getOutputStream.write(text.getBytes(US_ASCII))
  private def get(path: String = "/source") = s"GET $path HTTP/1.1\r\nHost: localhost\r\n\r\n"
  private def headers(s: Socket): String = {
    val result = new StringBuilder
    while (!result.endsWith("\r\n\r\n") && result.length < 8192) {
      val c = s.getInputStream.read()
      assert(c >= 0, s"Early EOF after $result")
      result.append(c.toChar)
    }
    result.toString
  }

  private def reply(stream: Stream[Future, Bytes], length: Long = 3): HttpResponse[Future] =
    Response(Response.Status.Ok, stream, HttpResponse.defaultHeaders, Some(length))

  private final class Body(cleanup: Future[Unit] = Future.unit, eof: Future[Option[Bytes]] = Future.successful(None))
    extends Stream[Future, Bytes] {
    val pulls = new AtomicInteger
    val cancels = new AtomicInteger
    val canceled = Promise[Unit]()
    def pull(): Future[Option[Bytes]] =
      if (pulls.incrementAndGet() == 1) Future.successful(Some(Bytes.wrap("abc".getBytes(US_ASCII))))
      else eof
    def cancel(): Future[Unit] = {
      cancels.incrementAndGet()
      canceled.trySuccess(())
      cleanup
    }
  }

  test("a failed HTTP/1.0 close-delimited transfer resets the socket after the first piece") {
    val tail = Promise[Option[Bytes]]()
    val body = new Body(eof = tail.future)
    serve(_ => Future.successful(Response(Response.Status.Ok, body, HttpResponse.defaultHeaders, None))) { (binding, _) =>
      socket(binding) { s =>
        send(s, "GET /source HTTP/1.0\r\nHost: localhost\r\n\r\n")
        val response = headers(s)
        assert(response.contains(" 200 "))
        assert(!response.toLowerCase.contains("content-length:") && !response.toLowerCase.contains("transfer-encoding:"))
        assert(new String(s.getInputStream.readNBytes(3), US_ASCII) == "abc")
        tail.failure(new java.io.IOException("disk"))
        intercept[SocketException](s.getInputStream.read())
        await(body.canceled.future)
        assert(body.cancels.get() == 1)
      }
    }
  }

  test("a full listener waits for a socket credit and then serves a queued request") {
    val requests = new AtomicInteger
    serve(_ => { requests.incrementAndGet(); Future.successful(reply(new Body())) }, "max-connections=1") { (binding, _) =>
      socket(binding) { first =>
        send(first, get())
        assert(headers(first).startsWith("HTTP/1.1 200"))
        assert(new String(first.getInputStream.readNBytes(3), US_ASCII) == "abc")
        socket(binding) { queued =>
          send(queued, get())
          queued.setSoTimeout(500)
          intercept[SocketTimeoutException](queued.getInputStream.read())
          assert(requests.get() == 1)
          first.close()
          queued.setSoTimeout(5000)
          assert(headers(queued).startsWith("HTTP/1.1 200"))
          assert(new String(queued.getInputStream.readNBytes(3), US_ASCII) == "abc")
          assert(requests.get() == 2)
        }
      }
    }
  }

  for (chunked <- Seq(false, true)) test(s"completed uploads return the invocation credit (chunked=$chunked)") {
    val entered = Vector.fill(4)(Promise[Unit]())
    val count = new AtomicInteger
    serve(req => {
      entered(count.getAndIncrement()).success(())
      req.body.fold(Bytes.empty)(_ ++ _).map { bytes =>
        assert(bytes.asAsciiString == "body")
        reply(new Body())
      }
    }, budget = Some(2)) { (binding, _) =>
      socket(binding) { s =>
        entered.foreach { started =>
          val framing = if (chunked) "Transfer-Encoding: chunked" else "Content-Length: 4"
          send(s, s"POST /upload HTTP/1.1\r\nHost: localhost\r\n$framing\r\n\r\n")
          // Hold the final bytes until dispatch to force a streamed entity.
          send(s, if (chunked) "2\r\nbo\r\n" else "bo")
          await(started.future)
          send(s, if (chunked) "2\r\ndy\r\n0\r\n\r\n" else "dy")
          assert(headers(s).startsWith("HTTP/1.1 200"))
          assert(new String(s.getInputStream.readNBytes(3), US_ASCII) == "abc")
        }
      }
    }
  }

  test("terminating the actor system ends a borrowed listener without explicit unbind") {
    serve(_ => Future.successful(reply(new Body()))) { (binding, stop) =>
      await(stop())
      await(binding.whenTerminated)
    }
  }

  test("HEAD cleanups cannot accumulate without bound on a persistent connection") {
    val cleanup = Promise[Unit]()
    val bodies = Vector.fill(2)(new Body(cleanup.future, Future.never))
    val count = new AtomicInteger
    serve(_ => Future.successful(reply(bodies(count.getAndIncrement()))), budget = Some(2)) { (binding, _) =>
      try socket(binding) { s =>
        bodies.foreach { source =>
          send(s, "HEAD /source HTTP/1.1\r\nHost: localhost\r\n\r\n")
          assert(headers(s).startsWith("HTTP/1.1 200"))
          await(source.canceled.future)
        }
        send(s, get())
        val refused = headers(s)
        assert(refused.startsWith("HTTP/1.1 503") && refused.toLowerCase.contains("connection: close"))
        assert(count.get() == bodies.size)
        val stopped = binding.terminate(5.seconds)
        assert(!stopped.isCompleted)
        cleanup.success(())
        await(stopped)
        assert(bodies.forall(_.cancels.get() == 1))
      } finally cleanup.trySuccess(())
    }
  }

  test("an answer after timeout is released without subscription and drain waits for its cleanup") {
    val held = Promise[HttpResponse[Future]]()
    val cleanup = Promise[Unit]()
    val body = new Body(cleanup.future)
    serve(_ => held.future, "request-timeout=500ms") { (binding, _) =>
      socket(binding) { s =>
        send(s, get())
        assert(headers(s).startsWith("HTTP/1.1 503"))
        held.success(reply(body))
        await(body.canceled.future)
        val stopped = binding.terminate(5.seconds)
        assert(!stopped.isCompleted)
        cleanup.success(())
        await(stopped)
        assert(body.cancels.get() == 1 && body.pulls.get() == 0)
      }
    }
  }

  test("hard termination does not forget a running route or duplicate a late release") {
    val entered = Promise[Unit]()
    val held = Promise[HttpResponse[Future]]()
    val body = new Body()
    serve(_ => { entered.success(()); held.future }) { (binding, _) =>
      socket(binding) { s =>
        send(s, get())
        await(entered.future)
        intercept[TimeoutException](await(binding.terminate(100.millis)))
        assert(!binding.whenTerminated.isCompleted)
        held.success(reply(body))
        await(binding.terminate(5.seconds))
        assert(body.cancels.get() == 1 && body.pulls.get() == 0)
      }
    }
  }

  for (bodyless <- Seq(false, true)) test(s"a late answer is released even after actor termination (bodyless=$bodyless)") {
    val entered = Promise[Unit]()
    val held = Promise[HttpResponse[Future]]()
    val body = new Body()
    serve(_ => { entered.success(()); held.future }) { (binding, stop) =>
      socket(binding) { s =>
        send(s, get())
        await(entered.future)
        intercept[TimeoutException](await(binding.terminate(100.millis)))
        await(stop())
        val response = if (bodyless) reply(body).copy(status = Response.Status(204, "No Content")) else reply(body)
        held.success(response)
        await(binding.terminate(3.seconds))
        assert(body.cancels.get() == 1 && body.pulls.get() == 0)
      }
    }
  }

  test("a reset behind a route releases the answer and returns the TCP slot before late cleanup") {
    val entered = Promise[Unit]()
    val held = Promise[HttpResponse[Future]]()
    val cleanup = Promise[Unit]()
    val body = new Body(cleanup.future)
    serve(req => if (req.pq.mkString == "/later") Future.successful(reply(new Body()))
      else { entered.success(()); held.future }, "max-connections=1") { (binding, _) =>
      socket(binding) { s =>
        send(s, get())
        await(entered.future)
        s.setSoLinger(true, 0)
      }
      socket(binding) { s =>
        // The second request proves the first TCP connection closed.
        send(s, get("/later"))
        assert(headers(s).startsWith("HTTP/1.1 200"))
        held.success(reply(body))
        await(body.canceled.future)
        assert(body.cancels.get() == 1 && body.pulls.get() == 0)
        cleanup.success(())
      }
      await(binding.terminate(5.seconds))
    }
  }

  test("a hold on a claimed response cannot keep the hard shutdown deadline from closing its socket") {
    val pulling = Promise[Unit]()
    val canceled = Promise[Unit]()
    val cleanup = Promise[Unit]()
    val stream = new Stream[Future, Bytes] {
      def pull(): Future[Option[Bytes]] = { pulling.success(()); Future.never }
      def cancel(): Future[Unit] = { canceled.success(()); cleanup.future }
    }
    serve(_ => Future.successful(reply(stream))) { (binding, _) =>
      socket(binding) { s =>
        send(s, get())
        await(pulling.future)
        intercept[TimeoutException](await(binding.terminate(100.millis)))
        await(canceled.future)
        assert(!binding.whenTerminated.isCompleted)
        cleanup.success(())
        await(binding.terminate(3.seconds))
      }
    }
  }

  test("a half-close behind a strict predecessor preserves both replies through actor termination") {
    val first = Array.tabulate[Byte](16 << 20)(_.toByte)
    val second = new Body()
    val queued = Promise[Unit]()
    serve(_ => { queued.success(()); Future.successful(reply(second)) },
      "stream-cancellation-delay=0s", strict = Some(first)) { (binding, stop) =>
      socket(binding) { s =>
        send(s, get("/strict") + get())
        await(queued.future)
        s.shutdownOutput()
        val end = binding.terminate(12.seconds).flatMap(_ => stop())
        assert(headers(s).startsWith("HTTP/1.1 200"))
        assert(s.getInputStream.readNBytes(first.length).sameElements(first))
        assert(headers(s).startsWith("HTTP/1.1 200"))
        assert(new String(s.getInputStream.readNBytes(3), US_ASCII) == "abc")
        await(end)
        assert(second.cancels.get() == 0)
      }
    }
  }

  test("a slow half-closed client keeps the writer through the last socket write") {
    val piece = Array.tabulate[Byte](512 * 1024)(_.toByte)
    val chunks = 12
    val next = new AtomicInteger
    val body = new Stream[Future, Bytes] {
      def pull(): Future[Option[Bytes]] =
        Future.successful(Option.when(next.getAndIncrement() < chunks)(Bytes.wrap(piece)))
      def cancel(): Future[Unit] = fail("premature cancellation")
    }
    serve(_ => Future.successful(reply(body, piece.length.toLong * chunks))) { (binding, stop) =>
      socket(binding) { s =>
        send(s, get())
        s.shutdownOutput()
        assert(headers(s).startsWith("HTTP/1.1 200"))
        val end = binding.terminate(12.seconds).flatMap(_ => stop())
        for (_ <- 0 until chunks) {
          Thread.sleep(25)
          assert(s.getInputStream.readNBytes(piece.length).sameElements(piece))
        }
        await(end)
        assert(next.get() == chunks + 1)
      }
    }
  }

  test("a queued source survives half-close while the first source has sent all its bytes but has not ended") {
    val eof = Promise[Option[Bytes]]()
    val first = new Body(eof = eof.future)
    val second = new Body()
    val queued = Promise[Unit]()
    serve(req => if (req.pq.mkString == "/first") Future.successful(reply(first))
      else { queued.success(()); Future.successful(reply(second)) }, "stream-cancellation-delay=0s") { (binding, _) =>
      socket(binding) { s =>
        send(s, get("/first") + get())
        await(queued.future)
        s.shutdownOutput()
        val end = binding.terminate(5.seconds)
        eof.success(None)
        for (_ <- 1 to 2) {
          assert(headers(s).startsWith("HTTP/1.1 200"))
          assert(new String(s.getInputStream.readNBytes(3), US_ASCII) == "abc")
        }
        await(end)
        assert(first.cancels.get() == 0 && second.cancels.get() == 0)
      }
    }
  }

  for (chunked <- Seq(false, true)) test(s"drain preserves an upload used as the response (chunked=$chunked)") {
    serve(req => Future.successful(reply(req.body, 16))) { (binding, _) =>
      socket(binding) { s =>
        val framing = if (chunked) "Transfer-Encoding: chunked" else "Content-Length: 16"
        send(s, s"POST /echo HTTP/1.1\r\nHost: localhost\r\n$framing\r\n\r\n")
        send(s, if (chunked) "8\r\nfirst...\r\n" else "first...")
        assert(headers(s).startsWith("HTTP/1.1 200"))
        assert(new String(s.getInputStream.readNBytes(8), US_ASCII) == "first...")
        val stopping = binding.terminate(5.seconds)
        send(s, if (chunked) "8\r\n..second\r\n0\r\n\r\n" else "..second")
        assert(new String(s.getInputStream.readNBytes(8), US_ASCII) == "..second")
        await(stopping)
      }
    }
  }

  for (method <- Seq("POST", "GET")) test(s"early reply to an ignored $method upload closes without waiting for more input") {
    val size = 1024 * 1024
    serve(_ => Future.successful(reply(new Body()))) { (binding, _) =>
      socket(binding) { s =>
        send(s, s"$method /upload HTTP/1.1\r\nHost: localhost\r\nContent-Length: $size\r\n\r\npartial")
        val head = headers(s)
        assert(head.startsWith("HTTP/1.1 200") && head.toLowerCase.contains("connection: close"))
        assert(new String(s.getInputStream.readNBytes(3), US_ASCII) == "abc")
        assert(s.getInputStream.read() == -1)
        await(binding.terminate(3.seconds))
      }
    }
  }

  test("a surplus after the final piece cannot complete the declared response") {
    val source = new Body(eof = Future.successful(Some(Bytes.wrap(Array[Byte](1)))))
    serve(_ => Future.successful(reply(source))) { (binding, _) =>
      socket(binding) { s =>
        send(s, get())
        try assert(!new String(s.getInputStream.readAllBytes(), US_ASCII).contains("\r\n\r\nabc"))
        catch { case _: SocketException => () }
        await(source.canceled.future)
        await(binding.terminate(5.seconds))
        assert(source.cancels.get() == 1 && source.pulls.get() == 2)
      }
    }
  }

  test("a closing first response cannot retain a later answer that the host skips") {
    val tail = Promise[Option[Bytes]]()
    val first = new Body(eof = tail.future)
    val later = new Body()
    val calls = new AtomicInteger
    serve { _ =>
      if (calls.incrementAndGet() == 1) Future.successful(reply(first))
      else Future.successful(reply(later))
    } { (binding, _) =>
      socket(binding) { s =>
        send(s, "GET /first HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n" + get())
        s.shutdownOutput()
        assert(headers(s).startsWith("HTTP/1.1 200"))
        tail.success(None)
        assert(new String(s.getInputStream.readAllBytes(), US_ASCII) == "abc")
        await(binding.terminate(5.seconds))
        assert(first.cancels.get() == 0 && later.pulls.get() == 0)
        assert(later.cancels.get() == calls.get() - 1)
      }
    }
  }

  test("a stop during a body and a second route preserves both and refuses another request") {
    val eof = Promise[Option[Bytes]]()
    val first = new Body(eof = eof.future)
    val second = Promise[HttpResponse[Future]]()
    val queued = Promise[Unit]()
    val calls = new AtomicInteger
    serve { _ =>
      calls.incrementAndGet() match {
        case 1 => Future.successful(reply(first))
        case 2 => queued.success(()); second.future
        case _ => fail("late request reached service")
      }
    } { (binding, _) =>
      socket(binding) { s =>
        send(s, get() + get() + get())
        await(queued.future)
        val stopped = binding.terminate(5.seconds)
        second.success(Response(Response.Status(204, "No Content"), new Body(), Seq.empty, None))
        eof.success(None)
        assert(headers(s).startsWith("HTTP/1.1 200"))
        assert(new String(s.getInputStream.readNBytes(3), US_ASCII) == "abc")
        assert(headers(s).startsWith("HTTP/1.1 204"))
        val rest = new String(s.getInputStream.readAllBytes(), US_ASCII)
        assert(rest.isEmpty || rest.startsWith("HTTP/1.1 503"))
        await(stopped)
        assert(calls.get() == 2 && first.cancels.get() == 0)
      }
    }
  }

  test("an idle timeout returns a slot and remote address settings are preserved") {
    serve(_ => Future.successful(reply(new Body())),
      "max-connections=1, idle-timeout=750ms, remote-address-attribute=on") { (binding, _) =>
      socket(binding) { idle =>
        try assert(idle.getInputStream.read() == -1)
        catch { case _: SocketException => () }
      }
      socket(binding) { next =>
        send(next, get("/check-address"))
        assert(headers(next).startsWith("HTTP/1.1 200"))
      }
    }
  }

  test("an upgrade admitted before input drain can attach and retains the socket until release") {
    val entered = Promise[Unit]()
    val upgrade = Promise[WebSocketResponse[Future]]()
    val release = Promise[Unit]()
    val released = Promise[Unit]()
    val eof = Promise[Option[Bytes]]()
    serve(_ => fail("ordinary route"), upgrade = _ => { entered.success(()); upgrade.future }) { (binding, _) =>
      socket(binding) { s =>
        send(s, "GET /ws HTTP/1.1\r\nHost: localhost\r\nConnection: Upgrade\r\nUpgrade: websocket\r\n" +
          "Sec-WebSocket-Version: 13\r\nSec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\nSec-WebSocket-Protocol: json\r\n\r\n")
        await(entered.future)
        val stopped = binding.terminate(10.seconds)
        upgrade.success(WebSocketResponse.Duplex(new Body(eof = eof.future), "json", () => {
          released.trySuccess(())
          release.future
        }))
        assert(headers(s).startsWith("HTTP/1.1 101"))
        assert(s.getInputStream.read() == 0x82)
        s.setSoLinger(true, 0)
        s.close()
        await(released.future)
        assert(!stopped.isCompleted)
        release.success(())
        await(stopped)
      }
    }
  }
}
