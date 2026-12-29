package spoonbill.effect.scoped

import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger}
import org.scalatest.freespec.AnyFreeSpec
import scala.concurrent.{Await, ExecutionContext, Future, Promise}
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*
import scala.util.{Failure, Try}
import spoonbill.effect.Effect

/**
 * Real native fibers execute the same 216 terminal histories and 16 delivery
 * races on each backend. Latches control stop and release.
 */
abstract class NativeStreamContract[F[_]](native: StreamBackend[F]) extends AnyFreeSpec {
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
    for (cause <- failures) {
      // The release result can replay the same cause as the primary result.
      val replayed = List(result, cleanup).exists(_.failed.toOption.exists(_ eq cause))
      val receipts = reports.asScala.count(_ eq cause) + (if (replayed) 1 else 0)
      assert(receipts == 1, s"$cause, result=$result cleanup=$cleanup reports=$reports")
    }
  }

  "An interrupted opening returns only after its setup has ended" - {
    for (call <- List("open", "offer", "hub")) call in opening(call)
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
    val observed = new StreamBackend[F](selected) {
      def run[A](t: => F[Unit], a: => F[A])(cb: TaskExit => Unit) = native.run(t, a)(cb)
      def inline[A](t: => F[Unit], a: => F[A])(cb: TaskExit => Unit) = native.inline(t, a)(cb)
      def handoff[A](c: => F[A])(commit: A => Unit, rollback: A => F[Unit]) = native.handoff(c)(commit, rollback)
    }
    val runtime = StreamRuntime.bind(observed, e => { reports.add(e); () })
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
}
