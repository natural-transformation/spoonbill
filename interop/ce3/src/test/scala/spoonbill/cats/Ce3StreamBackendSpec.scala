package spoonbill.cats

import _root_.cats.effect.{IO, IOLocal}
import _root_.cats.effect.unsafe.implicits.global
import java.util.concurrent.atomic.AtomicInteger
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.concurrent.{Await, ExecutionContext, Future, Promise}
import scala.concurrent.duration.*
import spoonbill.effect.scoped.*

final class Ce3StreamBackendSpec extends AnyFlatSpec with Matchers {
  private val selected = new IO3Effect(global)
  private val backend = Ce3StreamBackend(selected)
  private def await[A](future: Future[A]): A = Await.result(future, 10.seconds)
  private def run[A](body: IO[A]): A = await(body.unsafeToFuture())

  "The Cats Effect 3 backend" should "report self-cancellation and failures even without an answer from the worker" in {
    def observe(task: => IO[Unit]): TaskExit = {
      val answer = Promise[TaskExit]()
      run(backend.run(task, IO.fromFuture(IO.pure(answer.future)))(exit => { answer.success(exit); () }))
    }
    val error = new IllegalStateException("before returning IO")
    observe(IO.canceled) shouldBe TaskExit.Canceled
    observe(throw error) shouldBe TaskExit.Failed(error)
    observe(IO.raiseError(error)) shouldBe TaskExit.Failed(error)
  }

  it should "interrupt the worker for a masked caller and report exit only after its finalizer" in {
    val exited = Promise[TaskExit]()
    val result = run(for {
      started <- IO.deferred[Unit]
      closing <- IO.deferred[Unit]
      release <- IO.deferred[Unit]
      worker = (started.complete(()) *> IO.never[Unit]).onCancel(closing.complete(()) *> release.get)
      waiting = backend.run(worker, started.get.as(7))(e => { exited.success(e); () })
      answer <- selected.uncancelable(waiting)
      _      <- closing.get
      early  <- IO(exited.isCompleted)
      _      <- release.complete(())
    } yield (answer, early))
    result shouldBe (7, false)
    await(exited.future) shouldBe TaskExit.Canceled
  }

  it should "return an immediate creator failure to its caller without an unhandled fiber error" in {
    val reports = new java.util.concurrent.ConcurrentLinkedQueue[Throwable]()
    // Run the child all the way to exit before its parent can call join.
    val immediate = new ExecutionContext {
      def execute(task: Runnable): Unit = task.run()
      def reportFailure(error: Throwable): Unit = { reports.add(error); () }
    }
    for (synchronous <- List(false, true)) {
      val failure = new Exception("create")
      val callbacks = new AtomicInteger
      def create: IO[Int] = if (synchronous) throw failure else IO.raiseError(failure)
      val transfer = backend.handoff(create)(
        _ => { callbacks.incrementAndGet(); () },
        _ => IO(callbacks.incrementAndGet()).void
      )
      run(transfer.attempt.evalOn(immediate)).left.toOption.get should be theSameInstanceAs failure
      callbacks.get() shouldBe 0
      reports.isEmpty shouldBe true
    }
  }

  it should "commit a handle produced after caller cancellation" in {
    val entered = Promise[Unit]()
    val release = Promise[Int]()
    val handle  = new AtomicInteger
    val create  = IO(entered.success(())) *> IO.fromFuture(IO.pure(release.future))
    val transfer = backend.handoff(create)(handle.set, _ => IO.raiseError(new AssertionError("unexpected rollback")))
    val (_, cancel) = transfer.unsafeToFutureCancelable()
    await(entered.future)
    val stopped = cancel()
    try stopped.isCompleted shouldBe false
    finally release.trySuccess(42)
    await(stopped)
    handle.get() shouldBe 42
  }

  it should "honor cancellation inside the creator without committing a handle" in {
    val handle = new AtomicInteger
    val create = IO.canceled *> IO.pure(42)
    val transfer = backend.handoff(create)(handle.set, _ => IO.raiseError(new AssertionError("unexpected rollback")))
    val result = run(transfer.attempt)
    handle.get() shouldBe 0
    result.left.map(_.getClass) shouldBe Left(classOf[StreamCanceled])
  }

