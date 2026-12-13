package spoonbill.state.ownership

import avocet.Id
import cats.effect.{Deferred, IO, IOLocal}
import cats.effect.unsafe.implicits.global
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.concurrent.Await
import scala.concurrent.duration.*
import spoonbill.Qsid
import spoonbill.cats.IO3Effect
import spoonbill.effect.{Effect, Reporter}
import spoonbill.state.{StateDeserializer, StateManager, StateSerializer}
import StorageProtocol.*
import StorageProtocol.Command.*
import StorageProtocol.Result.*
import StorageProtocol.Retention.Discard

class InMemoryLeaseCancellationSpec extends AnyFlatSpec with Matchers {
  private given Effect[IO]              = new IO3Effect(global)
  private given StateSerializer[Byte]   = value => Array(value)
  private given StateDeserializer[Byte] = _.headOption

  private final class Fixture {
    val limits = Limits(Millis(10), Millis(5), Millis(20), Millis(30), 2, 1, 1, 16, 1, 16)
    val store  = new InMemoryStateRepository(limits, () => 0L)
    val timer  = new InMemoryLease.Timer {
      def every(period: Millis)(tick: () => Unit): () => Unit = () => ()
    }
    val client = store.client[IO]
    def send(command: Command): Result =
      client.admit(command).flatMap(id => client.commit(id.toOption.get)).unsafeRunSync()
    val token = send(Reserve(Qsid.of("io", "page").viewKey)).asInstanceOf[Reserved].render
    send(Publish(token, Vector[Byte](1), Millis(5))) shouldBe Published(token.page)
    def open(effect: Effect[IO]): InMemoryLease[IO] =
      InMemoryLease.open[IO](store, InMemoryLease.Settings(Millis(3), 4), timer, reporter = Reporter.PrintReporter)(
        using effect
      ).toOption.get
  }

  "A cancelled request" should "leave the page fresh when its finalizer runs before acquisition" in {
    // Force the ordering possible on Cats Effect 2 and Monix with a lazy task.
    val early = new IO3Effect(global) {
      override def guarantee[A](task: IO[A])(finalizer: => IO[Unit]): IO[A] = finalizer *> task
    }
    val f       = new Fixture
    val first   = f.open(early)
    val next    = f.open(summon[Effect[IO]])
    try {
      val cancelled = first.claim[Unit](f.token.page, Discard)(_ => IO.raiseError(new AssertionError("late setup")))
      cancelled.unsafeRunSync() shouldBe Left(Rejection.Lost)
      next.claim(f.token.page, Discard)(_.manager.read[Byte](Id.TopLevel)).unsafeRunSync() shouldBe
        Right(Some(1.toByte))
    } finally {
      first.close()
      next.close()
    }
  }

  it should "release its retained view for immediate recovery on the same lease" in {
    val f       = new Fixture
    val token   = f.token
    val service = f.open(summon[Effect[IO]])
    try {
      val checked = for {
        local   <- IOLocal("default")
        entered <- Deferred[IO, (String, StateManager[IO])]
        _       <- local.set("request")
        request <- service.claim(token.page, Retention.KeepFor(Millis(5))) { view =>
          view.manager.write(Id.TopLevel, 2.toByte) *>
            local.get.flatMap(context => entered.complete(context -> view.manager)) *>
            IO.never[Unit]
        }.start
        previous <- entered.get.guarantee(request.cancel)
        outcome  <- request.join
        recovered <- service.recover(token.page, Retention.Discard) { next =>
          previous._2.write(Id.TopLevel, 3.toByte).attempt.flatMap {
            case Left(error: InMemoryStateRepository.Rejected) if error.reason == Rejection.Lost =>
              next.manager.read[Byte](Id.TopLevel)
            case result => IO.raiseError(new AssertionError(s"Unexpected stale write result: $result"))
          }
        }
      } yield {
        previous._1 shouldBe "request"
        outcome.isCanceled shouldBe true
        recovered shouldBe Right(Some(2.toByte))
      }
      Await.result(checked.timeout(5.seconds).unsafeToFuture(), 6.seconds)
    } finally service.close()
  }
}
