package spoonbill.effect

import java.io.IOException
import java.util.concurrent.ConcurrentLinkedQueue
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.concurrent.{Await, ExecutionContext, Future}
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*
import spoonbill.effect.scoped.{Resource, Scope, Sink, Stream as Plan, StreamRuntime}
import spoonbill.effect.scoped.ScopeMachine.Exit

/** Same visibility as a transport adapter outside the scoped interpreter. */
final class HostReceiptSpec extends AnyFlatSpec with Matchers {
  private given ExecutionContext = ExecutionContext.parasitic

  "A host" should "inspect errors and acknowledge only the one its response handles" in {
    val reports = new ConcurrentLinkedQueue[Throwable]
    given StreamRuntime[Future] = StreamRuntime.future(Effect.futureEffect, e => { reports.add(e); () })
    val writeError = new IOException("disk full")
    val closeError = new IOException("close")
    val target = new Sink[Future, Int] {
      def write(value: Int): Future[Unit] = Future.failed(writeError)
      def finish(): Future[Unit] = Future.unit
    }
    val sink = Resource[Future, Sink[Future, Int]](
      _.acquire(Future.successful(target))(_ => Future.unit),
      _ => Future.unit,
      _ => Future.failed(closeError)
    )
    val answer = Scope.scoped[Future, Int] { page =>
      val receipt = page.newReceipt()
      val other = page.newReceipt()
      receipt.transfer(Plan.Values(Vector(1)), sink).map { outcome =>
        val cause = outcome.exit match {
          case Exit.Failed(c) => c
          case result => fail(s"Expected a failed transfer, got $result")
        }
        receipt.error(cause) should be theSameInstanceAs writeError
        receipt.error(outcome.cleanupError.get) should be theSameInstanceAs closeError
        other.end()
        an[IllegalArgumentException] should be thrownBy other.error(cause)
        val status = receipt.error(cause) match {
          case _: IOException if receipt.handled(cause) => 500
          case error => fail(s"Unexpected failure $error")
        }
        receipt.end()
        receipt.error(cause) should be theSameInstanceAs writeError
        status
      }
    }
    Await.result(answer, 5.seconds) shouldBe 500
    reports.asScala.toList shouldBe List(closeError)
  }
}
