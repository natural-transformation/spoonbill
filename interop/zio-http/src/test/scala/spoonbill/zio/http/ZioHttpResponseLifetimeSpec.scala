package spoonbill.zio.http

import java.nio.charset.StandardCharsets.US_ASCII
import java.util.concurrent.{CountDownLatch, CyclicBarrier, TimeUnit}
import java.util.concurrent.atomic.AtomicInteger
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.concurrent.{Await, Promise as ScalaPromise}
import scala.concurrent.duration.*
import spoonbill.data.Bytes
import spoonbill.effect.Stream
import spoonbill.web.Response as SpoonbillResponse
import zio.{Chunk, Duration, Exit, Fiber, Promise, Queue, Scope, Unsafe, ZEnvironment, ZIO}
import zio.http.{Body, Handler, HandlerAspect, Method, Path, Request, Response, Routes, handler}
import zio.http.netty.server.{ServerResponseScope, TestRequest}
import zio.stream.ZStream

/** The driver tells the adapter when a request is over. That signal belongs to the fiber that runs the handler. These
  * cases cover how it could reach the wrong request, miss its own, or outlive it. The handover race
  * and direct caller tests run in memory. All other cases use the real server.
  */
final class ZioHttpResponseLifetimeSpec extends AnyFlatSpec with Matchers {
  import ZioHttpKeepAliveFixture.{AppTask, config, effect, runtime, withServer}

  private def run[A](zio: ZIO[Any, Throwable, A]): A =
    Unsafe.unsafe(implicit u => runtime.unsafe.run(zio).getOrThrowFiberFailure())

  private final class Source(chunks: List[String] = List("file")) extends Stream[AppTask, Bytes] {
    val pulls = new AtomicInteger
    val cancels = new AtomicInteger
    val canceled = ScalaPromise[Unit]()
    def pull(): AppTask[Option[Bytes]] =
      ZIO.succeed(chunks.lift(pulls.getAndIncrement()).map(text => Bytes.wrap(text.getBytes(US_ASCII))))
    def cancel(): AppTask[Unit] = ZIO.succeed { cancels.incrementAndGet(); canceled.trySuccess(()); () }
  }

  /** A source that nobody reads and whose cancel takes as long as the case wants. */
  private final class SlowToCancel(entered: CountDownLatch, go: CountDownLatch) extends Stream[AppTask, Bytes] {
    val cancels = new AtomicInteger
    def pull(): AppTask[Option[Bytes]] = ZIO.none
    def cancel(): AppTask[Unit] =
      ZIO.succeed { cancels.incrementAndGet(); entered.countDown() } *> waitFor(go)
  }

  /** Routes that answer every path with the source that `pick` gives for it. */
  private def spoonbillBy(pick: String => Stream[AppTask, Bytes]): ZIO[Scope, Throwable, Routes[Any, Response]] =
    ZioHttpKeepAliveFixture.routes(config(http = Some { case request =>
      ZIO.succeed(SpoonbillResponse(SpoonbillResponse.Status.Ok, pick(request.pq.mkString), Nil, None))
    }))

  private def spoonbill(source: Source): ZIO[Scope, Throwable, Routes[Any, Response]] = spoonbillBy(_ => source)

  /** A client that sends a request and leaves when the handler has come as far as the latch says. */
  private def leave(port: Int, path: String, reached: CountDownLatch): ZIO[Any, Throwable, Unit] =
    ZIO.attemptBlocking {
      val socket = new java.net.Socket("127.0.0.1", port)
      try {
        socket.getOutputStream.write(s"GET $path HTTP/1.1\r\nHost: localhost\r\n\r\n".getBytes(US_ASCII))
        socket.getOutputStream.flush()
        if (!reached.await(5, TimeUnit.SECONDS)) throw new AssertionError(s"the handler of $path did not get that far")
      } finally socket.close()
    }

  private def waitFor(latch: CountDownLatch) =
    ZIO.attemptBlocking {
      if (!latch.await(5, TimeUnit.SECONDS)) throw new AssertionError("The other request did not reach its checkpoint")
    }.orDie

  private def canceled(source: Source) =
    ZIO.fromFuture(_ => source.canceled.future)
      .timeoutFail(new AssertionError("The request left an unread body open"))(Duration.fromSeconds(3))

