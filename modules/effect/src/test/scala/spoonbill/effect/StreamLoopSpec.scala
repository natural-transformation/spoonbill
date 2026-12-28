package spoonbill.effect

import java.util.concurrent.{ConcurrentLinkedQueue, CyclicBarrier, Executors, TimeUnit}
import java.util.concurrent.atomic.AtomicInteger
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.concurrent.{Await, ExecutionContext, Future, Promise}
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

final class StreamLoopSpec extends AnyFlatSpec with Matchers {
  "A stream loop" should "serialize nested and cross-thread work without holding up another loop" in {
    val loop    = new StreamLoop
    val other   = new StreamLoop
    val entered = Promise[Unit]()
    val release = Promise[Unit]()
    val trace   = new ConcurrentLinkedQueue[String]()
    def record(event: String): Unit = { trace.add(event); () }

    val done = Future {
      loop.execute { () =>
        loop.execute { () =>
          record("first")
          loop.execute(() => record("nested"))
        }
        other.execute(() => record("independent"))
        entered.success(())
        Await.result(release.future, 5.seconds)
        record("returned")
      }
    }(ExecutionContext.global)
    try {
      Await.result(entered.future, 5.seconds)
      loop.execute(() => record("second"))
      trace.asScala.toList shouldBe List("independent")
    } finally release.trySuccess(())
    Await.result(done, 5.seconds)
    loop.execute(() => record("after drain"))
    trace.asScala.toList shouldBe List("independent", "returned", "first", "second", "nested", "after drain")
  }

  it should "run every turn once and alone when several threads submit" in {
    val loop   = new StreamLoop
    val inside = new AtomicInteger
    val seen   = Array.fill(4)(0) // Only turns write here, so the loop must order them.
    val faults = new ConcurrentLinkedQueue[String]()
    val start  = new CyclicBarrier(seen.length)
    val pool   = Executors.newFixedThreadPool(seen.length)
    try {
      val submitters = seen.indices.map { id =>
        pool.submit(new Runnable {
          def run(): Unit = {
            start.await(5, TimeUnit.SECONDS)
            for (k <- 1 to 20000) loop.execute { () =>
              if (inside.incrementAndGet() != 1) faults.add("two turns at a time")
              if (k != seen(id) + 1) faults.add(s"submitter $id: $k after ${seen(id)}")
              seen(id) = k
              inside.decrementAndGet()
              ()
            }
          }
        })
      }
      // The last owner returns only when nothing waits. Surface worker failures too.
      submitters.foreach(_.get(10, TimeUnit.SECONDS))
    } finally pool.shutdownNow()
    faults.asScala.take(3) shouldBe empty
    seen shouldBe Array.fill(4)(20000)
  }

  it should "go on with the next turn after a nonfatal error" in {
    val loop = new StreamLoop
    val seen = Vector.newBuilder[Int]
    val error = new IllegalStateException("failed turn") {
      override def printStackTrace(): Unit = () // Silence the expected default reporter output.
    }
    loop.execute { () =>
      loop.execute(() => { seen += 1; () })
      throw error
    }
    loop.execute(() => { seen += 2; () })
    seen.result() shouldBe Vector(1, 2)
  }

  it should "isolate an escaping fatal error and release the failed drain" in {
    val loop  = new StreamLoop
    val other = new StreamLoop
    val seen  = Vector.newBuilder[Int]
    val fatal = new LinkageError("failed handler")
    val error = intercept[LinkageError] {
      loop.execute { () =>
        loop.execute(() => { seen += 1; () })
        other.execute(() => { seen += 2; () })
        throw fatal
      }
    }
    error should be theSameInstanceAs fatal
    other.execute(() => { seen += 3; () })
    loop.execute(() => { seen += 4; () })
    seen.result() shouldBe Vector(2, 3, 4)
  }
}
