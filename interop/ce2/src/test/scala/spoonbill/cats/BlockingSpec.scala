package spoonbill.cats

import java.util.concurrent.atomic.AtomicInteger
import org.scalatest.funsuite.AnyFunSuite
import scala.concurrent.ExecutionContext
import scala.concurrent.duration.*

final class BlockingSpec extends AnyFunSuite {
  test("blocking submits through the chosen executor only when run, once per run") {
    val calls = new AtomicInteger
    val running = ThreadLocal.withInitial(() => false)
    val executor = ExecutionContext.fromExecutor { task =>
      running.set(true)
      try task.run()
      finally running.remove()
    }
    val task = IOEffect.blocking {
      assert(running.get(), "blocking work bypassed the supplied executor")
      calls.incrementAndGet()
    }(executor)
    assert(calls.get() == 0)
    assert(task.unsafeRunTimed(3.seconds).contains(1))
    assert(task.unsafeRunTimed(3.seconds).contains(2))
  }

  test("a failed blocking call can run again") {
    val calls = new AtomicInteger
    val failure = new IllegalStateException("first attempt")
    val task = IOEffect.blocking {
      if (calls.incrementAndGet() == 1) throw failure
      42
    }(ExecutionContext.global).attempt
    assert(task.unsafeRunTimed(3.seconds).contains(Left(failure)))
    assert(task.unsafeRunTimed(3.seconds).contains(Right(42)))
  }
}