  /** The call sees nothing of its caller's environment, only a scope of its own. */
  private def onlyScope[A](use: ZIO[Scope, Throwable, A]): ZIO[Any, Throwable, A] =
    ZIO.scoped(ZIO.scope.flatMap(scope => use.provideEnvironment(ZEnvironment[Scope](scope))))

  "A route that replaces its environment" should "have its unread body cancelled once when the request ends" in {
    val source = new Source
    val replaced = HandlerAspect.updateResponse(_ => Response.text("other"))
    val reply = run(withServer(spoonbill(source).map(_.provideEnvironment(ZEnvironment.empty) @@ replaced)) { port =>
      for {
        connection <- RawHttpConnection.open(port)
        reply      <- connection.exchange("GET", "/file")
        // The server still runs: only the end of the request can have cancelled the source.
        _          <- canceled(source)
      } yield reply
    })
    reply.status shouldBe 200
    reply.text shouldBe "other"
    source.pulls.get shouldBe 0
    source.cancels.get shouldBe 1
  }

  "Two requests sharing a connection" should "each withdraw their own unread body" in {
    val sources = Vector.fill(2)(new Source)
    val atClose = Vector.fill(2)(ScalaPromise[Int]())
    val app = spoonbillBy(path => sources(path.filter(_.isDigit).toInt)).map { routes =>
      val inner = routes.provideEnvironment(ZEnvironment.empty).toHandler
      Routes.singleton(Handler.scoped[Any](Handler.fromFunctionZIO[(Path, Request)] { case (_, req) =>
        val n = req.path.encode.filter(_.isDigit).toInt
        ZIO.addFinalizer(ZIO.succeed(atClose(n).success(sources(n).cancels.get))) *>
          inner.runZIO(req).as(Response.text("other"))
      }))
    }
    val replies = run(withServer(app) { port =>
      RawHttpConnection.open(port).flatMap { connection =>
        ZIO.foreach(sources.indices.toList) { n =>
          connection.exchange("GET", s"/file/$n").map(_.text) <*> ZIO.fromFuture(_ => atClose(n).future)
        }
      }
    })
    replies shouldBe List(("other", 1), ("other", 1))
    sources.map(_.pulls.get) shouldBe Vector(0, 0)
    sources.map(_.cancels.get) shouldBe Vector(1, 1)
  }

  "The first reader racing request end" should "either read the whole body or lose it to one cancellation" in {
    val rounds = ZIO.foreachDiscard(0 until 10000) { n =>
      val source = new Source
      val request = new TestRequest
      val barrier = new CyclicBarrier(2)
      val ready = ZIO.attempt(barrier.await(5, TimeUnit.SECONDS))
      // Reading through ZStream takes more setup than withdrawal. Vary their overlap
      // without requiring any particular timing or winner from the scheduler.
      val stagger = ZIO.succeed {
        val start = System.nanoTime()
        val nanos = (n % 100) * 500L
        while (System.nanoTime() - start < nanos) Thread.onSpinWait()
      }
      for {
        body   <- new ResponseSource[Any](source, ZioHttpKeepAliveFixture.silentReporter).body(None, Some(request.scope))
        reader <- ZIO.blocking(ready *> body.asString.either).fork
        _      <- ZIO.blocking(ready *> stagger *> request.end)
        read   <- reader.join
      } yield (read, source.pulls.get, source.cancels.get) match {
        case (Right("file"), 2, 0)                 => ()
        case (Left(_: IllegalStateException), 0, 1) => ()
        case (result, pulls, cancels) => fail(s"Round $n got $result with pulls=$pulls, cancels=$cancels")
      }
    }
    run(rounds.timeoutFail(new AssertionError("Response handover stalled"))(Duration.fromSeconds(180)))
  }

