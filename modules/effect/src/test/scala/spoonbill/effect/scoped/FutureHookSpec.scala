package spoonbill.effect.scoped

import java.util.concurrent.ExecutionException
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.collection.mutable
import scala.concurrent.{Await, ExecutionContext, Future, Promise}
import scala.concurrent.duration.*
import scala.util.Try
import spoonbill.effect.Effect

final class FutureHookSpec extends AnyFlatSpec with Matchers {
  // A single-threaded schedule. A read or step stays busy until we run
  // its completion. A premature cleanup therefore sees the pending work.
  private def exercise(throwAt: Int, nested: Boolean, failStep: Boolean): Int = {
    var calls = 0
    val error = new IllegalStateException(s"hook call $throwAt")
    val selected = Effect.future(Effect.FutureInstrumentation(continuation = Some { () =>
      calls += 1
      if (calls == throwAt) throw error
    }))
    val reports = mutable.ListBuffer.empty[Throwable]
    given runtime: StreamRuntime[Future] =
      new StreamEngine(e => { reports += e; () }, ExecutionContext.parasitic)
        .bind(new FutureStreamBackend(selected))

    val completions = mutable.Queue.empty[() => Unit]
    var opened = 0
    var closed = 0
    var earlyClose = false
    def later[A](body: => A): Future[A] = {
      val next = Promise[A]()
      completions.enqueue(() => { next.complete(Try(body)); () })
      next.future
    }
    def work[A](body: => A): Future[A] =
      if (nested) selected.delayAsync(later(body)) else later(body)

    val source = Stream.resource[Future, Int](_.acquire(later {
      opened += 1
      new Input[Future, Int] {
        private val values = Iterator(1, 2)
        def read() = work(values.nextOption())
        def interrupt() = Future.unit
        def close() = {
          earlyClose = completions.nonEmpty
          closed += 1
          Future.unit
        }
      }
    })(_.close()))
    val stepError = new Exception("last step")
    val result = source
      .evalMap(n =>
        work {
          if (failStep && n == 2) throw stepError
          n
        }
      )
      .fold(0)(_ + _)
    while (completions.nonEmpty) completions.dequeue()()
    Await.ready(result, 5.seconds)
    if (throwAt > 0) Await.result(result.failed, 5.seconds) should be theSameInstanceAs error
    else if (failStep) Await.result(result.failed, 5.seconds) should be theSameInstanceAs stepError
    else Await.result(result, 5.seconds) shouldBe 3
    earlyClose shouldBe false
    closed shouldBe opened
    reports shouldBe empty
    calls
  }

  "A throwing Future hook" should "never close an active input or strand a handle at any continuation" in {
    for (nested <- List(false, true); failStep <- List(false, true)) {
      val calls = exercise(0, nested, failStep)
      calls should be > 0
      for (n <- 1 to calls) withClue(s"call $n of $calls, nested delayAsync=$nested: ") {
        exercise(n, nested, failStep)
      }
    }
  }

  "A synchronous interruption" should "settle the task and release its scope during creation, read, step and cleanup" in {
    for (at <- List("create", "read", "step", "close")) withClue(at) {
      given StreamRuntime[Future] = StreamRuntime.future(Effect.futureEffect)
      val interrupted = new InterruptedException(at)
      var closes = 0
      def check[A](stage: String)(value: => A): Future[A] =
        if (at == stage) throw interrupted else Future.successful(value)
      val input = new Input[Future, Int] {
        def read() = check("read")(Some(42))
        def interrupt() = Future.unit
        def close() = { closes += 1; check("close")(()) }
      }
      val source = Stream.resource[Future, Int](_.acquire(check("create")(input))(_.close()))
      val owner = Promise[Scope[Future]]()
      val run = Scope.scoped[Future, Option[Int]] { page =>
        owner.success(page)
        page.use(source.evalMap(n => check("step")(n)))(_.pull())
      }
      val failure = Await.result(run.failed, 5.seconds)
      failure shouldBe a[ExecutionException]
      failure.getCause should be theSameInstanceAs interrupted
      val page = Await.result(owner.future, 5.seconds)
      Await.ready(page.awaitReleased(), 5.seconds)
      page.activeChildren shouldBe 0
      closes shouldBe (if (at == "create") 0 else 1)
    }
  }
}
