package spoonbill.effect

import java.io.{FileNotFoundException, IOException, InterruptedIOException}
import java.nio.file.Files
import java.util.concurrent.{CancellationException, ExecutionException, LinkedBlockingQueue, Semaphore, TimeUnit}
import java.util.concurrent.atomic.AtomicInteger
import org.scalatest.funsuite.AnyFunSuite
import scala.concurrent.{Await, ExecutionContext, Future, Promise}
import scala.concurrent.duration.*
import spoonbill.data.Bytes
import spoonbill.effect.io.FileIO
import spoonbill.effect.scoped.StreamBackend

/** All six interpreters run the same histories. Hold the factory or release
  * until the competing caller actually registers. No scheduling sleeps.
  */
abstract class AcquisitionContract[F[_]](protected val base: Effect[F]) extends AnyFunSuite {
  private given f: Effect[F] = base
  private type Source = Stream[F, Int]
  private def run[A](task: F[A]): A = await(f.toFuture(task))
  private def await[A](future: Future[A]): A = Await.result(future, 10.seconds)
  private def failed[A](future: Future[A]): Throwable = await(future.failed)
  private def cancelled[A](future: Future[A]): Unit =
    assert(failed(future).isInstanceOf[CancellationException])
  private def unbox(error: Throwable): Throwable = error match {
    case wrapped: ExecutionException if wrapped.getCause != null => unbox(wrapped.getCause)
    case _ => error
  }

  private final class Gate {
    private val gate = Promise[Unit]()
    def pass(): Unit = { gate.success(()); () }
    def reached(): Unit = await(gate.future)
    def waitForPass: F[Unit] = f.promise(cb => gate.future.foreach(_ => cb(Right(())))(ExecutionContext.parasitic))
  }

  // Only the stream's wait uses this wrapper. The held source uses the
  // original effect. Observe both registration and the published signal.
  private final class Watch {
    private val joined = new Semaphore(0)
    private val answers = new LinkedBlockingQueue[Either[Throwable, Any]]
    private val watching = new Effect[F] {
      export base.{promise as _, none as _, delayAsync as _, guarantee as _, *}
      override def guarantee[A](task: F[A])(release: => F[Unit]): F[A] = base.guarantee(task)(release)
      def promise[A](register: Effect.Promise[A] => Unit): F[A] = base.promise { resume =>
        register { answer =>
          answers.add(answer)
          resume(answer)
        }
        joined.release()
        ()
      }
    }
    def stream(create: => F[Source]): Source = Stream.onFirstPull[F, Int](create)(using watching)
    def registered(): Unit = assert(joined.tryAcquire(10, TimeUnit.SECONDS))
    def woken(): Unit = assert(answers.poll(10, TimeUnit.SECONDS) == Right(()))
  }

  private def inner(read: => F[Option[Int]], release: => F[Unit]): Source = new Stream[F, Int] {
    def pull(): F[Option[Int]] = read
    def cancel(): F[Unit] = release
  }

  test("cancel before demand never evaluates the recipe") {
    val calls = new AtomicInteger
    val stream = Stream.onFirstPull[F, Int] {
      calls.incrementAndGet()
      f.pure(Stream.empty[F, Int])
    }
    assert(calls.get() == 0)
    run(stream.cancel())
    cancelled(f.toFuture(stream.pull()))
    run(stream.cancel())
    assert(calls.get() == 0)
  }

