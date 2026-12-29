package spoonbill.effect.scoped

import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.concurrent.{Await, ExecutionContext, Future, Promise}
import scala.concurrent.duration.*
import scala.collection.mutable
import spoonbill.effect.Effect

/**
 * Synchronous cleanup dispatch makes premature release visible at the exact
 * point of withdrawal. Physical work exits only when its gate opens.
 */
final class InterpreterRulesSpec extends AnyFlatSpec with Matchers {
  private given ExecutionContext = ExecutionContext.parasitic
  private def await[A](future: Future[A]): A = Await.result(future, 5.seconds)
  private def errorOf(future: Future[?]): Throwable = await(future.failed)

  private final class Fixture {
    val events = new ConcurrentLinkedQueue[String]()
    private val reports = new ConcurrentLinkedQueue[Throwable]()
    private val pages = mutable.ListBuffer.empty[Future[Unit]]
    given runtime: StreamRuntime[Future] = new StreamEngine(e => { reports.add(e); () }, ExecutionContext.parasitic)
      .bind(new FutureStreamBackend(Effect.futureEffect))
    def note(entry: String): Future[Unit] = { events.add(entry); Future.unit }
    def seen: List[String] = events.toArray.toList.map(_.toString)

    /** An input with its own way to read, to be told of a stop and to close. */
    def source(
      name: String,
      pull: () => Future[Option[Int]],
      stopping: => Future[Unit] = Future.unit,
      closing: => Future[Unit] = Future.unit
    ): Resource[Future, Input[Future, Int]] = {
      val input = new Input[Future, Int] {
        def read() = pull()
        def interrupt() = { note(s"$name told to stop"); stopping }
        def close() = { note(s"$name closed"); closing }
      }
      Resource(_.acquire(Future.successful(input))(_.close()), _.interrupt(), _.close())
    }
    def values(name: String, ns: Int*): Resource[Future, Input[Future, Int]] = {
      val next = ns.iterator; source(name, () => Future.successful(next.nextOption()))
    }
    def session(name: String): Resource[Future, String] =
      Resource(_.acquire(Future.successful(name))(_ => Future.unit), _ => Future.unit, _ => note(s"$name closed"))

    /** A page that stays open until the test has ended. */
    private val leave = Promise[Unit]()
    def page(): Scope[Future] = {
      val ready = Promise[Scope[Future]]()
      pages += Scope.scoped[Future, Unit] { scope =>
        ready.success(scope)
        leave.future
      }
      await(ready.future)
    }
    def end(): Unit = {
      leave.trySuccess(())
      pages.foreach(page => await(page.recover { case _: StreamCanceled => () }))
      reports.isEmpty shouldBe true
    }
  }

  private def fixture(test: Fixture => Any): Unit = {
    val f = new Fixture
    try { test(f); () }
    finally f.end()
  }

  private def whileStepIsHeld(f: Fixture)(
    run: (Scope[Future], () => Future[Int]) => Future[Any]
  ): List[String] = {
    val page = f.page()
    val entered = Promise[Unit]()
    val release = Promise[Unit]()
    val done = run(
      page,
      () => {
        entered.trySuccess(())
        release.future.flatMap(_ => f.note("step ends")).map(_ => 0)
      }
    )
    try {
      await(entered.future)
      await(page.requestStop())
      f.seen.filter(_.endsWith("closed")) shouldBe empty
      done.isCompleted shouldBe false
    } finally release.trySuccess(())
    errorOf(done) shouldBe a[StreamCanceled]
    f.seen.filterNot(_.endsWith("stop"))
  }

  "A step that a stop finds running" should "keep its row, through foreach, map and evalMap" in {
    val shapes = List[Stream[Future, Int] => Stream[Future, Int]](identity, _.map(_ + 1), _.evalMap(Future.successful))
    for (shape <- shapes) fixture { f =>
      import f.given
      val all = whileStepIsHeld(f)((page, step) =>
        page.use(shape(Stream.Source(f.values("row", 1, 2))))(_.foreach(_ => step().map(_ => ())))
      )
      all shouldBe List("step ends", "row closed")
    }
  }

  it should "keep a session that it uses without any row" in fixture { f =>
    import f.given
    val plan = Stream.using(f.session("session"))(name => Stream.Values[Future, String](Vector(name)))
    val all = whileStepIsHeld(f)((page, step) => page.use(plan)(_.foreach(_ => step().map(_ => ()))))
    all shouldBe List("step ends", "session closed")
  }

