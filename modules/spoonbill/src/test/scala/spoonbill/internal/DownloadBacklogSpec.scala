package spoonbill.internal

import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import org.scalatest.funsuite.AnyFunSuite
import scala.concurrent.{Await, ExecutionContext, Future}
import scala.concurrent.duration.*
import spoonbill.data.Bytes
import spoonbill.effect.{Queue, Reporter, Stream}

final class DownloadBacklogSpec extends AnyFunSuite {
  private given Reporter = Reporter.PrintReporter
  private given ExecutionContext = ExecutionContext.parasitic

  test("page shutdown cancels every unused offer without growing the Future stack") {
    val page = new Frontend[Future](Queue[Future, String]().stream, None)
    val count = 10000
    val canceled = new CountDownLatch(count)
    val calls = Vector.fill(count)(new AtomicInteger)
    calls.foreach { attempts =>
      val source = new Stream[Future, Bytes] {
        def pull(): Future[Option[Bytes]] = fail("unused offer was pulled")
        def cancel(): Future[Unit] = {
          attempts.incrementAndGet()
          canceled.countDown()
          Future.unit
        }
      }
      Await.result(page.downloadFile("report", source, None, "text/plain"), 5.seconds)
      assert(Await.result(page.outgoingMessages.pull(), 5.seconds).isDefined)
    }
    Await.result(page.close(), 10.seconds)
    Await.result(page.close(), 10.seconds)
    assert(canceled.await(10, java.util.concurrent.TimeUnit.SECONDS))
    assert(calls.forall(_.get() == 1))
  }
}