  it should "respect a creator timeout and roll back a failed registration" in {
    val error = new IllegalStateException("registration")
    val rolledBack = new AtomicInteger
    val create = IO.never[Int].timeoutTo(30.millis, IO.pure(7))
    run(backend.handoff(create)(_ => throw error, n => IO(rolledBack.set(n))).attempt) shouldBe Left(error)
    rolledBack.get() shouldBe 7
  }

  it should "keep the registration failure primary if rollback also fails" in {
    val primary = new Exception("registration")
    val cleanup = new Exception("rollback")
    val transfer = backend.handoff(IO.pure(7))(_ => throw primary, _ => IO.raiseError(cleanup))
    run(transfer.attempt).left.toOption.get should be theSameInstanceAs primary
    primary.getSuppressed.toList shouldBe List(cleanup)
  }

  private given StreamRuntime[IO] = StreamRuntime.bind(backend)

  private final class Source extends Input[IO, Int] {
    val events = new java.util.concurrent.ConcurrentLinkedQueue[String]()
    def note(entry: String): IO[Unit] = selected.delay { events.add(entry); () }
    def read(): IO[Option[Int]] = selected.map(note("read"))(_ => Some(1))
    def interrupt(): IO[Unit] = selected.unit
    def close(): IO[Unit] = note("closed")
    def resource: Resource[IO, Input[IO, Int]] =
      Resource(_.acquire(selected.pure(this))(_.close()), _.interrupt(), _.close())
  }

  "A scoped traversal" should "inherit the caller's IOLocal and keep changes across sequential steps" in {
    summon[StreamRuntime[IO]].effect should be theSameInstanceAs selected
    val observed = run(for {
      local <- IOLocal(0)
      _     <- local.set(10)
      seen  <- IO.ref(Vector.empty[Int])
      _ <- Stream.Values[IO, Int](Vector(1, 2)).evalMap(n => local.get.map(_ + n)).foreach { n =>
        seen.update(_ :+ n) *> local.set(n)
      }
      values <- seen.get
    } yield values)
    observed shouldBe Vector(11, 13)
  }

  it should "wait for the active step to leave before closing the input on cancellation" in {
    val started = Promise[Unit]()
    val input   = new Source
    val source  = Stream.Source(input.resource)
    val consume = source.foreach { _ =>
      (IO(started.success(())) *> IO.never[Unit]).guarantee(input.note("left"))
    }
    val (_, cancel) = consume.unsafeToFutureCancelable()
    await(started.future)
    await(cancel())
    input.events.toArray.toList shouldBe List("read", "left", "closed")
  }

  it should "join an interrupted pull, fold or foreach before its enclosing bracket closes" in {
    checkInterrupted { (page, source, write, close) =>
      page.open(source.evalMap(n => write.as(n))).flatMap(_.pull().void.guarantee(close))
    }
    checkInterrupted { (page, source, write, close) =>
      page.open(source.evalMap(n => write.as(n))).flatMap(_.fold(0)(_ + _).void.guarantee(close))
    }
    checkInterrupted { (page, source, write, close) =>
      val file = Resource[IO, Unit](_.acquire(IO.unit)(_ => IO.unit), _ => IO.unit, _ => close)
      page.open(source).flatMap(cursor => page.useResource(file)(_ => cursor.foreach(_ => write)))
    }
  }

  private def checkInterrupted(read: (Scope[IO], Stream[IO, Int], IO[Unit], IO[Unit]) => IO[Unit]): Unit = {
    val input = new Source
    val next = run(Scope.scoped[IO, Option[Int]] { page =>
      for {
        entered <- IO.deferred[Unit]
        stopped <- IO.deferred[Unit]
        leave   <- IO.deferred[Unit]
        source = Stream.Source(input.resource.copy(interrupt = _ => stopped.complete(()).void))
        write = IO.uncancelable(_ => entered.complete(()) *> leave.get *> input.note("written"))
        reader <- read(page, source, write, input.note("bracket closed")).start
        _      <- entered.get
        cancel <- reader.cancel.start
        _      <- stopped.get
        // The parent can run another traversal while this one is draining.
        value <- page.use(Stream.Values[IO, Int](Vector(42)))(_.pull())
        _     <- leave.complete(())
        _     <- cancel.joinWithNever
      } yield value
    })
    next shouldBe Some(42)
    input.events.toArray.toList shouldBe List("read", "written", "closed", "bracket closed")
  }

