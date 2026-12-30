package spoonbill.effect

import java.util.concurrent.ExecutionException
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.collection.mutable.ArrayBuffer
import scala.concurrent.{Await, ExecutionContext, Future, Promise}
import scala.concurrent.duration.*

class FutureInstanceSpec extends AnyFlatSpec with Matchers {
  private def await[A](value: Future[A]): A = Await.result(value, 3.seconds)

  private final class QueuedContext extends ExecutionContext {
    val tasks                                 = ArrayBuffer.empty[Runnable]
    def execute(task: Runnable): Unit         = { tasks += task; () }
    def reportFailure(error: Throwable): Unit = throw error
    def runNext(): Unit                       = tasks.remove(0).run()
  }

  "The default Future instance" should "dispatch once and expose a failed child through its join" in {
    given ec: QueuedContext = new QueuedContext
    val failure             = new IllegalStateException("child construction")
    var entered             = false
    val fiber               = await(Effect.futureEffect.start[Unit] { entered = true; throw failure })
    ec.tasks.size shouldBe 1
    entered shouldBe false
    fiber.join().isCompleted shouldBe false
    ec.runNext()
    entered shouldBe true
    await(fiber.join().failed) should be theSameInstanceAs failure
    ec.tasks shouldBe empty
  }

  "Future instrumentation" should "observe dispatch and child completion without joining the child" in {
    given ec: QueuedContext      = new QueuedContext
    val events                   = ArrayBuffer.empty[String]
    val child                    = Promise[Int]()
    var completion: Future[Unit] = null
    val effect = Effect.future(
      Effect.FutureInstrumentation(
        beforeStart = () => { events += "before"; () },
        afterStart = result => { events += "after"; completion = result }
      )
    )
    val fiber = await(effect.start { events += "child"; child.future })
    events.toList shouldBe List("before", "after")
    completion.isCompleted shouldBe false
    fiber.join().isCompleted shouldBe false
    ec.runNext()
    events.toList shouldBe List("before", "after", "child")
    child.success(7)
    await(fiber.join()) shouldBe 7
    await(completion) shouldBe (())
  }

  it should "reject before dispatch when beforeStart throws" in {
    given ec: QueuedContext = new QueuedContext
    val failure             = new IllegalStateException("before dispatch")
    val effect              = Effect.future(Effect.FutureInstrumentation(beforeStart = () => throw failure))
    var entered             = false
    intercept[IllegalStateException](effect.start { entered = true; Future.unit }) should be theSameInstanceAs failure
    ec.tasks shouldBe empty
    entered shouldBe false
  }

  it should "leave an already-dispatched child alive when afterStart throws" in {
    given ec: QueuedContext      = new QueuedContext
    val failure                  = new IllegalStateException("after dispatch")
    var completion: Future[Unit] = null
    var entered                  = false
    val effect = Effect.future(Effect.FutureInstrumentation(afterStart = result => {
      completion = result
      throw failure
    }))
    intercept[IllegalStateException](effect.start { entered = true; Future.unit }) should be theSameInstanceAs failure
    ec.tasks.size shouldBe 1
    entered shouldBe false
    ec.runNext()
    entered shouldBe true
    await(completion) shouldBe (())
  }

  it should "run continuation checks on the thread executing each body" in {
    val owner  = Thread.currentThread()
    val events = ArrayBuffer.empty[String]
    val effect = Effect.future(Effect.FutureInstrumentation(continuation = Some { () =>
      Thread.currentThread() should be theSameInstanceAs owner
      events += "check"
      ()
    }))
    await(effect.delay { events += "delay"; 1 }) shouldBe 1
    val pending = Promise[Int]()
    val mapped = effect.map(pending.future) { value =>
      events += "map"; value + 1
    }
    events.toList shouldBe List("check", "delay")
    pending.success(1)
    await(effect.flatMap(mapped) { value =>
      events += "flatMap"; Future.successful(value + 1)
    }) shouldBe 3
    events.toList shouldBe List("check", "delay", "check", "map", "check", "flatMap")
  }

  it should "capture continuation hook failures without entering the user body" in {
    val failure = new IllegalStateException("continuation")
    val effect  = Effect.future(Effect.FutureInstrumentation(continuation = Some(() => throw failure)))
    var entered = false
    await(effect.delay { entered = true }.failed) should be theSameInstanceAs failure
    await(effect.delayAsync { entered = true; Future.unit }.failed) should be theSameInstanceAs failure
    await(effect.map(Future.unit)(_ => entered = true).failed) should be theSameInstanceAs failure
    await(
      effect
        .flatMap(Future.unit) { _ =>
          entered = true; Future.unit
        }
        .failed
    ) should be theSameInstanceAs failure
    entered shouldBe false
  }

  it should "keep observing work that has passed the delayAsync check" in {
    val work    = Promise[Int]()
    val failure = new IllegalStateException("work failed")
    var started = false
    val effect  = Effect.future(Effect.FutureInstrumentation(continuation = Some { () =>
      if (started) throw new IllegalStateException("second check")
    }))
    val result = effect.delayAsync { started = true; work.future }
    started shouldBe true
    result.isCompleted shouldBe false
    work.failure(failure)
    await(result.failed) should be theSameInstanceAs failure
  }

