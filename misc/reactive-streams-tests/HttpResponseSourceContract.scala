package spoonbill.reactivestreams

import java.io.InputStream
import java.net.{InetSocketAddress, Socket}
import java.nio.charset.StandardCharsets.{ISO_8859_1, US_ASCII}
import java.util.concurrent.{ConcurrentLinkedQueue, RejectedExecutionException}
import java.util.concurrent.atomic.AtomicInteger
import org.reactivestreams.{Publisher, Subscriber, Subscription}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.concurrent.{Await, ExecutionContext, Future, Promise}
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*
import spoonbill.data.Bytes
import spoonbill.effect.{Effect, Reporter, Stream}
import spoonbill.server.{HttpResponse, SpoonbillServiceConfig, StateLoader}
import spoonbill.server.internal.services.{HttpConnection, HttpResponseSource}
import spoonbill.web.{Headers, Response}

/** The same ordinary HTTP route and publisher checks on both actor servers. */
abstract class HttpResponseSourceContract extends AnyFlatSpec with Matchers {
  protected def serve(config: SpoonbillServiceConfig[Future, Int, Unit])(test: Int => Unit): Unit
  protected def direct(config: SpoonbillServiceConfig[Future, Int, Unit])(inspect: Future[?] => Unit): Int
  protected def publisher(source: HttpResponseSource[Future, Bytes])(using Effect[Future]): Publisher[Bytes]
  protected def publish(
    stream: Stream[Future, Bytes],
    reporter: Reporter,
    scheduleOn: ExecutionContext = ExecutionContext.parasitic
  ): Publisher[Bytes]
  private def await[A](future: Future[A]): A = Await.result(future, 5.seconds)
  private val data = Bytes.wrap("abc".getBytes(US_ASCII))

  private final class Body(
    read: Int => Future[Option[Bytes]],
    cleanup: () => Future[Unit] = () => Future.unit
  ) extends Stream[Future, Bytes] {
    val pulls = new AtomicInteger
    val cancels = new AtomicInteger
    val canceled = Promise[Unit]()
    def pull(): Future[Option[Bytes]] = read(pulls.incrementAndGet())
    def cancel(): Future[Unit] = {
      cancels.incrementAndGet()
      canceled.trySuccess(())
      cleanup()
    }
  }

  private final class Reports extends Reporter {
    export Reporter.PrintReporter.{debug, info, warning}
    val seen = new ConcurrentLinkedQueue[Throwable]
    def error(message: String): Unit = fail(message)
    def error(message: String, cause: Throwable): Unit = {
      seen.add(cause)
      throw new IllegalStateException("broken reporter")
    }
  }

  private val responseHeaders = List(Headers.ContentType -> "application/octet-stream", "X-Source" -> "test")

  private def route(reporter: Reporter)(response: => Future[HttpResponse[Future]]) = {
    given ExecutionContext = ExecutionContext.global
    SpoonbillServiceConfig[Future, Int, Unit](
      stateLoader = StateLoader.default(0),
      reporter = reporter,
      http = { case _ => response }
    )
  }

  private def config(source: Body, length: Option[Long], reporter: Reporter) =
    route(reporter)(Future.successful(Response(Response.Status.Ok, source, responseHeaders, length)))

  private def request(source: Body, length: Option[Long], reporter: Reporter)(test: InputStream => Unit): Unit =
    request(config(source, length, reporter), "GET")(test)

  // One raw connection. No client retry can silently replace a failed pull.
  private def withSocket(service: SpoonbillServiceConfig[Future, Int, Unit])(test: Socket => Unit): Unit =
    serve(service) { port =>
      val socket = new Socket
      try {
        socket.connect(new InetSocketAddress("127.0.0.1", port), 5000)
        socket.setSoTimeout(5000)
        test(socket)
      } finally socket.close()
    }

  private def request(service: SpoonbillServiceConfig[Future, Int, Unit], method: String)(test: InputStream => Unit): Unit =
    withSocket(service) { socket =>
      val message = s"$method /source HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n"
      socket.getOutputStream.write(message.getBytes(US_ASCII))
      test(socket.getInputStream)
    }

  private def checkEmptyResponse(input: InputStream, status: Response.Status): Unit = {
    val parts = new String(input.readAllBytes(), ISO_8859_1).split("\r\n\r\n", 2)
    parts.length shouldBe 2
    parts.head should startWith(s"HTTP/1.1 ${status.code} ")
    val fields = parts.head.split("\r\n").toList
    fields should contain("X-Source: test")
    fields should contain("Content-Type: application/octet-stream")
    if (status.code == 204 || status.code == 304) parts.head should not include "Content-Length:"
    parts.head should not include "Transfer-Encoding:"
    parts.last shouldBe empty
  }

