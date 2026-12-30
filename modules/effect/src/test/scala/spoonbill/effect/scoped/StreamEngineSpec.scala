package spoonbill.effect.scoped

import java.util.concurrent.{ConcurrentLinkedQueue, Executors}
import java.util.concurrent.atomic.AtomicInteger
import scala.concurrent.{Await, ExecutionContext, Future, Promise}
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import spoonbill.effect.Effect

final class StreamEngineSpec extends AnyFlatSpec with Matchers {
  private given ExecutionContext = ExecutionContext.parasitic
  private val reports = new ConcurrentLinkedQueue[Throwable]
  private given StreamRuntime[Future] = StreamRuntime.future(Effect.futureEffect, e => { reports.add(e); () })
  private def await[A](f: Future[A]): A = Await.result(f, 5.seconds)

  private final class Source(
    values: List[Int] = List(1, 2),
    pull: Option[() => Future[Option[Int]]] = None,
    released: () => Future[Unit] = () => Future.unit
  ) extends Input[Future, Int] {
    private val next = values.iterator
    val closes = new AtomicInteger
    val reads = new AtomicInteger
    def read(): Future[Option[Int]] = {
      reads.incrementAndGet()
      pull.fold(Future.successful(next.nextOption()))(_())
    }
    def interrupt(): Future[Unit] = Future.unit
    def close(): Future[Unit] = { closes.incrementAndGet(); released() }
    val resource = Resource[Future, Input[Future, Int]](_.acquire(Future.successful(this))(_.close()),
      _.interrupt(), _.close())
    val plan = Stream.Source(resource)
  }

  "Public open" should "unlink each exhausted cursor and preserve EOF while the parent remains open" in {
    val first = new Source()
    await(Scope.scoped[Future, Unit] { page =>
      for {
        cursor <- page.open(first.plan)
        sum <- cursor.fold(0)(_ + _)
        eof <- cursor.pull()
        _ <- (1 to 200).foldLeft(Future.unit) { (prior, _) =>
          prior.flatMap(_ => page.open(new Source().plan).flatMap(_.foreach(_ => Future.unit)))
        }
      } yield {
        sum shouldBe 3
        eof shouldBe None
        first.closes.get() shouldBe 1
        page.activeChildren shouldBe 0
      }
    })
  }

  it should "keep recovery from an opening, offer, read or step failure local to its caller" in {
    val failed = new IllegalStateException("missing")
    val missing = Resource[Future, Input[Future, Int]](_ => Future.failed(failed), _ => Future.unit, _ => Future.unit)
    val read = new Source(pull = Some(() => Future.failed(failed)))
    val lines = new Source()
    val result = await(Scope.scoped[Future, Int] { page =>
      for {
        _ <- page.open(Stream.Source(missing)).failed
        _ <- page.offer(missing).failed
        fallback <- page.use(read.plan)(_.pull().recover { case _ => Some(-1) })
        handled <- page.use(lines.plan)(_.foreach(_ => Future.failed(failed)).recover { case _ => () })
        next <- page.use(new Source().plan)(_.fold(0)(_ + _))
      } yield next + fallback.get
    })
    result shouldBe 2
    read.closes.get() shouldBe 1
    lines.closes.get() shouldBe 1
    reports.isEmpty shouldBe true
  }

  it should "reject a nested pull in the same step, including on the last line" in {
    val source = new Source()
    await(source.plan.use(c => c.foreach(_ => c.pull().failed.map { e =>
      e.getClass shouldBe classOf[IllegalStateException]
      ()
    })))
    source.reads.get() shouldBe 3
  }

  "A hub" should "register both lanes before demand and detach only the completed subscriber" in {
    val input = new Source(List(1, 2, 3))
    val results = Scope.scoped[Future, (Option[Int], Vector[Int])] { page =>
      for {
        hub <- page.hub(input.plan, Capacity.from(4).get)
        other <- page.open(hub.subscribe)
        _ = input.reads.get() shouldBe 0
        first <- page.use(hub.subscribe)(_.pull())
        all <- other.fold(Vector.empty[Int])(_ :+ _)
      } yield (first, all)
    }
    await(results) shouldBe (Some(1), Vector(1, 2, 3))
    input.closes.get() shouldBe 1
  }