  "Built-in Future primitives" should "retain Future failure normalization for both factory choices" in {
    for (
      effect <- List(
                  Effect.futureEffect,
                  Effect.future(Effect.FutureInstrumentation()),
                  Effect.future(Effect.FutureInstrumentation(continuation = Some(() => ())))
                )
    ) {
      val fatal    = new InterruptedException("boxed by Future")
      val failed   = effect.fail[Int](fatal)
      val promised = effect.promise[Int](complete => complete(Left(fatal)))
      for (result <- List(failed, promised)) {
        val error = await(result.failed)
        error shouldBe a[ExecutionException]
        error.getCause should be theSameInstanceAs fatal
        val observed = Promise[Either[Throwable, Int]]()
        effect.runAsync(result) { value =>
          observed.success(value); ()
        }
        await(observed.future).left.toOption.get should be theSameInstanceAs error
      }
    }
  }

  it should "let the sender answer after promiseF registration has failed" in {
    val failure = new IllegalStateException("registration")
    val late    = Promise[Effect.Promise[Int]]()
    val result = Effect.futureEffect.promiseF[Int] { resume =>
      late.success(resume)
      Future.failed(failure)
    }
    await(result.failed) should be theSameInstanceAs failure
    await(late.future)(Right(7))
    await(result.failed) should be theSameInstanceAs failure
  }

  it should "return a failed Future when promiseF registration throws or fails after a reply" in {
    val failure = new IllegalStateException("registration")
    val effect = Effect.futureEffect
    val thrown = effect.promiseF[Int](_ => throw failure)
    await(thrown.failed) should be theSameInstanceAs failure
    val answered = effect.promiseF[Int] { resume =>
      resume(Right(7))
      Future.failed(failure)
    }
    await(answered.failed) should be theSameInstanceAs failure
  }

  /**
   * Runs one lane step. Returns whether it settled at once, and every effect
   * that `observe` received; this observer answers "not settled yet".
   */
  private def laneStep(effect: Effect[Future])(step: => Future[Unit]): (Boolean, List[Future[Unit]]) = {
    val observed = ArrayBuffer.empty[Future[Unit]]
    val settled = Effect.runUnitStep(effect)(
      (_: Unit) => step,
      (),
      (_: Unit, started: Future[Unit]) => { observed += started; false }
    )
    (settled, observed.toList)
  }

  "A lane step" should "need no observation once its default Future has succeeded" in {
    val distinct = Promise.successful(()).future
    (distinct eq Future.unit) shouldBe false
    val caller = Thread.currentThread()
    for (result <- List(Future.unit, distinct)) {
      val entered             = ArrayBuffer.empty[Thread]
      val (settled, observed) = laneStep(Effect.futureEffect) { entered += Thread.currentThread(); result }
      settled shouldBe true
      observed shouldBe empty
      // The handler ran once, on the caller, as inside delay.
      entered.toList shouldBe List(caller)
    }
  }

  it should "keep the normalization of delayAsync for a failure, a thrown error, null and a non-local return" in {
    def observe(step: => Future[Unit]): Either[Throwable, Unit] = {
      val (settled, observed) = laneStep(Effect.futureEffect)(step)
      settled shouldBe false
      observed.size shouldBe 1
      val seen = Promise[Either[Throwable, Unit]]()
      Effect.futureEffect.runAsync(observed.head) { result =>
        seen.success(result); ()
      }
      await(seen.future)
    }
    val failure = new IllegalStateException("step")
    observe(throw failure) shouldBe Left(failure)
    observe(Future.failed(failure)) shouldBe Left(failure)
    for (fatal <- List(new InterruptedException("interrupted"), new AssertionError("assertion"))) {
      val error = observe(throw fatal).left.toOption.get
      error shouldBe a[ExecutionException]
      error.getCause should be theSameInstanceAs fatal
    }
    observe(null).left.toOption.get shouldBe a[NullPointerException]
    // Scala's Promise turns a non-local return into its carried value. When
    // that is a Future, delayAsync flattens it.
    observe(
      throw new scala.runtime.NonLocalReturnControl(new Object, Future.failed[Unit](failure))
    ) shouldBe Left(failure)
  }

  it should "observe a pending Future once, on the thread that completes it" in {
    val step                = Promise[Unit]()
    var entered             = 0
    val (settled, observed) = laneStep(Effect.futureEffect) { entered += 1; step.future }
    settled shouldBe false
    observed.size shouldBe 1
    val seen = Promise[(Thread, Either[Throwable, Unit])]()
    Effect.futureEffect.runAsync(observed.head) { result =>
      seen.success(Thread.currentThread() -> result); ()
    }
    seen.isCompleted shouldBe false
    val worker = new Thread(() => { step.success(()); () })
    worker.start()
    await(seen.future) shouldBe (worker -> Right(()))
    worker.join()
    entered shouldBe 1
  }

