package spoonbill.zio

import _root_.zio.{Exit, Fiber, FiberRef, Promise, Ref, Runtime, Task, UIO, ZIO, ZScope}
import _root_.zio.clock.Clock
import _root_.zio.duration.Duration
import java.util.concurrent.atomic.AtomicInteger
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.concurrent.{Await, Promise as Signal}
import scala.concurrent.duration.DurationInt
import spoonbill.effect.scoped.*

final class Zio1StreamBackendSpec extends AnyFlatSpec with Matchers {
  private val selected = taskEffectInstance(Runtime.default)
  private val backend = Zio1StreamBackend[Any](selected)
  private def run[A](body: Task[A]): A = Await.result(selected.toFuture(body), 10.seconds)

  for (closedFirst <- List(false, true)) {
    "The worker scope" should s"deliver its own defect or its task result once (closedFirst=$closedFirst)" in {
      val error = new IllegalStateException("worker ended without returning a task exit")
      type WorkerExit = Exit[Nothing, Exit[Throwable, Unit]]
      val exits: List[WorkerExit] = List(Exit.die(error), Exit.succeed(Exit.fail(error)), Exit.succeed(Exit.unit))
      for (exit <- exits) {
        val seen = new java.util.concurrent.ConcurrentLinkedQueue[Exit[Throwable, Unit]]()
        run(for {
          open <- ZScope.make[WorkerExit]
          watch = Zio1StreamBackend.watch(open.scope)(outcome => { seen.add(outcome); () })
          _ <- if (closedFirst) open.close(exit) *> watch else watch *> open.close(exit)
          _ <- open.close(Exit.succeed(Exit.unit))
        } yield ())
        seen.toArray.toList shouldBe List(exit.flatten)
      }
    }
  }

  "The ZIO 1 backend" should "report self-interruption, defects and errors that produce no answer" in {
    def observe(task: => Task[Unit]): TaskExit = {
      val answer = Signal[TaskExit]()
      run(backend.run(task, ZIO.fromFuture(_ => answer.future))(exit => { answer.success(exit); () }))
    }
    val error = new IllegalStateException("before returning ZIO")
    observe(ZIO.interrupt) shouldBe TaskExit.Canceled
    observe(throw error) shouldBe TaskExit.Failed(error)
    observe(ZIO.die(error)) shouldBe TaskExit.Failed(error)
    observe(ZIO.fail(error)) shouldBe TaskExit.Failed(error)
  }

  it should "interrupt the worker for a masked caller and report exit only after its finalizer" in {
    val exited = Signal[TaskExit]()
    val result = run(for {
      started <- Promise.make[Nothing, Unit]
      closing <- Promise.make[Nothing, Unit]
      release <- Promise.make[Nothing, Unit]
      worker = (started.succeed(()) *> ZIO.never).ensuring(closing.succeed(()) *> release.await)
      waiting = backend.run(worker, started.await.as(7))(e => { exited.success(e); () })
      answer <- selected.uncancelable(waiting)
      _      <- closing.await
      early  <- ZIO.succeed(exited.isCompleted)
      _      <- release.succeed(())
    } yield (answer, early))
    result shouldBe (7, false)
    Await.result(exited.future, 10.seconds) shouldBe TaskExit.Canceled
  }

  it should "commit a handle produced after caller interruption" in {
    val handle = new AtomicInteger
    run(for {
      entered <- Promise.make[Nothing, Unit]
      release <- Promise.make[Nothing, Int]
      create = entered.succeed(()) *> release.await
      fiber <- backend.handoff(create)(handle.set, _ => ZIO.dieMessage("unexpected rollback")).fork
      _     <- entered.await
      stop  <- fiber.interrupt.fork
      _     <- stop.status.repeatUntil(s => s.isDone || s.isInstanceOf[Fiber.Status.Suspended])
      _     <- release.succeed(42)
      _     <- stop.join
    } yield ())
    handle.get() shouldBe 42
  }

  it should "respect a creator timeout and roll back a failed registration" in {
    val error = new IllegalStateException("registration")
    val rolledBack = new AtomicInteger
    val create = ZIO.never.timeout(Duration.fromMillis(30)).provideLayer(Clock.live).map(_.getOrElse(7))
    val transfer = backend.handoff(create)(_ => throw error, n => ZIO.succeed(rolledBack.set(n)))
    run(transfer.uninterruptible.either) shouldBe Left(error)
    rolledBack.get() shouldBe 7
  }

  it should "keep a creator's native interruption distinct from a typed cancellation error" in {
    val reports = new java.util.concurrent.ConcurrentLinkedQueue[Throwable]()
    val host = Runtime.default.withReportFailure(cause => cause.dieOption.foreach(e => { reports.add(e); () }))
    val effect = taskEffectInstance(host)
    val runtime = StreamRuntime.bind(Zio1StreamBackend[Any](effect), e => { reports.add(e); () })
    def create(task: Task[Unit]): Throwable = {
      val resource = Resource[Task, Unit](_.acquire(task)(_ => ZIO.unit), _ => ZIO.unit, _ => ZIO.unit)
      val result = runtime.scoped(_.useResource(resource)(_ => ZIO.unit)).either
      Await.result(effect.toFuture(result), 10.seconds).left.toOption.get
    }
    val error = new java.util.concurrent.CancellationException("application")
    create(ZIO.interrupt) shouldBe a[StreamCanceled]
    create(ZIO.fail(error)) should be theSameInstanceAs error
    create(ZIO.die(error)) should be theSameInstanceAs error
    reports.isEmpty shouldBe true
  }