  for (stopEarly <- List(false, true)) {
    "A reader spanning request end" should s"keep ownership until it finishes (stopEarly=$stopEarly)" in {
      val source = new Source(List("ab", "cd"))
      val outcome = ScalaPromise[Exit[Throwable, String]]()
      val app = spoonbill(source).map { routes =>
        val inner = routes.provideEnvironment(ZEnvironment.empty).toHandler
        Routes(Method.GET / "start" -> Handler.scoped[Any](Handler.fromZIO {
          for {
            reading <- Promise.make[Nothing, Unit]
            closed  <- Promise.make[Nothing, Unit]
            _       <- ZIO.addFinalizer(closed.succeed(()))
            reply   <- inner.runZIO(Request.get("/file"))
            // Hold the first chunk until the request has withdrawn its unread bodies.
            chunks = reply.body.asStream.chunks.tap(_ => reading.succeed(()) *> closed.await)
            read = (if (stopEarly) chunks.take(1) else chunks).runCollect
              .map(all => new String(all.flatten.toArray, US_ASCII))
            _ <- read.exit.flatMap(exit => ZIO.succeed(outcome.trySuccess(exit))).forkDaemon
            _ <- reading.await
          } yield Response.text("started")
        }))
      }
      val result = run(withServer(app) { port =>
        RawHttpConnection.open(port).flatMap(_.exchange("GET", "/start")) *> ZIO.fromFuture(_ => outcome.future)
      })
      result shouldBe Exit.succeed(if (stopEarly) "ab" else "abcd")
      source.pulls.get shouldBe (if (stopEarly) 1 else 3)
      source.cancels.get shouldBe (if (stopEarly) 1 else 0)
    }
  }

  for (holdRelease <- List(false, true)) {
    "Request scope finalizers" should s"run after unread response cleanup (holdRelease=$holdRelease)" in {
      val release = ScalaPromise[zio.FiberId]()
      val resume = new CountDownLatch(1)
      val finalized = ScalaPromise[(zio.FiberId, Int)]()
      val finished = new AtomicInteger
      val source = new Stream[AppTask, Bytes] {
        def pull(): AppTask[Option[Bytes]] = ZIO.dieMessage("An abandoned body was read")
        def cancel(): AppTask[Unit] =
          ZIO.fiberId.flatMap(id => ZIO.succeed(release.trySuccess(id))) *>
            ZIO.when(holdRelease)(waitFor(resume)) *> ZIO.succeed(finished.incrementAndGet()).unit
      }
      val app = spoonbillBy(_ => source).map { routes =>
        val inner = routes.provideEnvironment(ZEnvironment.empty).toHandler
        Routes(Method.GET / "start" -> Handler.scoped[Any](Handler.fromZIO {
          for {
            driver <- ZIO.fiberId
            _      <- ZIO.addFinalizer(ZIO.succeed(finalized.success((driver, finished.get))))
            _      <- inner.runZIO(Request.get("/file"))
          } yield Response.text("done")
        }))
      }
      val (owner, atClose) = run(withServer(app) { port =>
        (for {
          _     <- RawHttpConnection.open(port).flatMap(_.exchange("GET", "/start"))
          owner <- ZIO.fromFuture(_ => release.future)
          _     <- ZIO.succeed(resume.countDown())
          seen  <- ZIO.fromFuture(_ => finalized.future)
        } yield (owner, seen)).ensuring(ZIO.succeed(resume.countDown()))
      })
      // A detached cleanup can occasionally finish first. Check the fiber as well as the order.
      atClose shouldBe (owner, 1)
      finished.get shouldBe 1
    }
  }

  "A request that drops several answers" should "have every one of them cancelled once" in {
    // The end of a request runs every release: the oldest, the newest and the ones between them.
    val sources = Vector.fill(3)(new Source)
    val app = spoonbillBy(path => sources(path.filter(_.isDigit).toInt)).map { routes =>
      val inner = routes.provideEnvironment(ZEnvironment.empty).toHandler
      Routes.singleton(Handler.scoped[Any](Handler.fromFunctionZIO[(Path, Request)] { case (_, _) =>
        ZIO.foreachDiscard(sources.indices)(n => inner.runZIO(Request.get(s"/file/$n"))).as(Response.text("done"))
      }))
    }
    val reply = run(withServer(app) { port =>
      for {
        connection <- RawHttpConnection.open(port)
        reply      <- connection.exchange("GET", "/file")
        // The server still runs: only the end of the request can have cancelled the sources.
        _          <- ZIO.foreachDiscard(sources)(canceled)
      } yield reply
    })
    reply.text shouldBe "done"
    sources.map(_.pulls.get) shouldBe Vector(0, 0, 0)
    sources.map(_.cancels.get) shouldBe Vector(1, 1, 1)
  }