  it should "keep a manual demand exclusive while its backend delays a completed answer" in {
    val held = Promise[Unit]()
    val delayed = new StreamBackend[IO](selected) {
      def run[A](task: => IO[Unit], answer: => IO[A])(exited: TaskExit => Unit): IO[A] =
        backend.run(task, answer)(exited).flatMap { value =>
          if (value == Some(1)) IO(held.success(())) *> IO.never[A] else IO.pure(value)
        }
      def inline[A](task: => IO[Unit], answer: => IO[A])(exited: TaskExit => Unit): IO[A] =
        backend.inline(task, answer)(exited)
      def handoff[A](create: => IO[A])(commit: A => Unit, rollback: A => IO[Unit]): IO[Unit] =
        backend.handoff(create)(commit, rollback)
    }
    val (overlap, next) = run(StreamRuntime.bind(delayed).scoped { page =>
      for {
        cursor  <- page.open(Stream.Values[IO, Int](Vector(1, 2)))
        first   <- cursor.pull().start
        _       <- IO.fromFuture(IO.pure(held.future))
        overlap <- cursor.pull().attempt
        _       <- first.cancel
        next    <- page.use(Stream.Values[IO, Int](Vector(42)))(_.pull())
      } yield (overlap, next)
    })
    overlap.left.map(_.getClass) shouldBe Left(classOf[IllegalStateException])
    next shouldBe Some(42)
  }

  it should "ignore withdrawal after a manual answer has handed the cursor to the next reader" in {
    val handedOff = Promise[Unit]()
    val delayed = new IO3Effect(global) {
      // Pause the first caller after delivery but before its finalizer.
      override def guarantee[A](task: IO[A])(finalizer: => IO[Unit]): IO[A] =
        super.guarantee(task.flatMap { value =>
          if (value == Some(1)) IO(handedOff.success(())) *> IO.never[A] else IO.pure(value)
        })(finalizer)
    }
    val next = run(StreamRuntime.bind(Ce3StreamBackend(delayed)).scoped { page =>
      for {
        entered <- IO.deferred[Unit]
        leave   <- IO.deferred[Unit]
        source = Stream.Values[IO, Int](Vector(1, 2)).evalMap { n =>
          if (n == 2) entered.complete(()) *> leave.get.as(n) else IO.pure(n)
        }
        cursor <- page.open(source)
        first  <- cursor.pull().start
        _      <- IO.fromFuture(IO.pure(handedOff.future))
        second <- cursor.pull().start
        _      <- entered.get
        _      <- first.cancel
        _      <- leave.complete(())
        value  <- second.joinWithNever
      } yield value
    })
    next shouldBe Some(2)
  }

  it should "tell the waiting caller when a foreach step cancels itself" in {
    val result = run(for {
      entered <- IO.deferred[Unit]
      proceed <- IO.deferred[Unit]
      reading <- Stream.Values[IO, Int](Vector(1)).foreach { _ =>
        entered.complete(()) *> proceed.get *> IO.canceled
      }.attempt.start
      _   <- entered.get
      _   <- proceed.complete(())
      out <- reading.joinWith(IO.raiseError(new AssertionError("the caller was canceled")))
    } yield out)
    result.left.toOption.get shouldBe a[StreamCanceled]
  }

  it should "stop a nested consumer without waiting for its blocked step to finish by itself" in {
    val result = run(for {
      entered <- IO.deferred[Scope[IO]]
      reading <- Scope.scoped[IO, Unit] { scope =>
        scope.use(Stream.Values[IO, Int](Vector(1)))(_.foreach(_ => entered.complete(scope) *> IO.never))
      }.attempt.start
      owner <- entered.get
      _     <- owner.requestStop()
      out   <- reading.joinWith(IO.raiseError(new AssertionError("the caller was canceled")))
      _     <- owner.awaitReleased()
    } yield out)
    result.left.toOption.get shouldBe a[StreamCanceled]
  }

  it should "stop a claimed transfer inside evalMap without stopping the receiving page" in
    checkIssuerStop(underSession = false)

  it should "stop a blocked foreach inside using when the independent issuer stops" in
    checkIssuerStop(underSession = true)