  private val notModified = Response.Status(304, "Not Modified")
  for (status <- List(Response.Status(204, "No Content"), Response.Status.ResetContent, notModified)) {
    "A status without content" should s"support HttpResponse(status, headers) for ${status.code}" in {
      given ExecutionContext = ExecutionContext.global
      val service = route(new Reports)(HttpResponse[Future](status, responseHeaders))
      request(service, "GET")(checkEmptyResponse(_, status))
    }

    for (length <- List(None, Some(3L)); broken <- List(false, true)) {
      it should s"cancel an unused ${status.code} stream once (length=$length, failed cleanup=$broken)" in {
        val reports = new Reports
        val error = new Exception("unused source")
        val source = new Body(_ => fail("unexpected pull"), () => if (broken) Future.failed(error) else Future.unit)
        val service = route(reports)(Future.successful(Response(status, source, responseHeaders, length)))
        request(service, "GET")(checkEmptyResponse(_, status))
        source.pulls.get() shouldBe 0
        source.cancels.get() shouldBe 1
        reports.seen.asScala.toList shouldBe Option.when(broken)(error).toList
      }
    }
  }

  it should "keep 304 on a HEAD request" in {
    given ExecutionContext = ExecutionContext.global
    val service = route(new Reports)(HttpResponse[Future](notModified, responseHeaders))
    request(service, "HEAD")(checkEmptyResponse(_, notModified))
  }

  // A client asking the server to close can hide a missing response delimiter.
  for ((code, length, version) <- List(
    (200, Some(0L), "HTTP/1.1"),
    (204, None, "HTTP/1.1"),
    (304, None, "HTTP/1.1"),
    (205, None, "HTTP/1.1"),
    (205, Some(3L), "HTTP/1.1"),
    (205, None, "HTTP/1.0")
  )) {
    val framing = if (code == 205) "send length zero or close" else "allow another request"
    "An empty response on a persistent connection" should s"$framing ($code, length=$length, $version)" in {
      given ExecutionContext = ExecutionContext.global
      val status = Response.Status(code, "test")
      val service = SpoonbillServiceConfig[Future, Int, Unit](
        stateLoader = StateLoader.default(0),
        http = {
          case req if req.pq.mkString == "/next" => HttpResponse.ok[Future]("abc", responseHeaders)
          case _ if length.isEmpty => HttpResponse[Future](status, responseHeaders)
          case _ => Future.successful(Response(status, new Body(_ => fail("unexpected pull")), responseHeaders, length))
        }
      )
      withSocket(service) { socket =>
        val input = socket.getInputStream
        // Read exactly the headers. Any stray bytes must surface at EOF or in the next reply.
        def get(path: String): List[String] = {
          val message = s"GET $path $version\r\nHost: localhost\r\nConnection: keep-alive\r\n\r\n"
          socket.getOutputStream.write(message.getBytes(US_ASCII))
          val head = new StringBuilder
          while (!head.endsWith("\r\n\r\n")) {
            val next = input.read()
            if (next < 0) fail(s"the connection ended inside a head: $head")
            head.append(next.toChar)
          }
          head.result().split("\r\n").toList
        }

        val first = get("/source")
        first.head should startWith(s"HTTP/1.1 $code ")
        first.exists(_.startsWith("Transfer-Encoding:")) shouldBe false
        if (code == 205) first should contain atLeastOneOf ("Content-Length: 0", "Connection: close")
        else first should not contain "Connection: close"
        if (first.contains("Connection: close")) input.read() shouldBe -1
        else {
          val next = get("/next")
          next.head should startWith("HTTP/1.1 200 ")
          next should contain("Content-Length: 3")
          new String(input.readNBytes(3), US_ASCII) shouldBe "abc"
        }
      }
    }
  }

  private def checkRefused(
    code: Int,
    length: Option[Long],
    broken: Boolean = false,
    headers: List[(String, String)] = responseHeaders
  ): Unit = {
    val reports = new Reports
    val error = new Exception("unused source")
    val source = new Body(_ => fail("unexpected pull"), () => if (broken) Future.failed(error) else Future.unit)
    val service = route(reports)(Future.successful(Response(Response.Status(code, "test"), source, headers, length)))
    request(service, "GET") { input =>
      new String(input.readAllBytes(), ISO_8859_1) should startWith("HTTP/1.1 500 ")
    }
    source.pulls.get() shouldBe 0
    source.cancels.get() shouldBe 1
    reports.seen.asScala.toList shouldBe Option.when(broken)(error).toList
  }