  "A route under a time-out that replaces its environment" should "have the stream of its dropped answer cancelled once" in {
    // The time-out runs the route in a child fiber. The child must know the request that it works for.
    val source = new Source
    val app = spoonbill(source).map { routes =>
      val inner = routes.provideEnvironment(ZEnvironment.empty).toHandler
      Routes.singleton(Handler.scoped[Any](Handler.fromFunctionZIO[(Path, Request)] { case (_, request) =>
        // The route waits until the time-out interrupts it. Only then it builds its answer, which the time-out drops.
        ZIO.uninterruptibleMask(restore => restore(ZIO.never).exit *> inner.runZIO(request))
      })).timeout(Duration.fromMillis(20))
    }
    val reply = run(withServer(app) { port =>
      for {
        connection <- RawHttpConnection.open(port)
        reply      <- connection.exchange("GET", "/file")
        _          <- canceled(source)
      } yield reply
    })
    reply.status shouldBe 408
    source.pulls.get shouldBe 0
    source.cancels.get shouldBe 1
  }

  for (join <- List(false, true)) {
    val scenario = if (join) "joining an earlier fiber" else "using a captured environment"
    "A request" should s"keep its own body after $scenario" in {
      val source = new Source
      val app = for {
        routes <- spoonbill(source)
        ready  <- Promise.make[Nothing, (ZEnvironment[Scope], Fiber.Runtime[Nothing, Unit])]
      } yield {
        val inner = routes.toHandler
        Routes(
          Method.GET / "first" -> Handler.scoped[Any](Handler.fromZIO {
            for {
              env   <- ZIO.environment[Scope]
              fiber <- ZIO.unit.forkDaemon
              _     <- ZIO.addFinalizer(ready.succeed((env, fiber)))
            } yield Response.text("first")
          }),
          Method.GET / "file" -> Handler.scoped[Any](Handler.fromFunctionZIO[Request] { request =>
            ready.await.flatMap { case (env, fiber) =>
              if (join) fiber.join *> inner.runZIO(request)
              else inner.runZIO(request).provideEnvironment(env)
            }
          })
        )
      }
      val (first, second) = run(withServer(app) { port =>
        RawHttpConnection.open(port).flatMap { connection =>
          connection.exchange("GET", "/first") <*> connection.exchange("GET", "/file")
        }
      })
      first.text shouldBe "first"
      second.status shouldBe 200
      second.text shouldBe "file"
      source.cancels.get shouldBe 0
    }
  }

  it should "keep its own lifetime when the joined fiber's request is still running" in {
    val source = new Source
    val app = for {
      routes  <- spoonbill(source)
      forked  <- Promise.make[Nothing, Fiber.Runtime[Nothing, Unit]]
      release <- Promise.make[Nothing, Unit]
      closed  <- Promise.make[Nothing, Unit]
    } yield {
      val inner = routes.toHandler
      Routes(
        Method.GET / "first" -> Handler.scoped[Any](Handler.fromZIO {
          ZIO.addFinalizer(closed.succeed(())) *> ZIO.unit.forkDaemon.flatMap(forked.succeed) *>
            release.await.as(Response.text("first"))
        }),
        Method.GET / "file" -> Handler.scoped[Any](Handler.fromFunctionZIO[Request] { request =>
          // Build during the first request, start reading after its finalizers.
          forked.await.flatMap(_.join) *> inner.runZIO(request) <* (release.succeed(()) *> closed.await)
        })
      )
    }
    val (one, two) = run(withServer(app) { port =>
      for {
        a       <- RawHttpConnection.open(port)
        b       <- RawHttpConnection.open(port)
        pending <- a.exchange("GET", "/first").fork
        second  <- b.exchange("GET", "/file")
        first   <- pending.join
      } yield (first, second)
    })
    one.text shouldBe "first"
    two.status shouldBe 200
    two.text shouldBe "file"
    source.cancels.get shouldBe 0
  }

  "The lifetime of a request" should "be set for its handler only, not while the response is written" in {
    val app = ZIO.succeed(Routes(
      Method.GET / "during" -> handler(ServerResponseScope.get.map { inHandler =>
        Response(body = Body.fromStreamChunked(ZStream.fromZIO(ServerResponseScope.get).mapConcat { inWrite =>
          Chunk.fromArray(s"handler=${inHandler.isDefined} write=${inWrite.isDefined}".getBytes(US_ASCII))
        }))
      })
    ))
    val reply = run(withServer(app)(port => RawHttpConnection.open(port).flatMap(_.exchange("GET", "/during"))))
    reply.text shouldBe "handler=true write=false"
  }

