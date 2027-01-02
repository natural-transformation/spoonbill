package spoonbill.http

import java.io.IOException
import java.net.{InetSocketAddress, Socket}
import java.nio.charset.StandardCharsets.US_ASCII
import java.util.concurrent.{CancellationException, ConcurrentLinkedQueue, TimeoutException}
import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.concurrent.{Await, ExecutionContext, Future, Promise}
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*
import spoonbill.data.Bytes
import spoonbill.effect.{Effect, Stream, StreamOpeningException}
import spoonbill.http.io.ServerSocket.ServerSocketHandler
import spoonbill.web.{Response, ResponseRefused}

final class ResponseCommitmentSpec extends AnyFlatSpec with Matchers {
  private given Effect[Future] = Effect.futureEffect

  private def await[A](future: Future[A]): A = Await.result(future, 5.seconds)
  private def data(s: String) = Bytes.wrap(s.getBytes(US_ASCII))
  private val rejection = "HTTP/1.0 500 Internal Server Error\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"

  private final class Source(
    next: Int => Future[Option[Bytes]],
    cleanup: () => Future[Unit] = () => Future.unit
  )(using Effect[Future]) extends Stream[Future, Bytes] {
    val pulls = new AtomicInteger
    val cancels = new AtomicInteger
    val canceled = Promise[Unit]()
    def pull(): Future[Option[Bytes]] = next(pulls.getAndIncrement())
    def cancel(): Future[Unit] = {
      cancels.incrementAndGet()
      canceled.trySuccess(())
      cleanup()
    }
  }

  private def exchange(
    body: Stream[Future, Bytes],
    max: Int = 8192,
    timeout: FiniteDuration = 3.seconds,
    version: String = "1.0",
    length: Option[Long] = None,
    requestBody: String = "",
    selected: Effect[Future] = Effect.futureEffect
  )(check: (String, ServerSocketHandler[Future]) => Unit): List[Throwable] = {
    given Effect[Future] = selected
    val errors = new ConcurrentLinkedQueue[Throwable]()
    given ExecutionContext = new ExecutionContext {
      def execute(runnable: Runnable): Unit = ExecutionContext.global.execute(runnable)
      def reportFailure(cause: Throwable): Unit = {
        errors.add(cause)
        throw new IllegalStateException("reporter failed")
      }
    }
    val server = await(HttpServer[Future, Bytes](new InetSocketAddress("127.0.0.1", 0), gracefulShutdown = true,
      maxHttp10ResponseBytes = max, http10ResponseTimeout = timeout, requestBodyTimeout = 500.millis) { _ =>
      Future.successful(Response(Response.Status.Ok, body, List("X-Export" -> "yes"), length))
    })
    val client = new Socket()
    try {
      client.connect(server.localAddress, 3000)
      client.setSoTimeout(5000)
      client.getOutputStream.write(s"GET / HTTP/$version\r\nConnection: close\r\n$requestBody\r\n".getBytes(US_ASCII))
      val wire = new String(client.getInputStream.readAllBytes(), US_ASCII)
      await(server.stopServingRequests())
      check(wire, server)
      // A failure after commitment is preserved as the connection result.
      Await.ready(server.awaitShutdown(), 5.seconds)
      errors.asScala.toList
    } finally {
      client.close()
      await(server.stopServingRequests())
    }
  }

  for (first <- List("", "already read")) {
    "An unsized HTTP/1.0 response" should s"reject failure after ${first.length} bytes before cleanup" in {
      val error = new IOException("read")
      val release = Promise[Unit]()
      val body = new Source(n => if (n == 0) Future.successful(Some(data(first))) else Future.failed(error),
        () => release.future)
      val errors = try exchange(body) { (wire, server) =>
        wire shouldBe rejection
        await(body.canceled.future)
        server.awaitShutdown().isCompleted shouldBe false
        release.success(())
      } finally release.trySuccess(())
      errors shouldBe List(error)
      body.cancels.get() shouldBe 1
    }
  }