  for (code <- List(100, 101, 102, 103); length <- List(None, Some(0L), Some(3L))) {
    "An ordinary HTTP route" should s"reject informational status $code as its final response (length=$length)" in {
      checkRefused(code, length)
    }
  }

  for ((code, length) <- List((299, 0L), (520, 3L), (200, -1L))) {
    it should s"release the source when the host refuses the response ($code, length=$length)" in {
      checkRefused(code, Some(length), broken = true)
    }
  }

  it should "release the source when a response header cannot be built" in {
    checkRefused(200, Some(3L), headers = List("X-Test" -> (null: String)))
  }

  it should "reject a status outside the final range before building a response and name it after cleanup" in {
    for (code <- List(42, 199, 600, 999)) withClue(s"status=$code ") {
      val release = Promise[Unit]()
      val source = new Body(_ => fail("unexpected pull"), () => release.future)
      val owner = new HttpResponseSource(source, new Reports)
      val builds = new AtomicInteger
      val result = owner.prepareFinal[String](code) {
        builds.incrementAndGet()
        fail("unexpected build")
      }
      val pending = !result.isCompleted
      release.success(())
      pending shouldBe true
      val error = await(result.failed)
      error shouldBe a[IllegalArgumentException]
      error.getMessage should endWith(s"from 200 through 599, got $code")
      builds.get() shouldBe 0
      source.cancels.get() shouldBe 1
      source.pulls.get() shouldBe 0
    }
  }

  for (same <- List(false, true)) {
    "A failed response construction" should s"wait for cleanup and keep the original failure (same=$same)" in {
      val primary = new IllegalArgumentException("response refused")
      val secondary = if (same) primary else new Exception("cleanup")
      val release = Promise[Unit]()
      val reports = new Reports
      val source = new Body(_ => fail("unexpected pull"), () => release.future)
      val owner = new HttpResponseSource(source, reports)
      val result = owner.prepareFinal[String](200)(throw primary)
      val pending = !result.isCompleted
      release.failure(secondary)
      pending shouldBe true
      await(result.failed) should be theSameInstanceAs primary
      source.pulls.get() shouldBe 0
      source.cancels.get() shouldBe 1
      reports.seen.asScala.toList shouldBe Option.unless(same)(secondary).toList
    }
  }

  for (broken <- List(false, true)) {
    "An empty HTTP response" should s"release its unused source and preserve headers (failed cleanup=$broken)" in {
      val reports = new Reports
      val error = new Exception("cancel")
      val source = new Body(_ => fail("unexpected pull"), () => if (broken) Future.failed(error) else Future.unit)
      request(source, Some(0L), reports) { input =>
        val wire = new String(input.readAllBytes(), ISO_8859_1)
        val headers = wire.split("\r\n").toList
        headers.head should startWith("HTTP/1.1 200")
        headers should contain("Content-Length: 0")
        headers should contain("Content-Type: application/octet-stream")
        headers should contain("X-Source: test")
        wire should endWith("\r\n\r\n")
        source.pulls.get() shouldBe 0
        source.cancels.get() shouldBe 1
        reports.seen.asScala.toList shouldBe Option.when(broken)(error).toList
      }
    }
  }

  for ((code, length) <- List((200, Some(0L)), (204, Some(3L)), (205, None), (304, None))) {
    "An empty HTTP response" should s"wait for cleanup before returning $code" in {
      val release = Promise[Unit]()
      val observed = Promise[(Int, Boolean)]()
      val source = new Body(_ => fail("unexpected pull"), () => release.future)
      val status = Response.Status(code, "test")
      val service = route(new Reports)(Future.successful(Response(status, source, responseHeaders, length)))
      direct(service) { result =>
        observed.success((source.cancels.get(), result.isCompleted))
        release.success(())
      } shouldBe code
      await(observed.future) shouldBe (1, false)
      source.pulls.get() shouldBe 0
      source.cancels.get() shouldBe 1
    }
  }