  "A fiber that outlived its request" should "read a body of the routes" in {
    val source = new Source
    val outcome = ScalaPromise[Exit[Throwable, String]]()
    val app = spoonbill(source).map { routes =>
      val inner = routes.toHandler
      Routes(Method.GET / "start" -> Handler.scoped[Any](Handler.fromZIO {
        for {
          closed <- Promise.make[Nothing, Unit]
          _      <- ZIO.addFinalizer(closed.succeed(()))
          _      <- (closed.await *> ZIO.scoped(inner.runZIO(Request.get("/file")).flatMap(_.body.asString)).exit
                      .flatMap(exit => ZIO.succeed(outcome.trySuccess(exit)))).forkDaemon
        } yield Response.text("started")
      }))
    }
    val exit = run(withServer(app) { port =>
      RawHttpConnection.open(port).flatMap(_.exchange("GET", "/start")) *> ZIO.fromFuture(_ => outcome.future)
    })
    exit shouldBe Exit.succeed("file")
    source.cancels.get shouldBe 0
  }

  /** A worker that the first request starts answers other requests. Its fiber was forked from the first request. */
  private def workerApp(
    pick: String => Stream[AppTask, Bytes],
    environment: Scope => ZIO[Any, Nothing, Scope] = scope => ZIO.succeed(scope)
  )(
    first: (ZIO[Scope, Nothing, Any], Handler[Any, Nothing, Request, Response]) => Handler[Scope, Nothing, Request, Response],
    call: (Handler[Any, Nothing, Request, Response], Request) => ZIO[Scope, Nothing, Response]
  ): ZIO[Scope, Throwable, Routes[Any, Response]] =
    for {
      routes <- spoonbillBy(pick)
      jobs   <- Queue.unbounded[(Request, Promise[Nothing, Response])]
      server <- ZIO.scope
    } yield {
      val inner = routes.toHandler
      val worker: ZIO[Scope, Nothing, Nothing] =
        jobs.take.flatMap { case (request, answer) => call(inner, request).flatMap(answer.succeed) }.forever
      // The worker ends with the server, so that the case leaves no fiber behind. It is still a fiber of the request.
      // Pass only the scope so a copied environment cannot explain which request owns the body.
      val start = ZIO.serviceWithZIO[Scope] { own =>
        environment(own).flatMap(scope => worker.provideEnvironment(ZEnvironment[Scope](scope)).forkIn(server))
      }
      Routes(
        Method.GET / "start" -> Handler.scoped[Any](first(start, inner)),
        Method.GET / "file" -> Handler.fromFunctionZIO[Request] { request =>
          Promise.make[Nothing, Response].flatMap(answer => jobs.offer((request, answer)) *> answer.await)
        }
      )
    }

  "A worker that a request starts" should "serve a later request with a whole body" in {
    val source = new Source
    val closed = new CountDownLatch(1)
    val app = workerApp(_ => source)(
      (start, _) => Handler.fromZIO(ZIO.addFinalizer(ZIO.succeed(closed.countDown())) *> start.as(Response.text("started"))),
      (inner, request) => waitFor(closed) *> ZIO.scoped(inner.runZIO(request))
    )
    val (first, second) = run(withServer(app) { port =>
      RawHttpConnection.open(port).flatMap(connection => connection.exchange("GET", "/start") <*> connection.exchange("GET", "/file"))
    })
    first.text shouldBe "started"
    second.status shouldBe 200
    second.text shouldBe "file"
    source.cancels.get shouldBe 0
  }

  it should "serve a later request with a whole body when its first request failed" in {
    // The worker calls the routes with an environment that holds only the scope of the failed request.
    val source = new Source
    val started = new CountDownLatch(1)
    val closed = new CountDownLatch(1)
    val app = workerApp(_ => source)(
      // The client of the first request leaves before the answer, so the request is interrupted.
      (start, _) => Handler.fromZIO {
        ZIO.addFinalizer(ZIO.succeed(closed.countDown())) *> start *> ZIO.succeed(started.countDown()) *> ZIO.never
      },
      (inner, request) => waitFor(closed) *> inner.runZIO(request)
    )
    val reply = run(withServer(app) { port =>
      leave(port, "/start", started) *> RawHttpConnection.open(port).flatMap(_.exchange("GET", "/file"))
    })
    reply.status shouldBe 200
    reply.text shouldBe "file"
    source.cancels.get shouldBe 0
  }

