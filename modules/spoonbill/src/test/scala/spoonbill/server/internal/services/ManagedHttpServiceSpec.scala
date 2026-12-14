package spoonbill.server.internal.services

import java.util.concurrent.atomic.AtomicInteger
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.concurrent.{Await, ExecutionContext, Future, Promise}
import scala.concurrent.duration.*
import spoonbill.effect.Effect
import spoonbill.server.SpoonbillServiceConfig
import spoonbill.state.javaSerialization.*
import spoonbill.state.ownership.{InMemoryLease, InMemoryStateRepository}
import spoonbill.state.ownership.StorageProtocol.{Limits, Millis}

final class ManagedHttpServiceSpec extends AnyFlatSpec with Matchers {
  private given Effect[Future] = Effect.futureEffect
  private given ExecutionContext = ExecutionContext.parasitic
  private def await[A](future: Future[A]): A = Await.result(future, 5.seconds)

  private final class Host(onCancel: () => Unit = () => ()) {
    val cancellations = new AtomicInteger()
    private val timer = new InMemoryLease.Timer {
      def every(period: Millis)(tick: () => Unit): () => Unit =
        () => { cancellations.incrementAndGet(); onCancel() }
    }
    val pages = ManagedPageService.open(
      SpoonbillServiceConfig[Future, Int, Unit](stateLoader = (_, _) => Future.successful(7)),
      InMemoryStateRepository(Limits(Millis(60000), Millis(30000), Millis(1000), Millis(5000), 1, 4, 4, 32, 8, 65536)),
      InMemoryLease.Settings(Millis(5000), 4),
      timer
    )
    def service = ManagedHttpService(pages)((server, _) => server)
    private val installed = Promise[() => Future[Unit]]()
    def install(stop: () => Future[Unit]): Unit = { installed.success(stop); () }
    def stop(): Future[Unit] = await(installed.future)()
  }

  "An HTTP host" should "preserve a route construction failure when cancelling renewal also throws" in {
    val cleanup = new IllegalStateException("timer cancellation")
    val host = new Host(() => throw cleanup)
    val primary = new IllegalArgumentException("routes")
    intercept[IllegalArgumentException](ManagedHttpService(host.pages)((_, _) => throw primary)) should be theSameInstanceAs primary
    primary.getSuppressed.toSeq shouldBe Seq(cleanup)
    host.cancellations.get() shouldBe 1
  }

  it should "skip binding if shutdown runs during task installation" in {
    val host = new Host()
    var listened = false
    val binding = host.service.bind[Unit](stop => await(stop())) { _ =>
      listened = true
      Future.unit
    }(_ => Future.unit)
    intercept[IllegalStateException](await(binding))
    // A thrown assertion inside listen would be caught after shutdown already won.
    listened shouldBe false
    host.cancellations.get() shouldBe 1
  }

  for (stage <- Seq("install", "listen", "bind")) {
    it should s"keep the $stage failure and retire the service even if cleanup fails" in {
      val primary = new IllegalArgumentException(stage)
      val cleanup = new IllegalStateException("timer cancellation")
      val host = new Host(() => throw cleanup)
      val pending = Promise[Unit]()
      val binding = host.service.bind[Unit] { stop =>
        if (stage == "install") throw primary
        host.install(stop)
      } { _ =>
        if (stage == "listen") throw primary
        pending.future
      }(_ => Future.unit)
      pending.failure(primary)
      intercept[IllegalArgumentException](await(binding)) should be theSameInstanceAs primary
      primary.getSuppressed.toSeq shouldBe Seq(cleanup)
      host.cancellations.get() shouldBe 1
    }
  }

  for (duringClose <- Seq(true, false)) {
    it should s"terminate a late listener without publishing it (during close=$duringClose)" in {
      val pending = Promise[Int]()
      val host = new Host(() => if (duringClose) { pending.success(7); () })
      val terminated = Promise[Int]()
      val calls = new AtomicInteger()
      val binding = host.service.bind(host.install)(_ => pending.future) { listener =>
        calls.incrementAndGet()
        terminated.trySuccess(listener)
        Future.unit
      }
      await(host.stop())
      host.cancellations.get() shouldBe 1
      intercept[IllegalStateException](await(binding))
      if (!duringClose) pending.success(7)
      await(terminated.future) shouldBe 7
      await(host.stop())
      calls.get() shouldBe 1
    }
  }

  it should "wait for all attached sockets after HTTP termination without retaining earlier connections" in {
    val host = new Host()
    val first = Promise[Unit]()
    val second = Promise[Unit]()
    val service = ManagedHttpService(host.pages)((_, sockets) => sockets)
    val binding = service.bind(host.install) { sockets =>
      sockets.attach(Future.unit)(()) shouldBe true
      sockets.attach(first.future)(()) shouldBe true
      sockets.attach(second.future)(()) shouldBe true
      Future.successful(())
    }(_ => Future.unit)
    await(binding)
    val stopped = host.stop()
    host.cancellations.get() shouldBe 1
    stopped.isCompleted shouldBe false
    first.failure(new IllegalStateException("Disconnected"))
    stopped.isCompleted shouldBe false
    second.success(())
    await(stopped)
  }

  it should "return the reservation when a prepared WebSocket has already timed out" in {
    val sockets = new ManagedHttpService.Sockets
    intercept[IllegalStateException](sockets.attach(Future.never)(throw new IllegalStateException("Expired")))
    sockets.close()
    await(sockets.drained)
    sockets.attach(Future.never)(fail("Unexpected transfer")) shouldBe false
  }

  it should "report a page close failure after the listener and attached socket have drained" in {
    val cleanup = new IllegalStateException("timer cancellation")
    val host = new Host(() => throw cleanup)
    val draining = Promise[Unit]()
    val listener = Promise[Unit]()
    val socket = Promise[Unit]()
    val service = ManagedHttpService(host.pages)((_, sockets) => sockets)
    await(service.bind(host.install) { sockets =>
      sockets.attach(socket.future)(()) shouldBe true
      Future.unit
    } { _ =>
      draining.success(())
      listener.future
    })

    val stopped = host.stop()
    await(draining.future)
    host.cancellations.get() shouldBe 1
    stopped.isCompleted shouldBe false
    listener.success(())
    stopped.isCompleted shouldBe false
    socket.success(())
    intercept[IllegalStateException](await(stopped)) should be theSameInstanceAs cleanup
  }

  it should "retire pages before draining and share the drain failure with every stop caller" in {
    val host = new Host()
    val drain = Promise[Unit]()
    val calls = new AtomicInteger()
    val socket = Promise[Unit]()
    val service = ManagedHttpService(host.pages)((_, sockets) => sockets)
    val binding = service.bind(host.install) { sockets =>
      sockets.attach(socket.future)(()) shouldBe true
      Future.successful(7)
    } { listener =>
      listener shouldBe 7
      host.cancellations.get() shouldBe 1
      calls.incrementAndGet()
      drain.future
    }
    await(binding) shouldBe 7
    host.cancellations.get() shouldBe 0
    val first = host.stop()
    val second = host.stop()
    first.isCompleted shouldBe false
    second.isCompleted shouldBe false
    val error = new IllegalStateException("drain")
    drain.failure(error)
    first.isCompleted shouldBe false
    socket.success(())
    Seq(first, second, host.stop()).foreach { stopped =>
      intercept[IllegalStateException](await(stopped)) should be theSameInstanceAs error
    }
    calls.get() shouldBe 1
    host.cancellations.get() shouldBe 1
  }
}