  it should "report a synchronous failure to launch cleanup without failing the response" in {
    val failure = new IllegalStateException("adapter unavailable")
    val reports = new Reports
    val source = new Body(_ => fail("unexpected pull"))
    // The usual Future adapter captures throws in delayAsync. A custom
    // adapter can also refuse the conversion before it returns a Future.
    val refused = new Effect[Future] {
      export Effect.futureEffect.{blocking, delay, fail, flatMap, fork, fromTry, map, never, promise, promiseF,
        pure, recover, recoverF, run, runAsync, sequence, start, uncancelable, unit}
      def toFuture[A](task: Future[A]): Future[A] = throw failure
    }
    val response = new HttpResponseSource(source, reports)(using refused)
    await(response.cancel())
    source.cancels.get() shouldBe 1
    reports.seen.asScala.toList shouldBe List(failure)
  }

  for (code <- List(200, 404, 500)) {
    "A streamed HTTP response" should s"send its declared length and exactly the source bytes ($code)" in {
      val source = new Body(n => Future.successful(Option.when(n == 1)(data)))
      val status = Response.Status(code, "test")
      val service = route(new Reports)(Future.successful(Response(status, source, responseHeaders, Some(3L))))
      request(service, "GET") { input =>
        val wire = new String(input.readAllBytes(), ISO_8859_1)
        wire should startWith(s"HTTP/1.1 $code ")
        wire.split("\r\n").toList should contain("Content-Length: 3")
        wire should endWith("\r\n\r\nabc")
        source.cancels.get() shouldBe 0
      }
    }
  }

  it should "leave a successful natural end to its source" in {
    val source = new Body(n => Future.successful(Option.when(n == 1)(data)))
    request(source, None, new Reports) { input =>
      val wire = new String(input.readAllBytes(), ISO_8859_1)
      wire should startWith("HTTP/1.1 200")
      wire.split("\r\n\r\n", 2).last should include("abc")
      source.pulls.get() shouldBe 2
      source.cancels.get() shouldBe 0
    }
  }

  for (length <- List(None, Some(12L))) {
    it should s"cancel a failed route source before the client or server closes (length=$length)" in {
      val pending = Promise[Option[Bytes]]()
      val entered = Promise[Unit]()
      val source = new Body({
        case 1 => Future.successful(Some(data))
        case _ => entered.trySuccess(()); pending.future
      })
      request(source, length, new Reports) { _ =>
        await(entered.future)
        pending.failure(new java.io.IOException("source failed"))
        await(source.canceled.future)
        source.cancels.get() shouldBe 1
        source.pulls.get() shouldBe 2
      }
    }
  }

  private class Probe extends Subscriber[Bytes] {
    var subscription: Subscription = _
    val errors = new ConcurrentLinkedQueue[Throwable]
    def onSubscribe(s: Subscription): Unit = subscription = s
    def onNext(bytes: Bytes): Unit = fail("unexpected chunk")
    def onComplete(): Unit = fail("unexpected completion")
    def onError(error: Throwable): Unit = {
      errors.add(error)
      subscription.cancel() // reenter after failure has claimed termination
    }
    def assertRejected(): Unit = {
      errors.size() shouldBe 1
      errors.peek() shouldBe a[IllegalArgumentException]
      errors.peek().getMessage should include("positive")
    }
  }

  "An HTTP publisher" should "release a claimed source after synchronous effect launch failure" in {
    val defect = new UnsatisfiedLinkError("runAsync unavailable")
    given refused: Effect[Future] = new Effect[Future] {
      export Effect.futureEffect.{blocking, delay, fail, flatMap, fork, fromTry, map, never, promise, promiseF,
        pure, recover, recoverF, run, sequence, start, toFuture, uncancelable, unit}
      def runAsync[A](task: Future[A])(complete: Either[Throwable, A] => Unit): Unit = throw defect
    }
    val owner = new HttpConnection(ExecutionContext.parasitic)
    val call = owner.admit(false, 1).get
    val cleanup = Promise[Unit]()
    val body = new Body(_ => fail("unexpected pull"), () => cleanup.future)
    val response = new HttpResponseSource(body, new Reports, Some(call))
    val offered = await(response.prepareFinal(200)(HttpResponseSource.Delivery.Streamed(publisher(response))))
    val subscriber = new Probe
    offered.subscribe(subscriber)
    owner.disconnected()
    subscriber.subscription should not be null
    subscriber.errors.size() shouldBe 1
    subscriber.errors.peek().getCause should be theSameInstanceAs defect
    owner.drained.isCompleted shouldBe false
    cleanup.success(())
    await(owner.drained)
    body.cancels.get() shouldBe 1
    body.pulls.get() shouldBe 0
  }

