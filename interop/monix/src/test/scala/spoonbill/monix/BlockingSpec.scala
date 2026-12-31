package spoonbill.monix

import _root_.monix.execution.Scheduler.Implicits.global
import java.util.concurrent.atomic.AtomicInteger
import org.scalatest.funsuite.AnyFunSuite
import scala.concurrent.{Await, ExecutionContext}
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
    val task = monixTaskEffect.blocking {
      assert(running.get(), "blocking work bypassed the supplied executor")
      calls.incrementAndGet()
    }(executor)
    assert(calls.get() == 0)
    assert(Await.result(task.runToFuture, 3.seconds) == 1)
    assert(Await.result(task.runToFuture, 3.seconds) == 2)
  }

  test("a failed blocking call can run again") {
    val calls = new AtomicInteger
    val failure = new IllegalStateException("first attempt")
    val task = monixTaskEffect.blocking {
      if (calls.incrementAndGet() == 1) throw failure
      42
    }(ExecutionContext.global).attempt
    assert(Await.result(task.runToFuture, 3.seconds) == Left(failure))
    assert(Await.result(task.runToFuture, 3.seconds) == Right(42))
  }
}
