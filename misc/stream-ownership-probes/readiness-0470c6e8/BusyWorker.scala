package spoonbill.effect.scoped

import java.util.concurrent.{CountDownLatch, TimeUnit}
import scala.concurrent.{Await, ExecutionContext, Future, Promise}
import scala.concurrent.duration.*
import scala.util.Try
import spoonbill.effect.Effect

/** In a dedicated JVM, occupy the only worker available for asynchronous
  * cleanup. The queue's reader and owner belong to independent roots.
  */
object BusyWorker {
  def main(args: Array[String]): Unit = {
    def await[A](a: Future[A]): A = Await.result(a, 5.seconds)
    given StreamRuntime[Future] = StreamRuntime.future(Effect.futureEffect)
    val ready = Promise[Scope[Future]]()
    val leave = Promise[Unit]()
    val owner = Scope.scoped[Future, Unit] { page => ready.success(page); leave.future }
    val page = await(ready.future)
    val queue = await(page.queue[Int](Capacity.from(1).get))
    val waiting = Promise[Future[Option[Int]]]()
    val reader = queue.stream.use { cursor =>
      val demand = cursor.pull()
      waiting.success(demand)
      demand
    }
    val pending = await(waiting.future)
    require(!pending.isCompleted)
    val occupied = new CountDownLatch(1)
    val resume = new CountDownLatch(1)
    ExecutionContext.global.execute(() => {
      occupied.countDown()
      resume.await(10, TimeUnit.SECONDS)
      ()
    })
    try {
      require(occupied.await(5, TimeUnit.SECONDS))
      await(page.requestStop())
      val accepted = await(queue.offer(42))
      println(s"accepted=$accepted pending=${pending.value}")
      require(accepted && pending.value.exists(_.toOption.flatten.contains(42)))
    } finally {
      resume.countDown()
      leave.trySuccess(())
    }
    require(Try(await(owner)).failed.get.isInstanceOf[StreamCanceled])
    require(await(reader).contains(42))
  }
}