  it should "keep a body that it builds while the scope of its request still runs" in {
    // The write has ended, but the first request is still running its scope finalizers.
    val source = new Source
    val closing = ScalaPromise[Unit]()
    val built = ScalaPromise[Unit]()
    val gate = new CountDownLatch(1)
    val closed = new CountDownLatch(1)
    val app = workerApp(_ => source)(
      (start, _) => Handler.fromZIO {
        ZIO.addFinalizer(ZIO.succeed(closed.countDown())) *>
          ZIO.addFinalizer(ZIO.succeed(closing.trySuccess(())) *> waitFor(gate)) *>
          start.as(Response.text("started"))
      },
      // Keep the body unread until the last finalizer of the first request runs.
      (inner, request) => ZIO.scoped(inner.runZIO(request)) <* ZIO.succeed(built.trySuccess(())) <* waitFor(closed)
    )
    val (first, second) = run(withServer(app) { port =>
      (for {
        a       <- RawHttpConnection.open(port)
        b       <- RawHttpConnection.open(port)
        first   <- a.exchange("GET", "/start")
        _       <- ZIO.attemptBlocking(Await.result(closing.future, 5.seconds))
        pending <- b.exchange("GET", "/file").fork
        _       <- ZIO.attemptBlocking(Await.result(built.future, 5.seconds))
        _       <- ZIO.succeed(gate.countDown())
        second  <- pending.join
      } yield (first, second)).ensuring(ZIO.succeed(gate.countDown()))
    })
    first.text shouldBe "started"
    second.status shouldBe 200
    second.text shouldBe "file"
    source.cancels.get shouldBe 0
  }

  /** The first request made a body that nobody read, and then its client leaves. The release of that body takes its
    * time, and only after it the scope of the request closes, with a failure. A body that the worker builds meanwhile
    * for another request is no business of the first request any more.
    */
  private def whileAFailedRequestEnds(environment: Scope => ZIO[Any, Nothing, Scope]) = {
    val source = new Source
    val cancelling = new CountDownLatch(1)
    val gate = new CountDownLatch(1)
    val started = new CountDownLatch(1)
    val closed = new CountDownLatch(1)
    val built = ScalaPromise[Unit]()
    val unread = new SlowToCancel(cancelling, gate)
    val app = workerApp(path => if (path.contains("unread")) unread else source, environment)(
      (start, inner) => Handler.fromZIO {
        // This finalizer is the first of the scope, so it runs last: the scope has closed everything else by then.
        ZIO.addFinalizer(ZIO.succeed(closed.countDown())) *> inner.runZIO(Request.get("/unread")) *> start *>
          ZIO.succeed(started.countDown()) *> ZIO.never
      },
      // The worker holds the response until the scope of the first request has closed.
      (inner, request) => inner.runZIO(request) <* ZIO.succeed(built.trySuccess(())) <*
        waitFor(closed)
    )
    val reply = run(withServer(app) { port =>
      (for {
        _       <- leave(port, "/start", started)
        _       <- waitFor(cancelling)
        pending <- RawHttpConnection.open(port).flatMap(_.exchange("GET", "/file")).fork
        _       <- ZIO.attemptBlocking(Await.result(built.future, 5.seconds))
        _       <- ZIO.succeed(gate.countDown())
        reply   <- pending.join
      } yield reply).ensuring(ZIO.succeed(gate.countDown()))
    })
    reply.status shouldBe 200
    reply.text shouldBe "file"
    source.cancels.get shouldBe 0
    unread.cancels.get shouldBe 1
  }

  it should "keep a body that it builds while its failed request still ends" in
    whileAFailedRequestEnds(scope => ZIO.succeed(scope))

  it should "keep such a body when its environment holds a fork of the scope of its request" in
    whileAFailedRequestEnds(_.fork)

