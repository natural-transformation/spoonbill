package spoonbill.effect

import java.util.concurrent.ConcurrentLinkedQueue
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