  it should "use the measured size at the exact limit, with no second pull after EOF" in {
    val parts = List("", "a", "", "bc", "")
    val body = new Source(n => Future.successful(parts.lift(n).map(data)))
    exchange(body, max = 3) { (wire, _) =>
      wire shouldBe "HTTP/1.0 200 OK\r\nContent-Length: 3\r\nX-Export: yes\r\nConnection: close\r\n\r\nabc"
    } shouldBe empty
    body.pulls.get() shouldBe 6
    body.cancels.get() shouldBe 0
  }

  it should "distinguish an empty representation from a refused body" in {
    val body = new Source(_ => Future.successful(None))
    exchange(body, max = 0) { (wire, _) =>
      wire shouldBe "HTTP/1.0 200 OK\r\nContent-Length: 0\r\nX-Export: yes\r\nConnection: close\r\n\r\n"
    } shouldBe empty
    body.pulls.get() shouldBe 1
    body.cancels.get() shouldBe 0
  }

  it should "bound both total bytes and an immediate stream of empty pieces" in {
    for ((piece, attempts) <- List(("ab", 2), ("", 65537))) {
      val body = new Source(_ => Future.successful(Some(data(piece))))
      val errors = exchange(body, max = 3) { (wire, _) => wire shouldBe rejection }
      errors should have size 1
      errors.head shouldBe a[IOException]
      if (piece.nonEmpty) errors.head.getMessage should include("maxHttp10ResponseBytes=3")
      body.pulls.get() shouldBe attempts
      body.cancels.get() shouldBe 1
    }
  }

  it should "reject a pending source on deadline, even when cancel waits for the response" in {
    val pending = Promise[Option[Bytes]]()
    val cleanup = Promise[Unit]()
    val body = new Source(_ => pending.future, () => cleanup.future)
    val errors = try exchange(body, timeout = 500.millis) { (wire, server) =>
      wire shouldBe rejection
      await(body.canceled.future)
      server.awaitShutdown().isCompleted shouldBe false
      pending.success(Some(data("late")))
      cleanup.success(())
    } finally cleanup.trySuccess(())
    errors should have size 1
    errors.head shouldBe a[TimeoutException]
    errors.head.getMessage should include("http10ResponseTimeout")
    body.pulls.get() shouldBe 1
    body.cancels.get() shouldBe 1
  }

  for (cancelFirst <- List(true, false)) {
    it should s"close before cleanup and never deliver a late opening (cancelFirst=$cancelFirst)" in {
      val opened = Promise[Stream[Future, Bytes]]()
      val started = Promise[Unit]()
      val canceling = Promise[Unit]()
      val inner = new Source(_ => Future.successful(Some(data("late"))))
      val acquired = Stream.onFirstPull[Future, Bytes] {
        started.success(())
        opened.future
      }
      val first = Promise[Option[Bytes]]()
      val source = new Stream[Future, Bytes] {
        def pull(): Future[Option[Bytes]] = {
          val next = acquired.pull()
          first.completeWith(next)
          next
        }
        def cancel(): Future[Unit] = {
          // The socket closes before the cleanup claim. Exercise openings
          // on both sides of that claim, independently of thread timing.
          def signal(): Unit = { canceling.success(()); () }
          if (cancelFirst) {
            val result = acquired.cancel()
            signal()
            result
          } else {
            signal()
            first.future.flatMap(_ => acquired.cancel())(ExecutionContext.parasitic)
          }
        }
      }
      val errors = exchange(source, timeout = 500.millis) { (wire, server) =>
        wire shouldBe rejection
        await(started.future)
        await(canceling.future)
        server.awaitShutdown().isCompleted shouldBe false
        opened.success(inner)
        await(inner.canceled.future)
      }
      errors should have size 1
      errors.head shouldBe a[TimeoutException]
      inner.pulls.get() shouldBe (if (cancelFirst) 0 else 1)
      inner.cancels.get() shouldBe 1
    }
  }

