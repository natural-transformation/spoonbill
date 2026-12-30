package spoonbill.effect

import java.util.concurrent.ExecutionException
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.concurrent.{Await, Future, Promise}
import scala.concurrent.duration.*
import spoonbill.effect.Reporter.PrintReporter.Implicit

final class AsyncResourcePoolHookSpec extends AnyFlatSpec with Matchers {
  private def await[A](future: Future[A]): A = Await.result(future, 3.seconds)

  private final class Connection {
    val closed = Promise[Unit]()
    var closes = 0
    var close: () => Future[Unit] = () => { closed.trySuccess(()); Future.unit }
  }
  private given Close[Future, Connection] with {
    def onClose(value: Connection): Future[Unit] = value.closed.future
    def close(value: Connection): Future[Unit] = {
      value.closes += 1
      value.close()
    }
  }

  private def pool(clock: () => Future[Long] = () => Future.successful(0L))(using Effect[Future]) =
    new AsyncResourcePool[Future, Connection]("hooks", Future.successful(new Connection), clock, 1, 1.minute)

  "A checked pool use" should "hold its loan until the work leaves, even when every later check would fail" in {
    val work = Promise[Unit]()
    var started = Option.empty[Connection]
    given Effect[Future] = Effect.future(Effect.FutureInstrumentation(continuation = Some { () =>
      if (started.isDefined) throw new IllegalStateException("late check")
    }))
    val resources = pool()
    val first = resources.use { value => started = Some(value); work.future }
    val next = resources.borrow()
    started shouldBe defined
    first.isCompleted shouldBe false
    next.isCompleted shouldBe false
    work.success(())
    await(first)
    val loan = await(next)
    loan.value should be theSameInstanceAs started.get
    loan.value.closes shouldBe 0
    await(loan.discard())
    loan.value.closes shouldBe 1
    resources.unsafeGetState.total shouldBe 0
  }

  it should "keep a single slot available after a throw at each continuation check" in {
    val overlaps = List.newBuilder[Int]
    val stranded = List.newBuilder[Int]
    def exercise(throwAt: Int): Int = {
      var calls = 0
      val error = new IllegalStateException("continuation")
      given Effect[Future] = Effect.future(Effect.FutureInstrumentation(continuation = Some { () =>
        calls += 1
        if (calls == throwAt) throw error
      }))
      val resources = pool()
      val work      = Promise[Unit]()
      var active    = Option.empty[Connection]
      val first     = resources.use { value => active = Some(value); work.future }
      // A failure can release the loan even though its work is still pending.
      if (!first.isCompleted) work.success(())
      val count = calls
      if (throwAt == 0) await(first)
      else await(first.failed) should be theSameInstanceAs error

      val second = resources.use { value =>
        if (active.exists(_ eq value) && !work.isCompleted) overlaps += throwAt
        Future.unit
      }
      work.trySuccess(())
      if (!second.isCompleted) stranded += throwAt
      else {
        await(second)
        resources.unsafeGetState.total shouldBe 1
        resources.unsafeGetState.items should have size 1
        resources.unsafeGetState.cbs shouldBe empty
      }
      count
    }
    val checks = exercise(0)
    checks should be > 0
    for (n <- 1 to checks) withClue(s"check $n of $checks ")(exercise(n))
    val sharing = overlaps.result()
    val missing = stranded.result()
    info(s"$checks checks, overlapping loans at $sharing, stranded waiters at $missing")
    sharing shouldBe empty
    missing shouldBe empty
  }

  it should "return the loan and preserve a boxed interruption from a rejected user callback" in {
    var armed = false
    val error = new InterruptedException("before use")
    given Effect[Future] = Effect.future(Effect.FutureInstrumentation(continuation = Some { () =>
      if (armed) { armed = false; throw error }
    }))
    val connection = new Connection
    val resources = new AsyncResourcePool[Future, Connection](
      "interrupt", { armed = true; Future.successful(connection) }, () => Future.successful(0L), 1, 1.minute
    )
    val failed = await(resources.use(_ => fail("work started")).failed)
    failed shouldBe a[ExecutionException]
    failed.getCause should be theSameInstanceAs error
    val next = await(resources.borrow())
    next.value should be theSameInstanceAs connection
    connection.closes shouldBe 0
    await(next.discard())
  }