  it should "keep the handle of useResource" in fixture { f =>
    import f.given
    val all = whileStepIsHeld(f)((page, step) => page.useResource(f.session("file"))(_ => step()))
    all shouldBe List("step ends", "file closed")
  }

  "A stop" should "call the hook of an opening that waits" in fixture { f =>
    import f.given
    val page = f.page(); val waiting = Promise[Unit](); val told = Promise[Unit]()
    val slow = Stream.resource[Future, Int](o =>
      o.onStop { told.trySuccess(()); Future.unit }.flatMap { _ =>
        waiting.success(()); told.future.flatMap(_ => Future.failed(new StreamCanceled))
      }
    )
    val done = page.use(slow)(_.pull())
    await(waiting.future); await(page.requestStop())
    errorOf(done) shouldBe a[StreamCanceled]
  }

  it should "reach a read below a step, through two sessions, when the issuer of the input stops" in fixture { f =>
    import f.given
    val issuer, receiver = f.page(); val reading = Promise[Unit](); val told = Promise[Option[Int]]()
    val offer = await(issuer.offer(f.values("offer", 1, 2)))
    val nested = f.source(
      "nested",
      () => { reading.trySuccess(()); told.future },
      { told.tryFailure(new StreamCanceled); Future.unit }
    )
    val plan = Stream
      .using(f.session("outer"))(_ => Stream.using(f.session("inner"))(_ => offer.stream))
      .evalMapScoped((scope, _) => scope.use(Stream.Source(nested))(_.pull()))
    val done = receiver.use(plan)(_.foreach(_ => Future.unit))
    await(reading.future); await(issuer.requestStop())
    errorOf(done) shouldBe a[StreamCanceled]
    f.seen.count(_ == "nested closed") shouldBe 1
    await(receiver.use(Stream.Source(f.values("next", 5)))(_.pull())) shouldBe Some(5)
  }

  it should "still wait for a source that is closing after its end" in fixture { f =>
    import f.given
    val page = f.page(); val closing, release = Promise[Unit]()
    val done = page.use(
      Stream.Source(f.source("row", () => Future.successful(None), closing = { closing.success(()); release.future }))
    )(_.pull())
    try {
      await(closing.future)
      await(page.requestStop())
      done.isCompleted shouldBe false
    } finally release.trySuccess(())
    errorOf(done) shouldBe a[StreamCanceled]
  }

  it should "end the answers of an exhausted cursor" in fixture { f =>
    import f.given
    val page = f.page(); val cursor = await(page.open(Stream.Source(f.values("row"))))
    await(cursor.pull()) shouldBe None
    await(cursor.pull()) shouldBe None
    await(page.requestStop())
    errorOf(cursor.pull()) shouldBe a[StreamCanceled]
  }

  "A refusal" should "not look like a cancellation" in fixture { f =>
    import f.given
    val issuer, page = f.page(); val offer = await(issuer.offer(f.values("offer", 1)))
    await(page.use(offer.stream)(_.pull())) shouldBe Some(1)
    errorOf(page.use(offer.stream)(_.pull())).getClass shouldBe classOf[IllegalStateException]
    errorOf(
      Stream.Values[Future, Int](Vector(1)).use(c => c.foreach(_ => c.pull().map(_ => ())))
    ).getClass shouldBe classOf[IllegalStateException]
  }

  it should "meet an offer of another runtime, which stays usable" in fixture { f =>
    import f.given
    val issuer = f.page(); val offer = await(issuer.offer(f.values("offer", 7)))
    val other = StreamRuntime.future(Effect.futureEffect)
    errorOf(offer.stream.use(_.pull())(using other)) shouldBe a[IllegalArgumentException]
    await(offer.stream.use(_.pull())) shouldBe Some(7)
  }

  it should "meet a queue and a hub of another runtime, which stay usable" in fixture { f =>
    import f.given
    val owner = f.page(); val other = StreamRuntime.future(Effect.futureEffect)
    val queue = await(owner.queue[Int](Capacity.from(1).get)); await(queue.offer(7)) shouldBe true
    val hub = await(owner.hub(Stream.Source(f.values("hub", 8)), Capacity.from(1).get))
    for ((stream, first) <- List(queue.stream -> 7, hub.subscribe -> 8)) {
      errorOf(stream.use(_.pull())(using other)) shouldBe a[IllegalArgumentException]
      await(stream.use(_.pull())) shouldBe Some(first)
    }
  }