  test("two first pulls share the factory and its exact opening error or source") {
    for (fails <- List(true, false)) {
      val watch = new Watch
      val entered, complete = new Gate
      val opens, reads, releases = new AtomicInteger
      val failure = new IOException("missing file")
      val source = inner(f.delay(Some(reads.incrementAndGet())), f.delay { releases.incrementAndGet(); () })
      val stream = watch.stream {
        opens.incrementAndGet()
        entered.pass()
        f.flatMap(complete.waitForPass)(_ => if (fails) f.fail(failure) else f.pure(source))
      }
      val first = f.toFuture(stream.pull())
      entered.reached()
      val second = f.toFuture(stream.pull())
      try {
        watch.registered()
        assert(!first.isCompleted && !second.isCompleted)
      } finally complete.pass()
      if (fails) {
        val error = failed(first)
        assert(error.isInstanceOf[StreamOpeningException] && (error.getCause eq failure))
        assert(failed(second) eq error)
        assert(failed(f.toFuture(stream.pull())) eq error)
        assert(reads.get() == 0)
      } else assert(Set(await(first), await(second)) == Set(Some(1), Some(2)))
      watch.woken()
      run(stream.cancel())
      cancelled(f.toFuture(stream.pull()))
      assert(opens.get() == 1 && releases.get() == (if (fails) 0 else 1))
    }
  }

  test("stop during acquisition wakes readers, waits for late release and preserves an opening failure") {
    for (fails <- List(true, false)) {
      val watch = new Watch
      val opened, opening, releasing, complete = new Gate
      val reads, releases = new AtomicInteger
      val failure = new IOException("late failure")
      val source = inner(f.delay(Some(reads.incrementAndGet())), f.delayAsync {
        releases.incrementAndGet()
        releasing.pass()
        f.flatMap(complete.waitForPass)(_ => f.fail(failure))
      })
      val stream = watch.stream {
        opening.pass()
        f.flatMap(opened.waitForPass)(_ => if (fails) f.fail(failure) else f.pure(source))
      }
      val first = f.toFuture(stream.pull())
      opening.reached()
      val waiter = f.toFuture(stream.pull())
      watch.registered()
      val stop = f.toFuture(stream.cancel())
      try {
        watch.registered()
        cancelled(waiter)
        cancelled(f.toFuture(stream.pull()))
        assert(!stop.isCompleted && !first.isCompleted)
      } finally opened.pass()
      if (fails) {
        await(stop)
        val error = failed(first)
        assert(error.isInstanceOf[StreamOpeningException] && (error.getCause eq failure))
        run(stream.cancel())
      } else {
        releasing.reached()
        val second = f.toFuture(stream.cancel())
        try {
          watch.registered()
          assert(!second.isCompleted && !stop.isCompleted)
        } finally complete.pass()
        cancelled(first)
        assert(failed(stop) eq failure)
        assert(failed(second) eq failure)
        assert(failed(f.toFuture(stream.cancel())) eq failure)
      }
      cancelled(f.toFuture(stream.pull()))
      assert(reads.get() == 0 && releases.get() == (if (fails) 0 else 1))
    }
  }

  test("only a read that beats cancellation can publish an item, EOF or failure") {
    val failure = new IOException("read failed")
    for (outcome <- List(Right(Some(1)), Right(None), Left(failure)); stop <- List(false, true)) {
      val entered, resume = new Gate
      val source = inner(f.delayAsync {
        entered.pass()
        f.flatMap(resume.waitForPass)(_ => outcome.fold(f.fail, f.pure))
      }, f.unit)
      val stream = Stream.onFirstPull(f.pure(source))
      val read = f.toFuture(stream.pull())
      entered.reached()
      try if (stop) run(stream.cancel())
      finally resume.pass()
      if (stop) cancelled(read)
      else {
        assert(Await.ready(read, 10.seconds).value.get.toEither == outcome)
        run(stream.cancel())
      }
    }
  }

  test("an error carried by the effect is a real opening failure, even a cancelled dependency") {
    val nested = new StreamOpeningException(new IOException("nested"))
    val carried = List(nested, new CancellationException("dependency"), new InterruptedException("task"),
      new UnsatisfiedLinkError("codec"))
    for (cause <- carried) {
      val stream = Stream.onFirstPull[F, Int](f.fail(cause))
      val error = failed(f.toFuture(stream.pull()))
      if (cause eq nested) assert(error eq nested)
      else assert(error.isInstanceOf[StreamOpeningException] && (unbox(error.getCause) eq cause))
      assert(failed(f.toFuture(stream.pull())) eq error)
      run(stream.cancel())
    }
  }

