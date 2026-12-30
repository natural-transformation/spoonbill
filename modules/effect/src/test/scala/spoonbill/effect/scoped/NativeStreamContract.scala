package spoonbill.effect.scoped

import java.nio.file.{Files as JavaFiles}
import java.util.concurrent.{ConcurrentLinkedQueue, CountDownLatch, TimeUnit}
import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger}
import scala.concurrent.{Await, ExecutionContext, Future, Promise}
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*
import scala.util.{Failure, Try}
import spoonbill.effect.Effect

/**
 * Real native fibers execute the same 216 terminal histories and 16 delivery
 * races on each backend. Latches control stop and release.
 */
abstract class NativeStreamContract[F[_]](native: StreamBackend[F]) extends TransferContract[F](native) with ReceiptContract {
  receiptTests(native)
  private val f = native.effect
  private val limit = 10.seconds

  private enum Shape { case Direct, Using, Nested, Offer, UsingOffer, Merge }
  private enum Fault { case AfterDeposit, Read, Eval, Close, LateRead }

  "Release and outcome" - {
    for {
      shape <- Shape.values
      fault <- Fault.values
      stop <- List(false, true)
      linked <- List(false, true)
      secondary <- List(false, true) if !secondary || fault != Fault.Close
    } {
      s"$shape $fault with stop=$stop use=$linked secondary=$secondary" in {
        terminal(shape, fault, stop, linked, secondary)
      }
    }
  }

  private def terminal(shape: Shape, fault: Fault, stop: Boolean, linked: Boolean, secondary: Boolean): Unit = {
    val reports = new ConcurrentLinkedQueue[Throwable]
    val runtime = StreamRuntime.bind(native, e => { reports.add(e); () })
    val owner = Promise[Scope[F]]()
    val entered = Promise[Unit]()
    val gate = Promise[Unit]()
    val closes = new AtomicInteger
    val error = new Exception(s"primary $fault")
    val closeError = new Exception("cleanup")

    // Hold late reads before they fail. In all other cases hold close,
    // so the primary outcome is already determined when the parent stops.
    def blocked: F[Unit] = f.uncancelable(f.promise[Unit] { notify =>
      gate.future.onComplete(t => notify(t.toEither))(ExecutionContext.parasitic)
      entered.trySuccess(())
      ()
    })
    val input = new Input[F, Int] {
      def read(): F[Option[Int]] = fault match {
        case Fault.Read => f.fail(error)
        case Fault.LateRead => f.uncancelable(f.flatMap(blocked)(_ => f.fail(error)))
        case Fault.Close => f.none
        case _ => f.pure(Some(7))
      }
      def close(): F[Unit] = f.flatMap(f.delay(closes.incrementAndGet())) { _ =>
        f.flatMap(if (fault == Fault.LateRead) f.unit else blocked) { _ =>
          if (secondary) f.fail(closeError) else if (fault == Fault.Close) f.fail(error) else f.unit
        }
      }
      def interrupt(): F[Unit] = f.unit
    }
    val resource = Resource[F, Input[F, Int]](
      o =>
        f.flatMap(o.acquire(f.pure(input))(_.close()))(_ => if (fault == Fault.AfterDeposit) f.fail(error) else f.unit),
      _.interrupt(),
      _.close()
    )
    val session = Resource[F, Unit](_.acquire(f.unit)(_ => f.unit), _ => f.unit, _ => f.unit)
    val outcome = f.toFuture(runtime.scoped { root =>
      owner.success(root)
      def run(source: Stream[F, Int]): F[Option[Int]] = {
        val joined = shape match {
          case Shape.Using | Shape.UsingOffer => Stream.using(session)(_ => source)
          case Shape.Nested => Stream.using(session)(_ => Stream.using(session)(_ => source))
          case Shape.Merge => Stream.Values[F, Int](Vector(1)).flatMap(_ => source)
          case Shape.Direct | Shape.Offer => source
        }
        val plan = if (fault == Fault.Eval) joined.evalMap(_ => f.fail[Int](error)) else joined
        if (linked) root.use(plan)(_.pull()) else f.flatMap(root.open(plan))(_.pull())
      }
      if (shape == Shape.Offer || shape == Shape.UsingOffer) f.flatMap(root.offer(resource))(o => run(o.stream))
      else run(Stream.Source(resource))
    })
    val page = Await.result(owner.future, limit)
    try {
      Await.result(entered.future, limit)
      if (stop) Await.result(f.toFuture(page.requestStop()), limit)
    } finally gate.trySuccess(())

    val result = Await.ready(outcome, limit).value.get
    val cleanup = Await.ready(f.toFuture(page.awaitReleased()), limit).value.get
    assert(result.isFailure)
    assert(closes.get() == 1)
    assert(page.activeChildren == 0)
    val failures = if (secondary) List(error, closeError) else List(error)
    assert(reports.asScala.forall(failures.contains))
    // awaitReleased is optional. Only the result and reporter count as delivery.
    assert(cleanup.failed.toOption.forall(failures.contains))
    for (cause <- failures) {
      val answered = result.failed.toOption.exists(_ eq cause)
      val receipts = reports.asScala.count(_ eq cause) + (if (answered) 1 else 0)
      assert(receipts == 1, s"$cause, result=$result cleanup=$cleanup reports=$reports")
    }
  }