  "An offered input" should "transfer once and release its issuer before an independent suffix" in {
    val source = new Source()
    val announced = Promise[OneShot[Future, Int]]()
    val finishIssuer = Promise[Unit]()
    val issuer = Scope.scoped[Future, Unit](s => s.offer(source.resource).flatMap { x =>
      announced.success(x)
      finishIssuer.future
    })
    val offered = await(announced.future)
    val gate = Promise[Int]()
    val entered = Promise[Unit]()
    val suffix = Stream.Values[Future, Int](Vector(4)).evalMap(n => { entered.success(()); gate.future })
    val result = (offered.stream ++ suffix).fold(0)(_ + _)
    try {
      await(entered.future)
      source.closes.get() shouldBe 1
      await(offered.stream.fold(0)(_ + _).failed).getClass shouldBe classOf[IllegalStateException]
      finishIssuer.success(())
      await(issuer)
      result.isCompleted shouldBe false
    } finally gate.trySuccess(4)
    await(result) shouldBe 7
    source.closes.get() shouldBe 1
  }

  it should "withdraw an unclaimed input at page exit and refuse late claims" in {
    val source = new Source()
    val offer = await(Scope.scoped[Future, OneShot[Future, Int]](_.offer(source.resource)))
    source.closes.get() shouldBe 1
    await(offer.stream.fold(0)(_ + _).failed).getClass shouldBe classOf[IllegalStateException]
    source.reads.get() shouldBe 0
  }

  it should "hold a claimed read until physical exit, even if the issuer requests stop" in {
    val gate = Promise[Option[Int]]()
    val started = Promise[Unit]()
    val input = new Source(pull = Some(() => { started.success(()); gate.future }))
    val issuer = Promise[Scope[Future]]()
    val offered = Promise[OneShot[Future, Int]]()
    val leave = Promise[Unit]()
    val end = Scope.scoped[Future, Unit](s => s.offer(input.resource).flatMap { o =>
      issuer.success(s)
      offered.success(o)
      leave.future
    })
    val transfer = await(offered.future).stream.use(_.pull())
    try {
      await(started.future)
      await(await(issuer.future).requestStop())
      leave.success(())
      end.isCompleted shouldBe false
      input.closes.get() shouldBe 0
    } finally gate.trySuccess(Some(42))
    await(transfer.failed) shouldBe a[StreamCanceled]
    await(end.failed) shouldBe a[StreamCanceled]
    input.closes.get() shouldBe 1
  }

  "A nested scope" should "return its ticket when stopped before worker entry" in {
    val armed = new java.util.concurrent.atomic.AtomicBoolean(false)
    val resume = Promise[Unit]()
    val delegate = new FutureStreamBackend(Effect.futureEffect)
    val backend = new StreamBackend[Future](delegate.effect) {
      export delegate.{inline, handoff, observeFailure}
      def run[A](body: => Future[Unit], answer: => Future[A])(exit: TaskExit => Unit): Future[A] =
        if (armed.compareAndSet(true, false)) resume.future.flatMap(_ => delegate.run(body, answer)(exit))
        else delegate.run(body, answer)(exit)
    }
    val owner = Promise[Scope[Future]]()
    val leave = Promise[Unit]()
    val page = StreamRuntime.bind(backend).scoped { scope =>
      owner.success(scope)
      leave.future
    }
    val root = await(owner.future)
    val calls = new AtomicInteger
    armed.set(true)
    val child = root.scoped { _ => calls.incrementAndGet(); Future.unit }
    try {
      root.activeChildren shouldBe 1
      await(root.requestStop())
      leave.success(())
      await(page.failed) shouldBe a[StreamCanceled]
      root.activeChildren shouldBe 0
    } finally {
      leave.trySuccess(())
      resume.trySuccess(())
    }
    await(child.failed) shouldBe a[StreamCanceled]
    calls.get() shouldBe 0
  }

  it should "drain when stop races publication of a nested worker" in {
    // Contend at the same admission boundary as the caller returning
    // from the commit. This also covers a stop before dispatch begins.
    val random = new scala.util.Random(1)
    @volatile var active = Option.empty[Scope[Future]]
    @volatile var running = true
    def repeat(body: Scope[Future] => Any): Thread = {
      val thread = new Thread(() => while (running) active.foreach(body))
      thread.setDaemon(true)
      thread.start()
      thread
    }
    val workers = List(repeat(_.scoped(_ => Future.unit)), repeat(_.activeChildren))
    try {
      for (_ <- 1 to 20000) {
        val leave = Promise[Unit]()
        val ready = Promise[Scope[Future]]()
        val done = Scope.scoped[Future, Unit] { page => ready.success(page); leave.future }
        val page = await(ready.future)
        active = Some(page)
        val stopAt = System.nanoTime() + random.nextInt(5000)
        while (System.nanoTime() < stopAt) Thread.onSpinWait()
        await(page.requestStop())
        active = None
        leave.success(())
        await(done.failed) shouldBe a[StreamCanceled]
        page.activeChildren shouldBe 0
      }
    } finally {
      running = false
      workers.foreach(_.join(5000))
      workers.exists(_.isAlive) shouldBe false
    }
  }