  it should "preserve the typed failure when a finalizer also dies" in {
    val failure = new IllegalStateException("application")
    val cleanup = new IllegalStateException("finalizer")
    val observed = new java.util.concurrent.ConcurrentLinkedQueue[Throwable]()
    val task = backend.observeFailure(ZIO.fail(failure).ensuring(ZIO.die(cleanup)))(e => { observed.add(e); () })
    val answer = Signal[TaskExit]()
    val exit = run(backend.run(task, ZIO.fromFuture(_ => answer.future))(e => { answer.success(e); () }))
    exit shouldBe TaskExit.Failed(failure)
    observed.toArray.toList shouldBe List(failure)
  }

  it should "deliver the same defect once when a parallel sibling is interrupted" in {
    val reports = new java.util.concurrent.ConcurrentLinkedQueue[Throwable]()
    val runtime = StreamRuntime.bind(backend, e => { reports.add(e); () })
    val error = new IllegalStateException("parallel")
    val parallel: Task[Unit] = Promise.make[Nothing, Unit].flatMap { started =>
      val fails: Task[Unit] = started.await.map(_ => throw error)
      fails.zipPar(started.succeed(()) *> ZIO.never.interruptible).unit
    }
    def page(create: Task[Unit], use: Task[Unit], close: Task[Unit]): Throwable = {
      val resource = Resource[Task, Unit](_.acquire(create)(_ => ZIO.unit), _ => ZIO.unit, _ => close)
      run(runtime.scoped(_.useResource(resource)(_ => use)).either).left.toOption.get
    }
    page(parallel, ZIO.unit, ZIO.unit) should be theSameInstanceAs error
    page(ZIO.unit, parallel, ZIO.unit) should be theSameInstanceAs error
    page(ZIO.unit, ZIO.unit, parallel) should be theSameInstanceAs error
    reports.isEmpty shouldBe true
    // The failed commit retains the rollback defect as a suppressed error.
    val commit = new IllegalStateException("commit")
    run(backend.handoff(ZIO.succeed(7))(_ => throw commit, _ => parallel).either) shouldBe Left(commit)
    commit.getSuppressed.toList shouldBe List(error)
  }

  private given StreamRuntime[Task] = StreamRuntime.bind(backend)

  private final class Source extends Input[Task, Int] {
    val events = new java.util.concurrent.ConcurrentLinkedQueue[String]()
    def note(entry: String): UIO[Unit] = ZIO.succeed { events.add(entry); () }
    def read(): Task[Option[Int]] = selected.map(note("read"))(_ => Some(1))
    def interrupt(): Task[Unit] = selected.unit
    def close(): Task[Unit] = note("closed")
    def resource: Resource[Task, Input[Task, Int]] =
      Resource(_.acquire(selected.pure(this))(_.close()), _.interrupt(), _.close())
  }

  "A scoped traversal" should "inherit the caller's FiberRef and keep changes across sequential steps" in {
    summon[StreamRuntime[Task]].effect should be theSameInstanceAs selected
    val observed = run(for {
      local <- FiberRef.make(0)
      _     <- local.set(10)
      seen  <- Ref.make(Vector.empty[Int])
      _ <- Stream.Values[Task, Int](Vector(1, 2)).evalMap(n => local.get.map(_ + n)).foreach { n =>
        seen.update(_ :+ n) *> local.set(n)
      }
      values <- seen.get
    } yield values)
    observed shouldBe Vector(11, 13)
  }

  it should "wait for the active step to leave before closing the input on interruption" in {
    val input  = new Source
    val source = Stream.Source(input.resource)
    run(for {
      started <- Promise.make[Nothing, Unit]
      consumer <- source.foreach { _ =>
        (started.succeed(()) *> ZIO.never).ensuring(input.note("left"))
      }.fork
      _ <- started.await
      _ <- consumer.interrupt
    } yield ())
    input.events.toArray.toList shouldBe List("read", "left", "closed")
  }

  it should "join an interrupted pull, fold or foreach before its enclosing bracket closes" in {
    checkInterrupted { (page, source, write, close) =>
      page.open(source.evalMap(n => write.as(n))).flatMap(_.pull().unit.ensuring(close))
    }
    checkInterrupted { (page, source, write, close) =>
      page.open(source.evalMap(n => write.as(n))).flatMap(_.fold(0)(_ + _).unit.ensuring(close))
    }
    checkInterrupted { (page, source, write, close) =>
      val file = Resource[Task, Unit](_.acquire(selected.unit)(_ => selected.unit), _ => selected.unit, _ => close)
      page.open(source).flatMap(cursor => page.useResource(file)(_ => cursor.foreach(_ => write)))
    }
  }

