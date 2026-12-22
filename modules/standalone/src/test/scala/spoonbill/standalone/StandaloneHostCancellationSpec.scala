package spoonbill.standalone

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import java.net.{InetSocketAddress, ServerSocket, SocketAddress}
import java.util.concurrent.{LinkedBlockingQueue, TimeUnit}
import java.util.concurrent.atomic.AtomicInteger
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.concurrent.{Await, Promise}
import scala.concurrent.duration.*
import spoonbill.cats.IO3Effect
import spoonbill.effect.Effect
import spoonbill.server.{ManagedSpoonbillService, spoonbillService, SpoonbillServiceConfig}
import spoonbill.server.internal.services.ManagedPageService
import spoonbill.state.javaSerialization.*
import spoonbill.state.ownership.{InMemoryLease, InMemoryStateRepository}
import spoonbill.state.ownership.StorageProtocol.{Limits, Millis}

final class StandaloneHostCancellationSpec extends AnyFlatSpec with Matchers {
  private given Effect[IO] = new IO3Effect(global)
  private def run[A](task: IO[A]): A = Await.result(task.unsafeToFuture(), 5.seconds)

  "Cancelling a standalone run" should "release its listener, hook and lease before the same IO runs again" in {
    val installed = new LinkedBlockingQueue[SocketAddress]()
    val removed   = new AtomicInteger()
    val opened    = new AtomicInteger()
    val closed    = new AtomicInteger()
    val timer = new InMemoryLease.Timer {
      def every(period: Millis)(tick: () => Unit): () => Unit = {
        opened.incrementAndGet()
        () => { closed.incrementAndGet(); () }
      }
    }
    // Only one host can register at a time, even across repeated evaluations.
    val store = InMemoryStateRepository(
      Limits(Millis(120000), Millis(30000), Millis(1000), Millis(5000), 1, 1, 1, 16, 8, 4096)
    )
    val app = new SpoonbillApp[IO, Array[Byte], Int, Unit](new InetSocketAddress("127.0.0.1", 0), true) {
      val config = IO.pure(SpoonbillServiceConfig[IO, Int, Unit](stateLoader = (_, _) => IO.pure(1)))
      override protected def openPages(cfg: SpoonbillServiceConfig[IO, Int, Unit]) =
        Some(ManagedPageService.open(cfg, store, InMemoryLease.Settings(Millis(5000), 4), timer))
    }
    try {
      val serve = app.runServer { (address, _) =>
        installed.add(address)
        () => { removed.incrementAndGet(); () }
      }
      opened.get() shouldBe 0
      for (attempt <- 1 to 2) {
        val fiber = run(serve.start)
        val bound = try {
          val address = Option(installed.poll(5, TimeUnit.SECONDS)).getOrElse(fail("Listener did not start"))
          opened.get() shouldBe attempt
          removed.get() shouldBe (attempt - 1)
          closed.get() shouldBe (attempt - 1)
          address
        } finally run(fiber.cancel)
        run(fiber.join).isCanceled shouldBe true
        removed.get() shouldBe attempt
        closed.get() shouldBe attempt
        val probe = new ServerSocket()
        try probe.bind(bound)
        finally probe.close()
      }
    } finally {
      app.channelGroup.shutdownNow()
      app.channelGroup.awaitTermination(5, TimeUnit.SECONDS)
      app.executionContext.shutdown()
    }
  }

  it should "close during pending registration and wait for retirement before cancellation returns" in {
    val waiting = Promise[Unit]()
    val registration = Promise[Unit]()
    val closing = Promise[Unit]()
    val retired = Promise[Unit]()
    val closes = new AtomicInteger()
    val app = new SpoonbillApp[IO, Array[Byte], Int, Unit](new InetSocketAddress("127.0.0.1", 0)) {
      val config = IO.pure(SpoonbillServiceConfig[IO, Int, Unit](stateLoader = (_, _) => IO.pure(1)))
      override protected def openPages(cfg: SpoonbillServiceConfig[IO, Int, Unit]) =
        Some(new ManagedSpoonbillService[IO] {
          lazy val service = spoonbillService(cfg)
          def started = { waiting.trySuccess(()); registration.future }
          def isReady = false
          def termination = retired.future
          def close(): Unit = { closes.incrementAndGet(); closing.trySuccess(()); () }
        })
    }
    try {
      val fiber = run(app.runServer((_, _) => fail("Registration is still pending")).start)
      try {
        Await.result(waiting.future, 5.seconds)
        val cancelled = fiber.cancel.unsafeToFuture()
        Await.result(closing.future, 5.seconds)
        cancelled.isCompleted shouldBe false
        retired.success(())
        Await.result(cancelled, 5.seconds)
        run(fiber.join).isCanceled shouldBe true
        closes.get() shouldBe 1
      } finally {
        registration.trySuccess(())
        retired.trySuccess(())
        run(fiber.cancel)
      }
    } finally {
      app.channelGroup.shutdownNow()
      app.executionContext.shutdown()
    }
  }
}