  "A root" should "report cleanup only when its exit hides the failure and replay it independently" in {
    for (end <- List("success", "failure", "stop")) withClue(end) {
      val body = new Exception("body")
      val close = new Exception("close")
      val logged = new ConcurrentLinkedQueue[Throwable]
      val runtime = StreamRuntime.future(Effect.futureEffect, e => {
        logged.add(e)
        throw new IllegalStateException("broken reporter")
      })
      val opened = Promise[Scope[Future]]()
      val gate = Promise[Unit]()
      val input = new Source(released = () => Future.failed(close))
      val result = runtime.scoped { root =>
        root.open(input.plan).flatMap { _ => opened.success(root); gate.future }
      }
      val page = await(opened.future)
      if (end == "stop") await(page.requestStop())
      if (end == "failure") gate.failure(body) else gate.success(())
      val error = await(result.failed)
      end match {
        case "success" => error should be theSameInstanceAs close
        case "failure" => error should be theSameInstanceAs body
        case _         => error shouldBe a[StreamCanceled]
      }
      val expected = if (end == "success") Nil else List(close)
      logged.asScala.toList shouldBe expected
      await(page.awaitReleased().failed) should be theSameInstanceAs close
      await(page.awaitReleased().failed) should be theSameInstanceAs close
      logged.asScala.toList shouldBe expected
      input.closes.get() shouldBe 1
    }
  }

  it should "release the page lock before reporting a hidden cleanup failure" in {
    val opened = Promise[Scope[Future]]()
    val observed = Promise[(Throwable, Int)]()
    val body = new Exception("body")
    val close = new Exception("close")
    // The reporter must be able to wait for an independent inspection of
    // this page, even when the shared executor has only one worker.
    val worker = ExecutionContext.fromExecutorService(Executors.newSingleThreadExecutor())
    try {
      val engine = new StreamEngine(error => {
        val count = Future(await(opened.future).activeChildren)(worker)
        observed.complete(scala.util.Try(error -> await(count)))
        ()
      }, ExecutionContext.parasitic)
      val runtime = engine.bind(new FutureStreamBackend(Effect.futureEffect))
      val result = runtime.scoped { root =>
        opened.success(root)
        root.open(new Source(released = () => Future.failed(close)).plan).flatMap(_ => Future.failed[Unit](body))
      }
      await(result.failed) should be theSameInstanceAs body
      await(observed.future) shouldBe (close, 0)
    } finally worker.shutdownNow()
  }

  it should "report each failed close and a late body failure once after stop" in {
    val first = new Exception("first close")
    val second = new Exception("second close")
    val late = new Exception("late body")
    val logged = new ConcurrentLinkedQueue[Throwable]
    val engine = new StreamEngine(e => { logged.add(e); () }, ExecutionContext.parasitic)
    val runtime = engine.bind(new FutureStreamBackend(Effect.futureEffect))
    val opened = Promise[Scope[Future]]()
    val gate = Promise[Unit]()
    val result = runtime.scoped { root =>
      for {
        _ <- root.open(new Source(released = () => Future.failed(first)).plan)
        _ <- root.open(new Source(released = () => Future.failed(second)).plan)
        _ = opened.success(root)
        _ <- gate.future
      } yield ()
    }
    val page = await(opened.future)
    await(page.requestStop())
    gate.failure(late)
    await(result.failed) shouldBe a[StreamCanceled]
    logged.asScala.toList should contain theSameElementsAs List(first, second, late)
  }

  "A session" should "outlive the step consuming its rows outside using" in {
    val order = new ConcurrentLinkedQueue[String]
    val gate = Promise[Unit]()
    val started = Promise[Unit]()
    val owner = Promise[Scope[Future]]()
    val rows = new Source(released = () => { order.add("rows"); Future.unit })
    val db = Resource[Future, Unit](_.acquire(Future.unit)(_ => Future.unit), _ => Future.unit,
      _ => { order.add("session"); Future.unit })
    val plan = Stream.using(db)(_ => rows.plan).evalMap { n =>
      started.success(())
      gate.future.map { _ => order.add("step"); n }
    }
    val done = Scope.scoped[Future, Unit] { page =>
      owner.success(page)
      page.use(plan)(_.foreach(_ => Future.unit))
    }
    try {
      await(started.future)
      await(await(owner.future).requestStop())
      order.isEmpty shouldBe true
      done.isCompleted shouldBe false
    } finally gate.trySuccess(())
    await(done.failed) shouldBe a[StreamCanceled]
    order.asScala.toList shouldBe List("step", "rows", "session")
  }