  test("throws during construction are protected on open, read and cancel") {
    val thrown = List(new IOException("missing"), new UnsatisfiedLinkError("codec"), new StackOverflowError("depth"),
      new InterruptedException("interrupted"))
    for (error <- thrown) {
      def check(received: Throwable): Unit = {
        assert(received.isInstanceOf[IOException])
        if (error.isInstanceOf[InterruptedException]) assert(received.isInstanceOf[InterruptedIOException])
        assert(if (error.isInstanceOf[IOException]) received eq error else received.getCause eq error)
      }
      for (worker <- List(false, true)) {
        val opening = Stream.onFirstPull[F, Int] {
          if (worker) f.blocking[Source](StreamOperation.protect(throw error))(ExecutionContext.global)
          else throw error
        }
        val failure = failed(f.toFuture(opening.pull()))
        assert(failure.isInstanceOf[StreamOpeningException])
        check(failure.getCause)
        run(opening.cancel())
      }
      val stream = Stream.onFirstPull(f.pure(inner(throw error, throw error)))
      check(failed(f.toFuture(stream.pull())))
      val cleanup = failed(f.toFuture(stream.cancel()))
      check(cleanup)
      assert(failed(f.toFuture(stream.cancel())) eq cleanup)
    }
  }

  test("overlapping cancellations wait for one release and replay its outcome") {
    val errors = List(new IOException("close"), new UnsatisfiedLinkError("codec"), new StackOverflowError("depth"))
    for (failure <- None :: errors.map(Some(_))) {
      val watch = new Watch
      val entered, complete = new Gate
      val releases = new AtomicInteger
      val source = inner(f.none, f.delayAsync {
        releases.incrementAndGet()
        entered.pass()
        f.flatMap(complete.waitForPass)(_ => failure.fold(f.unit)(f.fail[Unit]))
      })
      val stream = watch.stream(f.pure(source))
      assert(run(stream.pull()).isEmpty)
      val first = f.toFuture(stream.cancel())
      entered.reached()
      val second = f.toFuture(stream.cancel())
      try {
        watch.registered()
        assert(!first.isCompleted && !second.isCompleted)
      } finally complete.pass()
      for (stop <- List(first, second, f.toFuture(stream.cancel())))
        failure.fold(await(stop))(cause => assert(unbox(failed(stop)) eq cause))
      watch.woken()
      assert(releases.get() == 1)
    }
  }

  test("both file readers allow refusal recovery before first demand and surface a later disappearance") {
    val path = Files.createTempFile("first-pull", ".txt")
    def bytes = f.map(FileIO.readBytes[F, Bytes](path))(_.map(_.asUtf8String))
    def lines = FileIO.readLines[F](path)
    try {
      Files.writeString(path, "one\ntwo")
      assert(run(run(bytes).fold("")(_ + _)) == "one\ntwo")
      assert(run(run(lines).fold(List.empty[String])(_ :+ _)) == List("one", "two"))
      val prepared = List(run(bytes), run(lines))
      Files.delete(path)
      for (attempt <- List(bytes, lines)) {
        val refused = f.recover(f.map(attempt)(_ => false)) { case _: FileNotFoundException => true }
        assert(run(refused))
      }
      prepared.foreach { source =>
        val error = failed(f.toFuture(source.pull()))
        assert(error.isInstanceOf[StreamOpeningException] && error.getMessage.contains(path.toString))
        run(source.cancel())
      }
    } finally Files.deleteIfExists(path)
  }

  protected final def native(backend: StreamBackend[F]): Unit =
    cancellable { task =>
      val stop = new Gate
      val controller = f.toFuture(backend.run(task, stop.waitForPass)(_ => ()))
      () => { stop.pass(); await(controller) }
    }