  it should "meet a second stop hook, and one that comes after the stop" in fixture { f =>
    import f.given
    val page = f.page()
    errorOf(
      page.use(Stream.resource[Future, Int](o => o.onStop(Future.unit).flatMap(_ => o.onStop(Future.unit))))(_.pull())
    ) shouldBe a[StreamCanceled]
    val opening = Promise[Opening[Future, Input[Future, Int]]](); val go = Promise[Unit]()
    val done = page.use(Stream.resource[Future, Int] { o => opening.success(o); go.future })(_.pull())
    val late = await(opening.future); await(page.requestStop())
    errorOf(late.onStop(f.note("called"))) shouldBe a[StreamCanceled]
    go.success(()); Await.ready(done, 5.seconds); f.seen shouldBe Nil
  }

  "A failed close" should "fail a use that was successful, and useResource" in fixture { f =>
    import f.given
    val page = f.page(); val error = new Exception("close")
    val rows = Stream.Source(f.source("row", () => Future.successful(Some(1)), closing = Future.failed(error)))
    errorOf(page.use(rows)(_.pull())) should be theSameInstanceAs error
    val file =
      Resource[Future, Unit](_.acquire(Future.unit)(_ => Future.unit), _ => Future.unit, _ => Future.failed(error))
    errorOf(page.useResource(file)(_ => Future.successful(1))) should be theSameInstanceAs error
  }

  it should "not be told again when it is the error of the read" in fixture { f =>
    import f.given
    // A broken connection fails its close with the error that its read has given. The fixture allows no report.
    val error = new Exception("connection lost")
    val rows = f.source("rows", () => Future.failed(error), closing = Future.failed(error))
    errorOf(f.page().use(Stream.Source(rows))(_.pull())) should be theSameInstanceAs error
    f.seen should contain("rows closed")
  }

  "useResource" should "return after its close" in fixture { f =>
    import f.given
    val page = f.page(); val closing, release = Promise[Unit]()
    val file = Resource[Future, Unit](
      _.acquire(Future.unit)(_ => Future.unit),
      _ => Future.unit,
      _ => { closing.success(()); release.future }
    )
    val done = page.useResource(file)(_ => Future.successful(1))
    try {
      await(closing.future)
      done.isCompleted shouldBe false
    } finally release.trySuccess(())
    await(done) shouldBe 1
  }

  "A worker that a backend rejects" should "fail its caller with the reason" in {
    val error = new Exception("no thread"); val native = new FutureStreamBackend(Effect.futureEffect);
    val runs = new AtomicInteger
    val backend = new StreamBackend[Future](Effect.futureEffect) {
      def run[A](task: => Future[Unit], answer: => Future[A])(exited: TaskExit => Unit): Future[A] =
        if (runs.incrementAndGet() == 3) { exited(TaskExit.Rejected(error)); answer }
        else native.run(task, answer)(exited)
      def inline[A](task: => Future[Unit], answer: => Future[A])(exited: TaskExit => Unit): Future[A] =
        native.inline(task, answer)(exited)
      def handoff[A](create: => Future[A])(commit: A => Unit, rollback: A => Future[Unit]): Future[Unit] =
        native.handoff(create)(commit, rollback)
    }
    given StreamRuntime[Future] = StreamRuntime.bind(backend, _ => ())
    // A direct open starts the page and the cursor factory before the pull.
    val read = Scope.scoped[Future, Option[Int]] { page =>
      page.open(Stream.Values[Future, Int](Vector(1))).flatMap(_.pull())
    }
    errorOf(read) should be theSameInstanceAs error
  }

  "A hub whose owner has stopped" should "neither deliver a queued value nor take a subscriber" in fixture { f =>
    import f.given
    val owner, reader = f.page();
    val hub = await(owner.hub(Stream.Values[Future, Int](Vector(1, 2)), Capacity.from(4).get))
    val slow = await(reader.open(hub.subscribe))
    await(reader.use(hub.subscribe)(_.pull())) shouldBe Some(1)
    await(owner.requestStop())
    errorOf(slow.pull()) shouldBe a[StreamCanceled]
    errorOf(reader.use(hub.subscribe)(_.pull())) shouldBe a[StreamCanceled]
  }

  "The child of a merge" should "be constructed while the outer row is held" in fixture { f =>
    import f.given
    val row = new AtomicInteger
    val outer = Stream.Source(f.source("outer", () => Future.successful(Option.when(row.incrementAndGet() == 1)(1))))
    val page = f.page(); val open = Promise[Boolean]()
    // Stop from inside construction, when the outer row is still borrowed.
    val done = page.use(outer.flatMap { _ =>
      page.requestStop(); open.success(!f.seen.contains("outer closed")); Stream.Values[Future, Int](Vector(1))
    })(_.pull())
    Await.ready(done, 5.seconds); await(open.future) shouldBe true
  }
}