  "Acquisition" should "never publish a provisional handle when the factory fails after deposit" in {
    val source = new Source()
    val error = new IllegalStateException("after deposit")
    val plan = Stream.resource[Future, Int] { opening =>
      opening.acquire(Future.successful(source))(_.close()).flatMap(_ => Future.failed(error))
    }
    await(plan.use(_.pull()).failed) should be theSameInstanceAs error
    source.reads.get() shouldBe 0
    source.closes.get() shouldBe 1
  }

  it should "release a late handle once without admitting a read" in {
    val source = new Source()
    val owner = Promise[Scope[Future]]()
    val gate = Promise[Input[Future, Int]]()
    val started = Promise[Unit]()
    val done = Scope.scoped[Future, Unit] { page =>
      owner.success(page)
      val plan = Stream.resource[Future, Int](_.acquire({started.success(()); gate.future})(_.close()))
      page.use(plan)(_.foreach(_ => Future.unit))
    }
    try {
      await(started.future)
      await(await(owner.future).requestStop())
      done.isCompleted shouldBe false
    } finally gate.trySuccess(source)
    await(done.failed) shouldBe a[StreamCanceled]
    source.reads.get() shouldBe 0
    source.closes.get() shouldBe 1
  }

  for (failed <- List(true, false))
    it should s"signal and join a detached creation after early factory return (failed=$failed)" in {
      detachedCreation(failed)
    }

  private def detachedCreation(failed: Boolean): Unit = {
    val source = new Source()
    val error = new IllegalStateException("early return")
    val stopped = Promise[Unit]()
    val handle = Promise[Input[Future, Int]]()
    val plan = Stream.resource[Future, Int] { opening =>
      opening.onStop { stopped.success(()); Future.unit }.flatMap { _ =>
        opening.acquire(handle.future)(_.close())
        if (failed) Future.failed(error) else Future.unit
      }
    }
    val result = plan.use(_.pull())
    try {
      await(stopped.future)
      result.isCompleted shouldBe false
    } finally handle.trySuccess(source)
    val failure = await(result.failed)
    if (failed) failure should be theSameInstanceAs error
    else failure.getMessage shouldBe "Factory returned without a handoff"
    source.reads.get() shouldBe 0
    source.closes.get() shouldBe 1
    reports.isEmpty shouldBe true
  }

  it should "keep a later answer failure distinct from an already admitted handle" in {
    val native = new FutureStreamBackend(Effect.futureEffect)
    val admitted, release = Promise[Unit]()
    val failure = new IllegalStateException("answer")
    val logged = new ConcurrentLinkedQueue[Throwable]
    val backend = new StreamBackend[Future](native.effect) {
      export native.{handoff, inline, observeFailure}
      def run[A](task: => Future[Unit], answer: => Future[A])(exited: TaskExit => Unit): Future[A] =
        native.run(task, answer)(exited).flatMap { value =>
          if (admitted.trySuccess(())) release.future.map(_ => value) else Future.successful(value)
        }
    }
    val owner = Promise[Scope[Future]]()
    val source = new Source()
    val published = Promise[Unit]()
    val runtime = StreamRuntime.bind(backend, e => { logged.add(e); () })
    val result = runtime.scoped { page =>
      owner.success(page)
      page.offer(source.resource).map { _ => published.success(()); () }
    }
    try {
      await(admitted.future)
      await(await(owner.future).requestStop())
    } finally release.tryFailure(failure)
    await(result.failed) shouldBe a[StreamCanceled]
    published.isCompleted shouldBe false
    source.closes.get() shouldBe 1
    logged.asScala.toList shouldBe List(failure)
  }

  "A result recipient" should "report exactly once if withdrawal wins before or after a failure" in {
    import DeliveryMachine.*
    for (events <- List(Event.Publish, Event.Withdraw).permutations) {
      val (state, results) = events.foldLeft((State.Pending: State, List.empty[Command])) {
        case ((value, seen), event) =>
          val (next, action) = step(value, event)
          (next, action :: seen)
      }
      state shouldBe State.Reported
      results.count(_ == Command.Report) shouldBe 1
      step(state, Event.Withdraw)._2 shouldBe Command.Ignore
    }
    step(State.Available, Event.Accept)._1 shouldBe State.Accepted
    step(State.Accepted, Event.Withdraw)._2 shouldBe Command.Ignore
  }
}