  private def checkInterrupted(read: (Scope[Task], Stream[Task, Int], UIO[Unit], UIO[Unit]) => Task[Unit]): Unit = {
    val input = new Source
    val next = run(Scope.scoped[Task, Option[Int]] { page =>
      for {
        entered <- Promise.make[Nothing, Unit]
        stopped <- Promise.make[Nothing, Unit]
        leave   <- Promise.make[Nothing, Unit]
        source = Stream.Source(input.resource.copy(interrupt = _ => stopped.succeed(()).unit))
        write = (entered.succeed(()) *> leave.await *> input.note("written")).uninterruptible
        reader <- read(page, source, write, input.note("bracket closed")).fork
        _      <- entered.await
        cancel <- reader.interrupt.fork
        _      <- stopped.await
        // The parent can run another traversal while this one is draining.
        value <- page.use(Stream.Values[Task, Int](Vector(42)))(_.pull())
        _     <- leave.succeed(())
        _     <- cancel.join
      } yield value
    })
    next shouldBe Some(42)
    input.events.toArray.toList shouldBe List("read", "written", "closed", "bracket closed")
  }

  it should "tell the waiting caller when a foreach step interrupts itself" in {
    val result = run(for {
      entered <- Promise.make[Nothing, Unit]
      proceed <- Promise.make[Nothing, Unit]
      reading <- Stream.Values[Task, Int](Vector(1)).foreach { _ =>
        entered.succeed(()) *> proceed.await *> ZIO.interrupt
      }.either.fork
      _   <- entered.await
      _   <- proceed.succeed(())
      out <- reading.join
    } yield out)
    result.left.toOption.get shouldBe a[StreamCanceled]
  }

  it should "stop a nested consumer without waiting for its blocked step to finish by itself" in {
    val result = run(for {
      entered <- Promise.make[Nothing, Scope[Task]]
      reading <- Scope.scoped[Task, Unit] { scope =>
        scope.use(Stream.Values[Task, Int](Vector(1)))(_.foreach(_ => entered.succeed(scope) *> ZIO.never))
      }.either.fork
      owner <- entered.await
      _     <- owner.requestStop()
      out   <- reading.join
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
    val session = Resource[Task, Unit](
      _.acquire(selected.unit)(_ => selected.unit), _ => selected.unit, _ => input.note("session closed")
    )
    val (issuerResult, read, next) = run(for {
      ready   <- Promise.make[Nothing, (Scope[Task], OneShot[Task, Int])]
      entered <- Promise.make[Nothing, Unit]
      issuer <- Scope.scoped[Task, Unit] { scope =>
        scope.offer(input.resource).flatMap(offer => ready.succeed((scope, offer)) *> ZIO.never)
      }.either.fork
      pair <- ready.await
      (owner, offer) = pair
      blocked = (entered.succeed(()) *> ZIO.never).ensuring(input.note("left"))
      page <- Scope.scoped[Task, (Either[Throwable, Unit], Option[Int])] { page =>
        val transfer =
          if (underSession)
            page.open(Stream.using(session)(_ => offer.stream)).flatMap(_.foreach(_ => blocked))
          else page.open(offer.stream.evalMap[Int](_ => blocked)).flatMap(_.pull().unit)
        for {
          read <- transfer.either
          next <- page.use(Stream.Values[Task, Int](Vector(42)))(_.pull())
        } yield (read, next)
      }.fork
      _      <- entered.await
      _      <- owner.requestStop()
      answer <- page.join
      end    <- issuer.join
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
      if (reads.incrementAndGet() == 1) ZIO.succeed(n) else ZIO.never.ensuring(input.note("left"))
    }
    val result = run(Scope.scoped[Task, (Option[Int], Option[Int])] { page =>
      page.use(plan) { cursor =>
        for {
          first <- cursor.pull()
          next  <- cursor.pull().timeout(Duration.fromMillis(200)).provideLayer(Clock.live)
        } yield (first, next.getOrElse(Some(-1)))
      }
    })
    result shouldBe (Some(1), Some(-1))
    input.events.toArray.toList shouldBe List("read", "read", "left", "closed")
  }

  it should "close a source created after scope stop without reading it" in {
    val input = new Source
    val result = run(for {
      entered <- Promise.make[Nothing, Scope[Task]]
      release <- Promise.make[Nothing, Unit]
      opening <- Scope.scoped[Task, Option[Int]] { owner =>
        val create = entered.succeed(owner) *> release.await.as(input)
        val source = Stream.resource[Task, Int](_.acquire(create)(_.close()))
        owner.use(source)(_.pull())
      }.either.fork
      owner <- entered.await
      _     <- owner.requestStop()
      _     <- release.succeed(())
      out   <- opening.join
      _     <- owner.awaitReleased()
    } yield out)
    result.left.toOption.get shouldBe a[StreamCanceled]
    input.events.toArray.toList shouldBe List("closed")
  }
}
