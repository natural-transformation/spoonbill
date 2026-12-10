package spoonbill.state

import avocet.Id
import java.util.concurrent.{CyclicBarrier, Executors, TimeUnit}
import java.util.concurrent.atomic.AtomicInteger
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.collection.concurrent.TrieMap
import scala.concurrent.{Await, ExecutionContext, Future, Promise}
import scala.concurrent.duration.*
import spoonbill.Qsid
import spoonbill.effect.Effect
import spoonbill.state.javaSerialization.*

/** The cases of [[RepositoryDeletionSpec]] that need threads. */
class RepositoryDeletionThreadsSpec extends AnyFlatSpec with Matchers {
  private given Effect[Future] = Effect.futureEffect

  private def await[A](value: Future[A]): A = Await.result(value, 5.seconds)

  "A storage over a repository" should "agree with the database after a write and a removal of two threads" in {
    val rows = TrieMap.empty[String, Map[Id, Array[Byte]]]
    val storage = StateStorage.fromRepository[Future, String](
      repositoryExists = row => Future.successful(rows.contains(row)),
      loadSnapshot = row => Future.successful(rows.getOrElse(row, Map.empty)),
      createSnapshot = (row, snapshot) => Future.successful { rows.put(row, snapshot); () },
      writeNode = (_, _, _) => Future.unit,
      deleteNode = (_, _) => Future.unit,
      removeRepository = row => Future.successful { rows.remove(row); () }
    )
    val threads = Executors.newFixedThreadPool(2)
    val start   = new CyclicBarrier(2)
    val views   = List.tabulate(50000)(round => Qsid.of("device", s"round-$round"))
    def each(act: Qsid => Unit): Future[Unit] =
      Future(views.foreach { view => start.await(10, TimeUnit.SECONDS); act(view) })(ExecutionContext.fromExecutor(threads))
    try {
      val writes  = each(view => { await(storage.create(view.deviceId, view.sessionId, "new")); () })
      val removes = each(view => storage.remove(view.deviceId, view.sessionId))
      Await.result(writes, 60.seconds)
      Await.result(removes, 60.seconds)
      views.count { view =>
        await(storage.exists(view.deviceId, view.sessionId)) != rows.contains(view.viewKey.value)
      } shouldBe 0
    } finally {
      threads.shutdownNow()
      ()
    }
  }

  "The deletions of a storage" should "hold each call until they have ended, also when many threads use them" in {
    val deletions = new RepositoryDeletions[Future]
    val threads   = Executors.newFixedThreadPool(4)
    val ends      = Executors.newSingleThreadExecutor()
    try {
      val early = new AtomicInteger()
      val done = Future.sequence(List.tabulate(4) { thread =>
        Future {
          for (turn <- 1 to 2000) {
            val key = s"key ${(thread + turn) % 3}"
            val end = Promise[Unit]()
            deletions.start(key, _ => ())(end.future)
            // The deletion has started, so the call waits for it.
            val call = deletions.afterwards(key)(_ => Future.successful(if (!end.isCompleted) early.incrementAndGet()))
            ends.execute(() => { end.success(()); () })
            Await.result(call, 30.seconds)
          }
        }(ExecutionContext.fromExecutor(threads))
      })(using implicitly, ExecutionContext.parasitic)
      Await.result(done, 60.seconds)
      early.get() shouldBe 0
    } finally {
      threads.shutdownNow()
      ends.shutdownNow()
      ()
    }
  }
}
