package spoonbill.cats

import cats.effect.IO
import java.io.ByteArrayInputStream
import java.util.concurrent.atomic.AtomicInteger
import org.scalatest.flatspec.AnyFlatSpec
import scala.concurrent.ExecutionContext
import spoonbill.effect.io.JavaIO

class ExecutionContextSpec extends AnyFlatSpec {
  // A new host may wrap the same pool. Only the current wrapper can tell
  // whether that host is accepting work.
  private final case class Host(pool: ExecutionContext) extends ExecutionContext {
    val submitted = new AtomicInteger()
    def execute(task: Runnable): Unit = {
      submitted.incrementAndGet()
      pool.execute(task)
    }
    def reportFailure(error: Throwable): Unit = pool.reportFailure(error)
  }

  "The Cats Effect 2 adapter" should "dispatch fork and start through the current host" in {
    val old = Host(ExecutionContext.global)
    val next = Host(ExecutionContext.global)
    assert(old == next)
    IOEffect.fork(IO.unit)(old).unsafeRunSync()
    IOEffect.start(IO.unit)(old).flatMap(_.join()).unsafeRunSync()
    val before = old.submitted.get()
    IOEffect.fork(IO.unit)(next).unsafeRunSync()
    assert(next.submitted.get() > 0)
    val afterFork = next.submitted.get()
    IOEffect.start(IO.unit)(next).flatMap(_.join()).unsafeRunSync()
    assert(next.submitted.get() > afterFork)
    assert(old.submitted.get() == before)
  }

  it should "submit a new blocking read each time a pull runs" in {
    val input = new ByteArrayInputStream(Array[Byte](1, 2))
    val stream = JavaIO.fromInputStream[IO, Array[Byte]](input, 1).unsafeRunSync()
    val pull = stream.pull()
    assert(pull.unsafeRunSync().map(_.toList) == Some(List(1)))
    assert(pull.unsafeRunSync().map(_.toList) == Some(List(2)))
    assert(pull.unsafeRunSync().isEmpty)
  }
}
