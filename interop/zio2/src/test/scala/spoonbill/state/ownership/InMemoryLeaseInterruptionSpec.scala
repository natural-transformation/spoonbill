package spoonbill.state.ownership

import _root_.zio.{Duration, FiberRef, Promise, Runtime, Task, ZIO}
import avocet.Id
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.concurrent.Await
import scala.concurrent.duration.DurationInt
import spoonbill.Qsid
import spoonbill.effect.{Effect, Reporter}
import spoonbill.state.{StateDeserializer, StateSerializer}
import spoonbill.zio.taskEffectInstance
import StorageProtocol.*
import StorageProtocol.Command.*
import StorageProtocol.Result.*
import StorageProtocol.Retention.*

final class InMemoryLeaseInterruptionSpec extends AnyFlatSpec with Matchers {
  private given Effect[Task]            = taskEffectInstance(Runtime.default)
  private given StateSerializer[Byte]   = value => Array(value)
  private given StateDeserializer[Byte] = _.headOption

  private def run[A](task: Task[A]): A = Await.result(
    Effect[Task].toFuture(task.timeoutFail(new IllegalStateException("Lease timeout"))(Duration.fromSeconds(30))),
    31.seconds
  )

  private val limits = Limits(Millis(10), Millis(5), Millis(20), Millis(30), 1, 1, 1, 16, 1, 16)
  private val timer  = new InMemoryLease.Timer {
    def every(period: Millis)(tick: () => Unit): () => Unit = () => ()
  }

  "An interrupted render" should "release its reservation for immediate publication on the same service" in {
    val store = new InMemoryStateRepository(limits, () => 0L)
    val key   = Qsid.of("zio", "page").viewKey
    val service = InMemoryPageStore
      .open[Task](store, InMemoryLease.Settings(Millis(3), 4), timer, reporter = Reporter.PrintReporter)
      .toOption.get
    try run(ZIO.scoped {
      for {
        local   <- FiberRef.make("default")
        entered <- Promise.make[Nothing, String]
        first <- (local.set("render") *> service.render(key, 1.toByte, Millis(5)) { _ =>
          local.get.flatMap(entered.succeed(_)) *> ZIO.never
        }).fork
        context <- entered.await
        exit    <- first.interrupt
        next    <- service.render(key, 2.toByte, Millis(5))(page => ZIO.succeed(page))
        value   <- service.claim(next.toOption.get, Discard)(_.manager.read[Byte](Id.TopLevel))
      } yield {
        context shouldBe "render"
        exit.isInterrupted shouldBe true
        value shouldBe Right(Some(2.toByte))
      }
    }) finally service.close()
  }

  "An interrupted claim" should "permit immediate recovery and fence a late finalizer after explicit release" in {
    val store  = new InMemoryStateRepository(limits, () => 0L)
    val client = store.client[Task]
    def send(command: Command): Result = run(client.admit(command).flatMap(id => client.commit(id.toOption.get)))
    val token = send(Reserve(Qsid.of("zio", "page").viewKey)).asInstanceOf[Reserved].render
    send(Publish(token, Vector[Byte](1), Millis(5))) shouldBe Published(token.page)
    val keep    = KeepFor(Millis(5))
    val service = InMemoryLease
      .open[Task](store, InMemoryLease.Settings(Millis(3), 4), timer, reporter = Reporter.PrintReporter)
      .toOption.get
    try run(ZIO.scoped {
      for {
        local    <- FiberRef.make("default")
        entered  <- Promise.make[Nothing, String]
        released <- Promise.make[Nothing, String]
        first <- (local.set("claim") *> service.claim[Unit](token.page, keep) { view =>
          view.manager.write(Id.TopLevel, 2.toByte) *> local.get.flatMap(entered.succeed(_)) *> ZIO.never
        }).fork
        claimContext <- entered.await
        firstExit    <- first.interrupt
        second <- (local.set("recovery") *> service.recover[Unit](token.page, Discard) { view =>
          view.release(keep) *> local.get.flatMap(released.succeed(_)) *> ZIO.never
        }).fork
        recoveryContext <- released.await
        // Interrupt only once a successor owns the same page. The old fallback would discard it.
        result <- service.recover(token.page, Discard) { view =>
          for {
            secondExit <- second.interrupt
            live       <- view.live
            value      <- view.manager.read[Byte](Id.TopLevel)
          } yield (secondExit.isInterrupted, live, value)
        }
      } yield {
        claimContext shouldBe "claim"
        recoveryContext shouldBe "recovery"
        firstExit.isInterrupted shouldBe true
        result shouldBe Right((true, true, Some(2.toByte)))
      }
    }) finally service.close()
  }
}
