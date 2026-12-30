package spoonbill.effect.scoped

import java.util.concurrent.{ConcurrentLinkedQueue, RejectedExecutionException}
import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger, AtomicReference}
import org.scalatest.flatspec.AnyFlatSpec
import scala.concurrent.{Await, ExecutionContext, Future, Promise}
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*
import spoonbill.effect.Effect

final class FutureDispatchSpec extends AnyFlatSpec {
  private given ExecutionContext = ExecutionContext.parasitic

  for (hub <- List(false, true); queued <- List(false, true)) {
    val operation = if (hub) "hub producer" else "input close"
    val rejection = if (queued) "queuing the original task" else "refusing dispatch"
    s"A Future $operation" should s"enter exactly once when the executor throws after $rejection" in {
      val error = new RejectedExecutionException(operation)
      val first = new AtomicBoolean(true)
      val original = new AtomicReference[Runnable]
      val reported = Promise[Unit]()
      val errors = new ConcurrentLinkedQueue[Throwable]
      // The first submission starts the hub. Without a hub, the first
      // submission releases the source at EOF. Allow all later cleanup.
      val executor = new ExecutionContext {
        def execute(task: Runnable): Unit = {
          if (first.getAndSet(false)) {
            if (queued) original.set(task)
            throw error
          }
          ExecutionContext.parasitic.execute(task)
        }
        def reportFailure(e: Throwable): Unit = { errors.add(e); reported.trySuccess(()); () }
      }

      // An extra hub loop can exit without reading anything after the hub
      // has drained. Count backend entries as well as physical reads.
      val entries = new AtomicInteger
      val delegate = new FutureStreamBackend(Effect.futureEffect)
      val backend = new StreamBackend[Future](delegate.effect) {
        export delegate.{run, handoff, observeFailure}
        def inline[A](task: => Future[Unit], answer: => Future[A])(exited: TaskExit => Unit): Future[A] = {
          entries.incrementAndGet()
          delegate.inline(task, answer)(exited)
        }
      }
      val runtime = new StreamEngine(e => { errors.add(e); () }, executor).bind(backend)
      val reads, closes = new AtomicInteger
      val source = Stream.resource[Future, Int](_.acquire(Future.successful(new Input[Future, Int] {
        def read() = Future.successful(Option.when(reads.incrementAndGet() == 1)(7))
        def interrupt() = Future.unit
        def close() = { closes.incrementAndGet(); Future.unit }
      }))(_.close()))

      val result = runtime.scoped { page =>
        def consume(plan: Stream[Future, Int]) = page.use(plan)(_.fold(0)(_ + _))
        if (hub) page.hub(source, Capacity.from(1).get).flatMap(h => consume(h.subscribe))
        else consume(source)
      }
      assert(Await.result(result, 5.seconds) == 7)
      Await.result(reported.future, 5.seconds)
      val completed = entries.get()
      if (queued) original.get().run()
      assert(entries.get() == completed)
      assert(reads.get() == 2 && closes.get() == 1)
      assert(errors.asScala.toList == List(error))
    }
  }
}