  it should "use the delayAsync of every other instance, with its continuation hooks" in {
    val events = ArrayBuffer.empty[String]
    val instrumented =
      Effect.future(Effect.FutureInstrumentation(continuation = Some(() => { events += "hook"; () })))
    val (settled, observed) = laneStep(instrumented) { events += "step"; Future.unit }
    // Even an already-successful Future of another instance is observed.
    settled shouldBe false
    observed.size shouldBe 1
    instrumented.runAsync(observed.head) { result =>
      result shouldBe Right(())
      events += "callback"
      ()
    }
    events.toList shouldBe List("hook", "step", "callback")

    final class Custom extends Effect[Future] {
      export Effect.futureEffect.{
        pure, delay, uncancelable, fail, unit, never, fromTry,
        promise, promiseF, flatMap, map, recover, recoverF, start,
        blocking, fork, sequence, runAsync, run, toFuture
      }
      override def delayAsync[A](operation: => Future[A]): Future[A] = {
        events += "delayAsync"
        super.delayAsync(operation)
      }
    }
    events.clear()
    val (customSettled, customObserved) = laneStep(new Custom) { events += "step"; Future.unit }
    customSettled shouldBe false
    customObserved.size shouldBe 1
    events.toList shouldBe List("delayAsync", "step")
  }

  it should "pass every result of another instance to observe, null included, and return its answer" in {
    // This instance gives null a meaning, its never. Only its runAsync knows
    // that, so a null result must not be read as a settled step.
    final class StrictNullable extends Effect[Future] {
      export Effect.futureEffect.{
        pure, delay, uncancelable, fail, unit, fromTry,
        promise, promiseF, flatMap, map, recover, recoverF, start,
        blocking, fork, sequence, runAsync, run, toFuture
      }
      def never[T]: Future[T] = null
      override def delayAsync[A](operation: => Future[A]): Future[A] = operation
    }
    val effect              = new StrictNullable
    val (settled, observed) = laneStep(effect)(effect.never[Unit])
    settled shouldBe false
    observed shouldBe List(null)
    Effect.runUnitStep(effect)((_: Unit) => effect.never[Unit], (), (_: Unit, _: Future[Unit]) => true) shouldBe true
  }

  "Joining render checks" should "preserve instrumentation and delegate nonempty lists to custom effects" in {
    val error = new IllegalStateException("rejected check")
    val checked = Effect.future(Effect.FutureInstrumentation(continuation = Some(() => throw error)))
    val custom = new ReaderFiberFutureEffect {
      override def toFuture[A](value: Future[A]): Future[A] = throw new AssertionError("A custom effect owns observation")
      override def sequence[A](values: List[Future[A]]): Future[List[A]] = Future.failed(error)
    }
    for (checks <- List(Nil, List(Future.unit)))
      await(Effect.sequenceUnit[Future](checks)(using checked).failed) should be theSameInstanceAs error
    await(Effect.sequenceUnit[Future](List(Future.unit))(using custom).failed) should be theSameInstanceAs error
    await(Effect.sequenceUnit[Future](Nil)(using custom)) shouldBe (())
  }

  it should "propagate a failed check whether the others are ready or pending" in {
    val error = new IllegalStateException("failed check")
    val failed = Future.failed[Unit](error)
    for {
      other  <- List(Future.unit, Promise[Unit]().future)
      checks <- List(List(other, failed), List(failed, other))
    } await(Effect.sequenceUnit[Future](checks).failed) should be theSameInstanceAs error
  }

  it should "wait for a pending check behind a ready one" in {
    val pending = Promise[Unit]()
    val result  = Effect.sequenceUnit[Future](List(Future.unit, pending.future))
    result.isCompleted shouldBe false
    pending.success(())
    await(result) shouldBe (())
  }

  // More than 16 nested callbacks on `parasitic` make a batch. What this
  // thread gives to `parasitic` then waits until the current callback ends.
  it should "finish ready built-in checks and empty composed checks inside the caller's batch" in {
    val observed = Effect.future(Effect.FutureInstrumentation(continuation = Some(() => ())))
    val ready    = List(Future.unit, Future.unit)
    val cases = List(Effect.futureEffect -> ready, observed -> ready, observed -> Nil, new ReaderFiberFutureEffect -> Nil)
    for ((instance, checks) <- cases) {
      val ended = Promise[Boolean]()
      def nested(depth: Int): Unit = ExecutionContext.parasitic.execute { () =>
        if (depth > 0) nested(depth - 1)
        else {
          val result = Effect.sequenceUnit[Future](checks)(using instance)
          ended.success(result.value.exists(_.isSuccess))
          ()
        }
      }
      nested(20)
      await(ended.future) shouldBe true
    }
  }

  // The original subject, so this test keeps its name.
  "Built-in Future primitives" should "expose factories rather than an extensible implementation class" in {
    assertDoesNotCompile("new spoonbill.effect.Effect.FutureEffect")
    assertDoesNotCompile(
      "new spoonbill.effect.Effect.BuiltinFutureEffect(spoonbill.effect.Effect.FutureInstrumentation()) {}"
    )
  }
}