  "An interrupted opening returns only after its setup has ended" - {
    for (call <- List("open", "offer", "hub")) call in opening(call)
  }

  for (throws <- List(false, true))
    s"A creator ${if (throws) "throwing" else "failing"} after the owner stops reports the original error once" in lateFailure(throws)

  private def lateFailure(throws: Boolean): Unit = {
    val reports = new ConcurrentLinkedQueue[Throwable]
    val runtime = StreamRuntime.bind(native, e => { reports.add(e); () })
    val owner = Promise[Scope[F]]()
    val entered = Promise[Effect.Promise[Unit]]()
    val error = new IllegalStateException("late creation failure")
    val answer = f.promise[Unit] { reply => entered.success(reply); () }
    // On ZIO an exception inside map is a defect. After the stop its cause
    // also contains the interruption, and both observers must see the error.
    val create = if (throws) f.map(answer)(_ => throw error) else answer
    val resource = Resource[F, Unit](_.acquire(create)(_ => f.unit), _ => f.unit, _ => f.unit)
    val page = f.toFuture(runtime.scoped { root =>
      owner.success(root)
      root.useResource(resource)(_ => f.unit)
    })
    val reply = Await.result(entered.future, limit)
    val root = Await.result(owner.future, limit)
    try Await.result(f.toFuture(root.requestStop()), limit)
    finally reply(if (throws) Right(()) else Left(error))
    assert(Await.result(page.failed, limit).isInstanceOf[StreamCanceled])
    assert(root.activeChildren == 0)
    assert(reports.asScala.toList == List(error))
  }

  /**
   * The creation uses a handle of the caller's bracket, as a query uses its
   * connection. A stop must not let that bracket close during the creation.
   */
  private def opening(call: String): Unit = {
    val events = new ConcurrentLinkedQueue[String]
    def note(event: String): F[Unit] = f.delay { events.add(event); () }
    val owner = Promise[Scope[F]]()
    val entered = Promise[Unit]()
    val gate = Promise[Unit]()
    val closed = Promise[Unit]()
    val creating = f.uncancelable(f.flatMap(f.promise[Unit] { notify =>
      gate.future.onComplete(t => notify(t.toEither))(ExecutionContext.parasitic)
      entered.trySuccess(())
      ()
    })(_ => note("created")))
    val input = new Input[F, Int] {
      def read(): F[Option[Int]] = f.none
      def interrupt(): F[Unit] = f.unit
      def close(): F[Unit] = note("input closed")
    }
    val resource = Resource[F, Input[F, Int]](_.acquire(f.map(creating)(_ => input))(_.close()), _.interrupt(), _.close())
    val page = f.toFuture(StreamRuntime.bind(native, _ => ()).scoped[Unit] { root =>
      owner.success(root)
      val opened = call match {
        case "open"  => f.map(root.open(Stream.Source(resource)))(_ => ())
        case "offer" => f.map(root.offer(resource))(_ => ())
        case _       => f.map(root.hub(Stream.Source(resource), Capacity.from(1).get))(_ => ())
      }
      f.guarantee(opened)(f.flatMap(note("bracket closed"))(_ => f.delay { closed.success(()); () }))
    })
    try {
      Await.result(entered.future, limit)
      Await.result(f.toFuture(Await.result(owner.future, limit).requestStop()), limit)
      // An early close comes at once. Give it a moment before the creation may end.
      Try(Await.ready(closed.future, 100.millis))
    } finally gate.trySuccess(())
    Await.ready(page, limit)
    assert(events.asScala.toList == List("created", "input closed", "bracket closed"))
  }