  it should "honor an earlier request deadline without reporting a failing source" in {
    val pending = Promise[Option[Bytes]]()
    val body = new Source(_ => pending.future)
    exchange(body, requestBody = "Content-Length: 8\r\n") { (wire, _) =>
      wire shouldBe empty
      await(body.canceled.future)
      pending.success(None)
    } shouldBe empty
    body.cancels.get() shouldBe 1
  }

  it should "leave intentional cancellation and response refusal silent" in {
    for (reason <- List(new CancellationException, new SecurityException with ResponseRefused)) {
      val body = new Source(_ => Future.failed(reason))
      exchange(body) { (wire, _) => wire shouldBe rejection } shouldBe empty
      body.cancels.get() shouldBe 1
    }
  }

  for (version <- List("1.0", "1.1")) {
    "A factory failure" should s"be reported once even for a canceled dependency on HTTP/$version" in {
      val cause = new CancellationException("dependency")
      val source = Stream.onFirstPull[Future, Bytes](Future.failed(cause))
      val errors = exchange(source, version = version) { (wire, _) =>
        if (version == "1.0") wire shouldBe rejection
        else {
          wire should startWith("HTTP/1.1 200 OK\r\n")
          wire should include("Transfer-Encoding: chunked")
          wire should endWith("\r\n\r\n")
        }
      }
      errors should have size 1
      errors.head shouldBe a[StreamOpeningException]
      errors.head.getCause should be theSameInstanceAs cause
    }
  }

  for (version <- List("1.0", "1.1")) {
    "The response writer" should s"keep its own effect after a successful asynchronous pull on HTTP/$version" in {
      val refuse = new AtomicBoolean(false)
      val checked = Effect.future(Effect.FutureInstrumentation(
        continuation = Some(() => if (refuse.get()) throw new IllegalStateException("hook refused"))))
      // Construct the stream with the application effect as well as passing
      // it to the server. Only the writer owns the loop between pulls.
      val body = new Source(n =>
        if (n == 0) Future {
          refuse.set(true)
          Some(data("abc"))
        }(ExecutionContext.global)
        else Future.successful(None)
      )(using checked)
      val errors = exchange(body, version = version, selected = checked) { (wire, _) =>
        wire should startWith(s"HTTP/$version 200 OK\r\n")
        if (version == "1.0") {
          wire should include("Content-Length: 3\r\n")
          wire should endWith("\r\n\r\nabc")
        } else wire should endWith("\r\n\r\n3\r\nabc\r\n0\r\n\r\n")
      }
      body.pulls.get() shouldBe 2
      body.cancels.get() shouldBe 0
      errors shouldBe empty
    }

    "The response writer" should s"own cleanup if Future hooks throw after the first pull on HTTP/$version" in {
      val refuse = new AtomicBoolean(false)
      val checked = Effect.future(Effect.FutureInstrumentation(
        continuation = Some(() => if (refuse.get()) throw new IllegalStateException("hook refused"))))
      val error = new StreamOpeningException(new IOException("gone"))
      val body = new Source(_ => { refuse.set(true); Future.failed(error) })
      val errors = exchange(body, version = version, selected = checked) { (wire, _) =>
        if (version == "1.0") wire shouldBe rejection else wire should startWith("HTTP/1.1 200")
      }
      body.cancels.get() shouldBe 1
      errors shouldBe List(error)
    }
  }

  it should "leave a failed exact-boundary read incomplete on the wire" in {
    val body = new Source(n => if (n == 0) Future.successful(Some(data("abc"))) else Future.failed(new IOException))
    exchange(body, version = "1.1", length = Some(3L)) { (wire, _) =>
      wire should include("Content-Length: 3")
      wire should endWith("\r\n\r\n")
    } shouldBe empty
    body.cancels.get() shouldBe 1
  }
}