  for (same <- List(false, true)) {
    "An HTTP publisher" should s"preserve the pull error and report only a distinct cleanup error (same=$same)" in {
      val reports = new Reports
      val primary = new Exception("pull")
      val secondary = if (same) primary else new Exception("cancel")
      val source = new Body(_ => Future.failed(primary), () => throw secondary)
      val subscriber = new Probe
      publish(source, reports).subscribe(subscriber)
      subscriber.subscription.request(1)
      subscriber.subscription.cancel()
      subscriber.errors.asScala.toList shouldBe List(primary)
      source.cancels.get() shouldBe 1
      reports.seen.asScala.toList shouldBe Option.unless(same)(secondary).toList
    }
  }

  it should "signal a thrown pull before starting cleanup and never wait for it in request" in {
    val primary = new Exception("building the pull")
    val release = Promise[Unit]()
    val subscriber = new Probe
    val signaled = Promise[Boolean]()
    val source = new Body(_ => throw primary, () => {
      signaled.success(subscriber.errors.peek() eq primary)
      release.future
    })
    publish(source, new Reports).subscribe(subscriber)
    try {
      await(Future(subscriber.subscription.request(1))(ExecutionContext.global))
      await(signaled.future) shouldBe true
      subscriber.errors.asScala.toList shouldBe List(primary)
      source.cancels.get() shouldBe 1
    } finally release.trySuccess(())
  }

  for (refused <- List(false, true)) {
    it should s"reject invalid demand and run HTTP cleanup once (scheduling refused=$refused)" in {
      val queued = new ConcurrentLinkedQueue[Runnable]
      val executor = new ExecutionContext {
        def execute(task: Runnable): Unit = {
          queued.add(task)
          if (refused) throw new RejectedExecutionException("refused after enqueue")
        }
        def reportFailure(error: Throwable): Unit = throw error
      }
      val reports = new Reports
      val error = new Exception("cancel after invalid demand")
      val source = new Body(_ => fail("unexpected pull"), () => throw error)
      val subscriber = new Probe
      publish(source, reports, executor).subscribe(subscriber)
      subscriber.subscription.request(if (refused) -1 else 0)
      subscriber.subscription.request(0)
      subscriber.subscription.request(1)
      subscriber.subscription.cancel()
      subscriber.assertRejected()
      queued.size() shouldBe 1
      source.cancels.get() shouldBe (if (refused) 1 else 0)
      // A refused dispatch can still have left a runnable in the queue.
      queued.remove().run()
      source.pulls.get() shouldBe 0
      source.cancels.get() shouldBe 1
      reports.seen.asScala.toList shouldBe List(error)
      subscriber.assertRejected()
    }
  }

  for (invalidDemand <- List(true, false)) {
    val stop = if (invalidDemand) "invalid demand" else "disconnect"
    it should s"return from $stop with cleanup pending and ignore a late pull failure" in {
      val pending = Promise[Option[Bytes]]()
      val cleanup = Promise[Unit]()
      val error = new Exception("cleanup")
      val reports = new Reports
      val source = new Body(_ => pending.future, () => cleanup.future)
      val subscriber = new Probe
      val refused = ExecutionContext.fromExecutor(_ => throw new RejectedExecutionException("stopped"))
      publish(source, reports, refused).subscribe(subscriber)
      subscriber.subscription.request(1)
      try {
        await(Future {
          if (invalidDemand) subscriber.subscription.request(0)
          else subscriber.subscription.cancel()
        }(ExecutionContext.global))
        source.cancels.get() shouldBe 1
        if (invalidDemand) subscriber.assertRejected()
        pending.failure(new Exception("late pull"))
        cleanup.failure(error)
        if (invalidDemand) subscriber.assertRejected()
        else subscriber.errors.isEmpty shouldBe true
        source.pulls.get() shouldBe 1
        source.cancels.get() shouldBe 1
        reports.seen.asScala.toList shouldBe List(error)
      } finally {
        pending.trySuccess(None)
        cleanup.trySuccess(())
      }
    }
  }

  it should "finish onNext before reporting a reentrant invalid request" in {
    val inNext = Promise[Int]()
    val source = new Body(_ => Future.successful(Some(data)))
    val subscriber = new Probe {
      override def onNext(bytes: Bytes): Unit = {
        subscription.request(-1)
        inNext.success(errors.size())
      }
    }
    publish(source, new Reports).subscribe(subscriber)
    subscriber.subscription.request(1)
    await(inNext.future) shouldBe 0
    subscriber.assertRejected()
    source.pulls.get() shouldBe 1
    source.cancels.get() shouldBe 1
  }
}