  "An interrupted read finishes registering before the handle closes" in {
    val owner = Promise[Scope[F]]()
    val entered, interrupted, gate, closed = new CountDownLatch(1)
    val events = new ConcurrentLinkedQueue[String]
    val input = new Input[F, Int] {
      def read(): F[Option[Int]] = f.promise { _ =>
        entered.countDown()
        assert(gate.await(limit.toSeconds, TimeUnit.SECONDS))
        events.add("registered")
        ()
      }
      def interrupt(): F[Unit] = f.delay(interrupted.countDown())
      def close(): F[Unit] = f.delay { events.add("closed"); closed.countDown() }
    }
    val source = Stream.resource[F, Int](_.acquire(f.pure(input))(_.close()))
    val page = f.toFuture(StreamRuntime.bind(native).scoped { root =>
      owner.success(root)
      root.use(source)(_.pull())
    })
    try {
      assert(entered.await(limit.toSeconds, TimeUnit.SECONDS))
      Await.result(f.toFuture(Await.result(owner.future, limit).requestStop()), limit)
      assert(interrupted.await(limit.toSeconds, TimeUnit.SECONDS))
      // Allow an incorrectly detached finalizer to run while registration
      // is still using the handle. The read never receives a callback.
      closed.await(100, TimeUnit.MILLISECONDS)
    } finally gate.countDown()
    assert(Await.result(page.failed, limit).isInstanceOf[StreamCanceled])
    assert(events.asScala.toList == List("registered", "closed"))
  }

  "Failure delivery" - {
    for {
      before <- List(true, false)
      path <- List("open", "read", "offer", "after")
      stop <- List(false, true)
    } {
      s"$path with stop=$stop beforeAcceptance=$before" in {
        delivery(before, path, stop)
      }
    }
  }

  /**
   * Delay lifting the error or propagating the accepted result. Only withdrawal
   * before acceptance transfers notification to the reporter.
   */
  private def delivery(beforeAcceptance: Boolean, path: String, stop: Boolean): Unit = {
    val reports = new ConcurrentLinkedQueue[Throwable]
    val failed = new IllegalStateException("opening failed")
    val paused = Promise[Unit]()
    val gate = Promise[Unit]()
    val scope = Promise[Scope[F]]()
    val base = native.effect
    def await[A](f: Future[A]): A = Await.result(f, limit)
    val forwarded = new AtomicBoolean
    val selected = new Effect[F] {
      export base.{
        pure,
        delay,
        uncancelable,
        unit,
        never,
        promise,
        promiseF,
        flatMap,
        map,
        recover,
        recoverF,
        start,
        blocking,
        fork,
        sequence,
        runAsync,
        run,
        toFuture
      }
      override def guarantee[A](task: F[A])(fin: => F[Unit]) = base.guarantee(task)(fin)
      def pause[A](body: => F[A]): F[A] = base.flatMap(base.promise[Unit] { cb =>
        gate.future.onComplete(t => cb(t.toEither))(ExecutionContext.parasitic)
        paused.trySuccess(())
        ()
      })(_ => body)
      def fail[A](error: Throwable): F[A] = if (error ne failed) base.fail(error)
      else if (beforeAcceptance) pause(base.fail(error))
      else { forwarded.set(true); base.fail(error) }
      def fromTry[A](v: => Try[A]): F[A] = {
        val x = v
        if ((x == Failure(failed)) && forwarded.get) pause(base.fromTry(x)) else base.fromTry(x)
      }
    }
    val runtime = StreamRuntime.bind(observing(selected), e => { reports.add(e); () })
    val input = new Input[F, Int] {
      def read() = base.fail[Option[Int]](failed)
      def interrupt() = base.unit
      def close() = base.unit
    }
    val res = Resource[F, Input[F, Int]](
      o =>
        path match {
          case "open" | "offer" => base.fail(failed)
          case "after" => base.flatMap(o.acquire(base.pure(input))(_.close()))(_ => base.fail(failed))
          case _ => o.acquire(base.pure(input))(_.close())
        },
      _.interrupt(),
      _.close()
    )
    val run = base.toFuture(runtime.scoped[Unit] { owner =>
      scope.success(owner)
      if (path == "offer") base.map(owner.offer(res))(_ => ())
      else base.flatMap(owner.open(Stream.Source(res)))(cursor => base.map(cursor.pull())(_ => ()))
    })
    val owner = await(scope.future)
    val result = try {
      await(paused.future)
      if (stop) await(base.toFuture(owner.requestStop())) else gate.success(())
      Try(await(run))
    } finally gate.trySuccess(())
    val logged = reports.toArray.toList
    val wanted = if (stop && beforeAcceptance) List(failed) else Nil
    assert(if (stop) result.failed.get.isInstanceOf[StreamCanceled] else result == Failure(failed))
    assert(logged == wanted)
  }