  /** A worker that the application started joins a fiber of a request that still runs. The join brings the environment
    * of that fiber to the worker, with the scope of the request in it. The worker then makes an answer for another
    * request and hands it over when the scope of the first request has closed. Gives that answer and how often its
    * source was cancelled.
    */
  private def joinedWorker(
    ownScope: Boolean,
    firstRequestFails: Boolean,
    handedScope: Boolean = false
  ): (RawHttpConnection.RawResponse, Int) = {
    val source = new Source
    val made = new CountDownLatch(1)
    val closed = new CountDownLatch(1)
    val app = for {
      routes <- spoonbill(source)
      forked <- Promise.make[Nothing, Fiber.Runtime[Nothing, Unit]]
      handed <- Promise.make[Nothing, Scope]
      joined <- Promise.make[Nothing, Unit]
      jobs   <- Queue.unbounded[(Request, Promise[Nothing, Response])]
      inner   = routes.toHandler
      // The worker belongs to the application: the fiber that starts it serves no request.
      // What the worker has of the first request: its scope by hand, or the environment that a join brings.
      taken = if (handedScope) handed.await.map(Option(_)) else forked.await.flatMap(_.join).as(Option.empty[Scope])
      _ <- taken.flatMap { scope =>
        joined.succeed(()) *> jobs.take.flatMap { case (request, answer) =>
          val build = scope match {
            case Some(only)       => inner.runZIO(request).provideEnvironment(ZEnvironment[Scope](only))
            case None if ownScope => ZIO.scoped(inner.runZIO(request))
            case None             => inner.runZIO(request)
          }
          build.flatMap { response =>
            ZIO.succeed(made.countDown()) *> waitFor(closed) *> answer.succeed(response)
          }
        }
      }.forkScoped
    } yield Routes(
      Method.GET / "first" -> Handler.scoped[Any](Handler.fromZIO {
        // This finalizer is the first of the scope, so it runs last: the scope has closed everything else by then.
        ZIO.addFinalizer(ZIO.succeed(closed.countDown())) *>
          (if (handedScope) ZIO.scope.flatMap(handed.succeed) else ZIO.unit.fork.flatMap(forked.succeed)) *> joined.await *>
          waitFor(made) *>
          (if (firstRequestFails) ZIO.never else ZIO.succeed(Response.text("first")))
      }),
      Method.GET / "file" -> Handler.fromFunctionZIO[Request] { request =>
        Promise.make[Nothing, Response].flatMap(answer => jobs.offer((request, answer)) *> answer.await)
      }
    )
    val reply = run(withServer(app) { port =>
      for {
        // The other request waits in the queue until the worker has joined.
        pending <- RawHttpConnection.open(port).flatMap(_.exchange("GET", "/file")).fork
        _       <- if (firstRequestFails) leave(port, "/first", made)
                   else RawHttpConnection.open(port).flatMap(_.exchange("GET", "/first")).unit
        reply   <- pending.join
      } yield reply
    })
    (reply, source.cancels.get)
  }

  "A worker of the application that joins a fiber of a running request" should "not take the lifetime of that request with the join" in {
    // With a scope of its own for the call, only the lifetime of the first request could reach this answer.
    val (reply, cancels) = joinedWorker(ownScope = true, firstRequestFails = false)
    reply.status shouldBe 200
    reply.text shouldBe "file"
    cancels shouldBe 0
  }

  it should "keep an answer that it makes for another request when the joined request fails" in {
    // Without a scope of its own the worker has only the scope that the join brought: the one of the first request.
    val (reply, cancels) = joinedWorker(ownScope = false, firstRequestFails = true)
    reply.status shouldBe 200
    reply.text shouldBe "file"
    cancels shouldBe 0
  }

  "A worker of the application that was given the scope of a running request" should "keep an answer that it makes for another request when that request fails" in {
    // No fiber of the request and nothing else of its environment: a scope says nothing about whose response this is.
    val (reply, cancels) = joinedWorker(ownScope = false, firstRequestFails = true, handedScope = true)
    reply.status shouldBe 200
    reply.text shouldBe "file"
    cancels shouldBe 0
  }

  // Keep the service in its own scope. The caller supplies the scope of each route invocation.
  private def directly[A](source: Source)(use: ZIO[Scope, Nothing, Body] => AppTask[A]): A =
    run(ZIO.scoped(spoonbill(source).flatMap(routes => use(routes.toHandler.runZIO(Request.get("/file")).map(_.body)))))