  private def checkIssuerStop(underSession: Boolean): Unit = {
    val input = new Source
    val session = Resource[IO, Unit](
      _.acquire(selected.unit)(_ => selected.unit), _ => selected.unit, _ => input.note("session closed")
    )
    val (issuerResult, read, next) = run(for {
      ready   <- IO.deferred[(Scope[IO], OneShot[IO, Int])]
      entered <- IO.deferred[Unit]
      issuer <- Scope.scoped[IO, Unit] { scope =>
        scope.offer(input.resource).flatMap(offer => ready.complete((scope, offer)) *> IO.never)
      }.attempt.start
      pair <- ready.get
      (owner, offer) = pair
      blocked = (entered.complete(()) *> IO.never[Int]).guarantee(input.note("left"))
      page <- Scope.scoped[IO, (Either[Throwable, Unit], Option[Int])] { page =>
        val transfer =
          if (underSession)
            page.open(Stream.using(session)(_ => offer.stream)).flatMap(_.foreach(_ => blocked.void))
          else page.open(offer.stream.evalMap(_ => blocked)).flatMap(_.pull().void)
        for {
          read <- transfer.attempt
          next <- page.use(Stream.Values[IO, Int](Vector(42)))(_.pull())
        } yield (read, next)
      }.start
      _      <- entered.get
      _      <- owner.requestStop()
      answer <- page.joinWithNever
      end    <- issuer.joinWithNever
    } yield (end, answer._1, answer._2))
    issuerResult.left.toOption.get shouldBe a[StreamCanceled]
    read.left.toOption.get shouldBe a[StreamCanceled]
    next shouldBe Some(42)
    val expected = List("read", "left", "closed") ++ Option.when(underSession)("session closed")
    input.events.toArray.toList shouldBe expected
  }

  it should "let a page return a fallback when a later pull times out" in {
    val input = new Source
    val reads = new AtomicInteger
    val plan = Stream.Source(input.resource).evalMap { n =>
      if (reads.incrementAndGet() == 1) IO.pure(n) else IO.never[Int].onCancel(input.note("left"))
    }
    val result = run(Scope.scoped[IO, (Option[Int], Option[Int])] { page =>
      page.use(plan) { cursor =>
        for {
          first <- cursor.pull()
          next  <- cursor.pull().timeoutTo(200.millis, IO.pure(Some(-1)))
        } yield (first, next)
      }
    })
    result shouldBe (Some(1), Some(-1))
    input.events.toArray.toList shouldBe List("read", "read", "left", "closed")
  }

  it should "close a source created after scope stop without reading it" in {
    val input = new Source
    val result = run(for {
      entered <- IO.deferred[Scope[IO]]
      release <- IO.deferred[Unit]
      opening <- Scope.scoped[IO, Option[Int]] { owner =>
        val create = entered.complete(owner) *> release.get.as(input)
        val source = Stream.resource[IO, Int](_.acquire(create)(_.close()))
        owner.use(source)(_.pull())
      }.attempt.start
      owner <- entered.get
      _     <- owner.requestStop()
      _     <- release.complete(())
      out   <- opening.joinWithNever
      _     <- owner.awaitReleased()
    } yield out)
    result.left.toOption.get shouldBe a[StreamCanceled]
    input.events.toArray.toList shouldBe List("closed")
  }

  it should "report an opening failure once if interruption withdraws its waiting caller during delivery" in {
    val reports = new java.util.concurrent.ConcurrentLinkedQueue[Throwable]()
    val failed = new IllegalStateException("opening failed")
    val paused = Promise[Unit]()
    val release = Promise[Unit]()
    val scope = Promise[Scope[IO]]()
    val delayed = new IO3Effect(global) {
      override def fail[A](error: Throwable): IO[A] =
        if (error ne failed) super.fail[A](error)
        else IO(paused.trySuccess(())) *> IO.fromFuture(IO.pure(release.future)) *> super.fail[A](error)
    }
    val runtime = StreamRuntime.bind(Ce3StreamBackend(delayed), e => { reports.add(e); () })
    val plan = Stream.resource[IO, Int](_ => IO.raiseError(failed))
    val outcome = runtime.scoped(owner => IO(scope.success(owner)) *> owner.open(plan)).attempt.unsafeToFuture()
    try {
      await(paused.future)
      run(await(scope.future).requestStop())
      await(outcome).left.toOption.get shouldBe a[StreamCanceled]
      reports.toArray.toList shouldBe List(failed)
    } finally release.trySuccess(())
  }
}