  it should "retire a loan when the application's idle clock fails and replace it for a waiting borrower" in {
    val error = new IllegalStateException("clock")
    var armed = false
    given effect: Effect[Future] = Effect.future(Effect.FutureInstrumentation(continuation = Some { () =>
      if (armed) { armed = false; throw error }
    }))
    val resources = pool(() => effect.delay(0L))
    val first     = await(resources.borrow())
    val waiting   = resources.borrow()
    armed = true
    await(first.give().failed) should be theSameInstanceAs error
    first.value.closes shouldBe 1
    val next = await(waiting)
    next.value should not be theSameInstanceAs(first.value)
    await(first.discard())
    first.value.closes shouldBe 1
    await(next.discard())
    resources.unsafeGetState.total shouldBe 0
    resources.unsafeGetState.closedItems shouldBe empty
  }

  it should "avoid a second close if the connection ends before the idle clock fails" in {
    given Effect[Future] = Effect.futureEffect
    val clock = Promise[Long]()
    val error = new IllegalStateException("clock")
    val resources = pool(() => clock.future)
    val first = await(resources.borrow())
    val waiting = resources.borrow()
    val giving = first.give()
    first.value.closed.success(())
    val next = await(waiting)
    next.value should not be theSameInstanceAs(first.value)
    clock.failure(error)
    await(giving.failed) should be theSameInstanceAs error
    first.value.closes shouldBe 0
    resources.unsafeGetState.closedItems shouldBe empty
    resources.unsafeGetState.total shouldBe 1
    await(next.discard())
  }

  it should "close an allocation rejected during registration and release its reservation" in {
    given Effect[Future] = Effect.future(Effect.FutureInstrumentation(continuation = Some(() => ())))
    val broken = new Connection
    val error  = new IllegalStateException("registration")
    var created = 0
    given Close[Future, Connection] with {
      def onClose(value: Connection): Future[Unit] =
        if (value eq broken) throw error else value.closed.future
      def close(value: Connection): Future[Unit] = value.close()
    }
    val resources = new AsyncResourcePool[Future, Connection](
      "registration", { created += 1; Future.successful(if (created == 1) broken else new Connection) },
      () => Future.successful(0L), 1, 1.minute
    )
    await(resources.use(_ => fail("work started")).failed) should be theSameInstanceAs error
    broken.closed.isCompleted shouldBe true
    resources.unsafeGetState.total shouldBe 0
    val replacement = await(resources.borrow())
    replacement.value should not be theSameInstanceAs(broken)
    await(replacement.discard())
  }

  for (closedBeforeFailure <- List(false, true)) {
    it should s"keep a failed close retryable only until closure is observed (already closed $closedBeforeFailure)" in {
      val clockError   = new IllegalStateException("clock")
      val closeError   = new IllegalStateException("close")
      val attempted    = Promise[Unit]()
      var armed        = false
      var starts       = 0
      given effect: Effect[Future] = Effect.future(Effect.FutureInstrumentation(
        beforeStart = () => { starts += 1 },
        continuation = Some(() => if (armed) { armed = false; throw clockError })
      ))
      val resources = pool(() => effect.delay(0L))
      val first     = await(resources.borrow())
      first.value.close = () => attempted.future
      val waiting = resources.borrow()
      armed = true
      val giving = first.give()
      giving.isCompleted shouldBe false
      waiting.isCompleted shouldBe false
      await(resources.cleanup()) shouldBe 0
      first.value.closes shouldBe 1
      if (closedBeforeFailure) first.value.closed.success(())
      attempted.failure(closeError)
      await(giving.failed) should be theSameInstanceAs clockError
      clockError.getSuppressed.toList shouldBe List(closeError)
      val next = await(waiting)
      next.value should not be theSameInstanceAs(first.value)
      first.value.close = () => Future.unit
      val retries = if (closedBeforeFailure) 0 else 1
      await(resources.cleanup()) shouldBe retries
      starts shouldBe retries
      first.value.closes shouldBe 1 + retries
      first.value.closed.trySuccess(())
      resources.unsafeGetState.closedItems shouldBe empty
      resources.unsafeGetState.total shouldBe 1
      await(next.discard())
      resources.unsafeGetState.total shouldBe 0
    }
  }

  it should "retain a custom instance's own finalizer" in {
    var finalized = false
    given Effect[Future] = new ReaderFiberFutureEffect {
      override def guarantee[A](task: Future[A])(release: => Future[Unit]): Future[A] =
        super.guarantee(task) { finalized = true; release }
    }
    await(pool().use(_ => Future.unit))
    finalized shouldBe true
  }
}