  protected final def cancellable(launch: F[Unit] => (() => Unit)): Unit = {
    test("on lazy effects the prepared file operation looks up the path only on execution") {
      val path = Files.createTempFile("first-pull", ".txt")
      try {
        Files.delete(path)
        val bytes = FileIO.readBytes[F, Bytes](path)
        val lines = FileIO.readLines[F](path)
        Files.writeString(path, "ready")
        assert(run(run(bytes).fold(Bytes.empty)(_ ++ _)).asUtf8String == "ready")
        assert(run(run(lines).fold("")(_ + _)) == "ready")
      } finally Files.deleteIfExists(path)
    }

    test("interrupting a waiter leaves the release running and never sends it a late error") {
      val watch = new Watch
      val entered, complete, left = new Gate
      val failure = new IOException("late release failure")
      val source = inner(f.none, f.delayAsync {
        entered.pass()
        f.flatMap(complete.waitForPass)(_ => f.fail(failure))
      })
      val stream = watch.stream(f.pure(source))
      run(stream.pull())
      val first = f.toFuture(stream.cancel())
      entered.reached()
      try {
        val interrupt = launch(f.guarantee(stream.cancel())(f.delay(left.pass())))
        watch.registered()
        interrupt()
        left.reached()
        assert(!first.isCompleted)
      } finally complete.pass()
      assert(failed(first) eq failure)
      assert(failed(f.toFuture(stream.cancel())) eq failure)
      watch.woken()
    }

    for (opening <- List(true, false)) {
      val operation = if (opening) "opening" else "release"
      test(s"interruption during $operation does not abandon the source") {
        val watch = new Watch
        val entered, complete = new Gate
        val reads, releases = new AtomicInteger
        def held[A](next: => F[A]): F[A] = f.delayAsync {
          entered.pass()
          f.flatMap(complete.waitForPass)(_ => next)
        }
        def release = f.delay { releases.incrementAndGet(); () }
        val source = inner(f.delay(Some(reads.incrementAndGet())), if (opening) release else held(release))
        val stream = watch.stream(if (opening) held(f.pure(source)) else f.pure(source))
        val task = if (opening) f.map(stream.pull())(_ => ())
                   else { assert(run(stream.pull()) == Some(1)); stream.cancel() }
        val interrupt = launch(task)
        entered.reached()
        val stop = try {
          interrupt()
          val result = f.toFuture(stream.cancel())
          watch.registered()
          assert(!result.isCompleted)
          result
        } finally complete.pass()
        await(stop)
        run(stream.cancel())
        assert(releases.get() == 1 && reads.get() == (if (opening) 0 else 1))
      }
    }
  }

  protected final def abnormalExit(how: String, exit: => F[Nothing], fallback: Boolean = false): Unit = {
    test(s"a native $how settles waiting and later observers of opening and release") {
      for (opening <- List(true, false)) {
        val watch = new Watch
        val entered, complete = new Gate
        def leave[A]: F[A] = f.delayAsync {
          entered.pass()
          f.flatMap(complete.waitForPass)(_ => f.map[Nothing, A](exit)(identity))
        }
        val source = inner(f.none, leave[Unit])
        val stream = watch.stream(if (opening) leave[Source] else f.pure(source))
        if (!opening) run(stream.pull())
        def operation(): Future[Unit] =
          if (opening) f.toFuture(f.map(stream.pull())(_ => ())) else f.toFuture(stream.cancel())
        val original = operation()
        entered.reached()
        val waiting = operation()
        try watch.registered()
        finally complete.pass()
        failed(original)
        val error = failed(waiting)
        if (opening) assert(error.isInstanceOf[StreamOpeningException])
        if (fallback) {
          val cause = if (opening) error.getCause else error
          assert(cause.isInstanceOf[IllegalStateException] && cause.getMessage.contains("did not settle"))
        }
        assert(unbox(failed(operation())) eq unbox(error))
        if (opening) run(stream.cancel())
      }
    }
  }
}

final class FutureAcquisitionSpec extends AcquisitionContract[Future](Effect.futureEffect)