  private def observing(selected: Effect[F]): StreamBackend[F] = new StreamBackend[F](selected) {
    override def observeFailure[A](task: F[A])(record: Throwable => Unit) = native.observeFailure(task)(record)
    def run[A](t: => F[Unit], a: => F[A])(cb: TaskExit => Unit) = native.run(t, a)(cb)
    def inline[A](t: => F[Unit], a: => F[A])(cb: TaskExit => Unit) = native.inline(t, a)(cb)
    def handoff[A](c: => F[A])(commit: A => Unit, rollback: A => F[Unit]) = native.handoff(c)(commit, rollback)
  }

  // Cats Effect can request cancellation here. ZIO exposes the current
  // interruption status directly. Both probes run inside the actual read.
  protected def fileReadProbe: F[Unit]

  "A file read protects its blocking call from interruption" in {
    val reading = new AtomicBoolean(false)
    val read = new AtomicBoolean(false)
    val instrumented = new Effect[F] {
      export f.{
        pure, delay, uncancelable, unit, never, promise, promiseF, flatMap, map,
        recover, recoverF, start, fail, fromTry, fork, sequence, runAsync, run, toFuture
      }
      override def guarantee[A](task: F[A])(fin: => F[Unit]) = f.guarantee(task)(fin)
      def blocking[A](body: => A)(implicit ec: ExecutionContext): F[A] =
        if (reading.compareAndSet(true, false)) f.flatMap(fileReadProbe) { _ =>
          f.blocking { val value = body; read.set(true); value }
        }
        else f.blocking(body)
    }
    val file = JavaFiles.createTempFile("scoped-read", ".txt")
    try {
      JavaFiles.writeString(file, "line\n")
      val result = StreamRuntime.bind(observing(instrumented)).scoped { owner =>
        f.flatMap(owner.open(Stream.Lines(file))) { cursor =>
          reading.set(true)
          cursor.pull()
        }
      }
      val answer = Await.ready(f.toFuture(result), limit).value.get
      assert(read.get(), s"the blocking read never returned, result $answer")
      assert(answer.fold(_.isInstanceOf[StreamCanceled], _.contains("line")))
    } finally JavaFiles.deleteIfExists(file)
  }

  // A controlled deadline settles the answer first. Wait for actual worker
  // exit so the next queue operation observes the cancellation finalizer.
  private def interruptWait[A](wait: F[A], deadline: Promise[Unit]): Unit = {
    val left = Promise[TaskExit]()
    val expired = f.promise[Unit] { resume =>
      deadline.future.onComplete(t => resume(t.toEither))(ExecutionContext.parasitic)
    }
    val result = native.run(f.map(wait)(_ => ()), expired)(exit => { left.trySuccess(exit); () })
    Await.result(f.toFuture(result), limit)
    assert(Await.result(left.future, limit) == TaskExit.Canceled)
  }

  "A root whose host leaves reports both the undelivered body failure and the distinct close failure" in {
    val reports = new ConcurrentLinkedQueue[Throwable]
    val failed = new Exception("body")
    val cleanup = new Exception("close")
    val leave = Promise[Unit]()
    // Hold the failed answer after the worker has exited but before the
    // supervisor can deliver it. Only cancellation can release this wait.
    val withheld = new StreamBackend[F](f) {
      export native.{handoff, inline, observeFailure}
      def run[A](task: => F[Unit], answer: => F[A])(exited: TaskExit => Unit): F[A] =
        f.recoverF(native.run(task, answer)(exited)) {
          case e if e eq failed =>
            f.flatMap(f.delay { leave.success(()); () })(_ => f.never[A])
        }
    }
    val runtime = StreamRuntime.bind(withheld, e => { reports.add(e); () })
    val input = new Input[F, Int] {
      def read() = f.none
      def interrupt() = f.unit
      def close() = f.fail[Unit](cleanup)
    }
    val source = Stream.resource[F, Int](_.acquire(f.pure(input))(_.close()))
    val page = runtime.scoped[Unit](root => f.flatMap(root.open(source))(_ => f.fail(failed)))
    interruptWait(page, leave)
    assert(reports.asScala.toList.size == 2 && reports.asScala.toSet == Set(failed, cleanup))
  }