  "A caller without the server" should "read a body after its scope ends successfully" in {
    val source = new Source
    directly(source)(body => ZIO.scoped(body).flatMap(_.asString)) shouldBe "file"
    source.cancels.get shouldBe 0
  }

  it should "keep responsibility for an unread body even when its scope fails" in {
    val source = new Source
    val text = directly(source) { body =>
      for {
        made <- Promise.make[Nothing, Body]
        result <- ZIO.scoped(body.flatMap(made.succeed) *> ZIO.fail("caller failed")).either
        _ <- ZIO.attempt(result shouldBe Left("caller failed"))
        text <- made.await.flatMap(_.asString)
      } yield text
    }
    text shouldBe "file"
    source.cancels.get shouldBe 0
  }

  it should "read a body made with a scope that had already failed" in {
    val source = new Source
    val text = directly(source) { body =>
      for {
        scope <- Scope.make
        _     <- scope.close(Exit.fail(new RuntimeException("an earlier use failed")))
        reply <- body.provideEnvironment(ZEnvironment[Scope](scope))
        text  <- reply.asString
      } yield text
    }
    text shouldBe "file"
    source.cancels.get shouldBe 0
  }

  it should "put nothing on a scope that outlives the response" in {
    val source = new Source
    val (offered, read) = directly(source) { body =>
      ZIO.acquireReleaseWith(Scope.make)(_.close(Exit.unit)) { scope =>
        for {
          reply  <- body.provideEnvironment(ZEnvironment[Scope](scope))
          offered = scope.size
          text   <- reply.asString
        } yield (offered, (text, scope.size))
      }
    }
    offered shouldBe 0
    read shouldBe ("file", 0)
    source.cancels.get shouldBe 0
  }

  /** A WebSocket handler calls the routes itself and reads the body, long after its upgrade request has ended. */
  private def socketCase(replaceEnvironment: Boolean): Exit[Throwable, String] = {
    val source = new Source
    val outcome = ScalaPromise[Exit[Throwable, String]]()
    val app = spoonbill(source).map { routes =>
      val inner = routes.toHandler
      Routes(
        Method.GET / "ws" -> Handler.scoped[Any](Handler.fromZIO {
          for {
            closed <- Promise.make[Nothing, Unit]
            _ <- ZIO.addFinalizer(closed.succeed(()))
            upgrade <- Handler.webSocket { channel =>
              val call = inner.runZIO(Request.get("/file")).flatMap(_.body.asString)
              closed.await *> (if (replaceEnvironment) onlyScope(call) else ZIO.scoped(call)).exit
                .flatMap(e => ZIO.succeed(outcome.trySuccess(e))) *> channel.awaitShutdown
            }.toResponse
          } yield upgrade
        })
      )
    }
    onWebSocket(app, outcome)
  }

  private def onWebSocket[A](app: ZIO[Scope, Throwable, Routes[Any, Response]], outcome: ScalaPromise[A]): A =
    run(withServer(app) { port =>
      for {
        client <- RawHttpConnection.open(port)
        reply  <- client.exchange("GET", "/ws", Seq(
          "Connection" -> "Upgrade", "Upgrade" -> "websocket",
          "Sec-WebSocket-Version" -> "13", "Sec-WebSocket-Key" -> "dGhlIHNhbXBsZSBub25jZQ=="
        ))
        _     <- ZIO.attempt(reply.status shouldBe 101)
        value <- ZIO.fromFuture(_ => outcome.future)
      } yield value
    })

  "A WebSocket that a request starts" should "run outside the upgrade request's lifetime" in {
    val outcome = ScalaPromise[Boolean]()
    val app = ZIO.succeed(Routes(Method.GET / "ws" -> handler(Handler.webSocket { channel =>
      ServerResponseScope.get.flatMap(scope => ZIO.succeed(outcome.success(scope.isDefined))) *> channel.awaitShutdown
    }.toResponse)))
    onWebSocket(app, outcome) shouldBe false
  }

  it should "read a response in a fresh scope after the upgrade" in {
    socketCase(replaceEnvironment = true) shouldBe Exit.succeed("file")
  }

  it should "not find the lifetime of that ended request in the environment that toResponse captured" in {
    socketCase(replaceEnvironment = false) shouldBe Exit.succeed("file")
  }
}