  for (before <- List(true, false)) {
    s"A canceled receipt waiter leaves the failure outstanding (before storage=$before)" in {
      val reports = new ConcurrentLinkedQueue[Throwable]
      val failure = new Exception("write")
      val runtime = StreamRuntime.bind(native, e => { reports.add(e); () })
      val enter, release, deadline = Promise[Unit]()
      val slot = Promise[TransferReceipt[F]]()
      val target = new Sink[F, Int] {
        def write(value: Int): F[Unit] = f.delayAsync {
          enter.success(())
          f.flatMap(StreamControl.await(release)(using f))(_ => f.fail(failure))
        }
        def finish(): F[Unit] = f.fail(new AssertionError("finish after failure"))
      }
      val sink = Resource[F, Sink[F, Int]](_.acquire(f.pure(target))(_ => f.unit), _ => f.unit, _ => f.unit)
      val transfer = f.toFuture(runtime.scoped { page =>
        val receipt = page.newReceipt()
        slot.success(receipt)
        receipt.transfer(Stream.Values(Vector(1)), sink)
      })
      val receipt = Await.result(slot.future, limit)
      val waiter = f.flatMap(f.delay { if (before) deadline.success(()) })(_ =>
        f.flatMap(receipt.outcome) { _ =>
          deadline.trySuccess(())
          f.never[Unit]
        }
      )
      try {
        Await.result(enter.future, limit)
        if (!before) release.success(())
        interruptWait(waiter, deadline)
        receipt.end()
      } finally release.trySuccess(())
      val stored = Await.result(transfer, limit)
      assert(Await.result(f.toFuture(receipt.outcome), limit) == stored)
      assert(stored.primary.exists(c => StreamControl.error(c) eq failure))
      assert(!receipt.handled(stored.primary.get))
      assert(reports.asScala.toList == List(failure))
    }
  }

  "A queue removes an interrupted offer before it can take a freed slot" in {
    val armed = new AtomicBoolean(false)
    val registered = Promise[Unit]()
    val q = new StreamQueue[F, Int](f, Capacity.from(1).get, () => {
      // Registration and cancellation use the same monitor. Withdrawal
      // cannot overtake the insertion once this check starts.
      if (armed.get()) registered.trySuccess(())
      true
    })
    def run[A](body: F[A]): A = Await.result(f.toFuture(body), limit)
    assert(run(q.offer(1)))
    armed.set(true)
    interruptWait(q.offer(2), registered)
    val values = StreamRuntime.bind(native).scoped { scope =>
      scope.use(Stream.Source(q.input(() => true))) { cursor =>
        f.flatMap(cursor.pull()) { first =>
          f.flatMap(q.stop())(_ => f.map(cursor.pull())(second => first -> second))
        }
      }
    }
    assert(run(values) == (Some(1), None))
  }

  "A queue poll can time out while the session closes and wait again for the same result" in {
    val closing = Promise[Unit]()
    val finish = Promise[Unit]()
    val session = Resource[F, Unit](
      _.acquire(f.unit)(_ => f.unit),
      _ => f.unit,
      _ => f.promise[Unit] { resume =>
        finish.future.onComplete(t => resume(t.toEither))(ExecutionContext.parasitic)
        closing.trySuccess(())
        ()
      }
    )
    val operation = StreamRuntime.bind(native).scoped { page =>
      f.flatMap(page.queue[Int](Capacity.from(1).get)) { q =>
        f.flatMap(q.offer(42))(_ => page.use(Stream.using(session)(_ => q.stream))(_.pull()))
      }
    }
    // Start the pull once. Each timeout applies only to a join.
    val pending = Await.result(f.toFuture(f.start(operation)(ExecutionContext.global)), limit)
    try {
      Await.result(closing.future, limit)
      val waiting = Promise[Unit]()
      interruptWait(f.flatMap(f.delay(waiting.success(())))(_ => pending.join()), waiting)
    } finally finish.trySuccess(())
    assert(Await.result(f.toFuture(pending.join()), limit).contains(42))
  }
}
