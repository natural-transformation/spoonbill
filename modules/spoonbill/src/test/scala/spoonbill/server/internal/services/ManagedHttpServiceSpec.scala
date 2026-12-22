package spoonbill.server.internal.services

import java.util.concurrent.atomic.AtomicInteger
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.concurrent.{Await, ExecutionContext, Future, Promise}
import scala.concurrent.duration.*
import spoonbill.effect.Effect
import spoonbill.server.{ManagedSpoonbillService, SpoonbillServiceConfig}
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
    private val installed = Promise[ManagedHttpService.Shutdown]()
    def install(stop: ManagedHttpService.Shutdown): Unit = { installed.success(stop); () }
    def stop(): Future[Unit] = await(installed.future)()
    def unbind(): Future[Unit] = await(installed.future).unbind()
  }

  // Keep the real service but control the independent registration, bind
  // and retirement replies, including a reply arriving after a local close.
  private final class Delayed extends ManagedSpoonbillService[Future] {
    val registration = Promise[Unit]()
    val retirement = Promise[Unit]()
    val closed = Promise[Unit]()
    val listening = Promise[Unit]()
    val listener = Promise[Int]()
    val terminated = Promise[Int]()
    @volatile var ready = true
    private val host = new Host(() => { closed.success(()); () })
    val service = host.pages.service
    val started = registration.future
    def isReady = ready && !retirement.isCompleted && host.pages.isReady
    val termination = retirement.future
    def close(): Unit = host.pages.close()
    def stop(): Future[Unit] = host.stop()
    def unbind(): Future[Unit] = host.unbind()

    def bind(drain: Future[Unit] = Future.unit): Future[Int] = ManagedHttpService(this)((server, _) => server).bind(host.install) { _ =>
      listening.success(())
      listener.future
    } { port =>
      terminated.success(port)
      drain
    }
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

  it should "wait for registration before listening and for retirement before completing shutdown" in {
    val pages = new Delayed
    val binding = pages.bind()
    pages.listening.isCompleted shouldBe false
    pages.registration.success(())
    await(pages.listening.future)
    pages.listener.success(7)
    await(binding) shouldBe 7
    val stopped = pages.stop()
    await(pages.closed.future)
    stopped.isCompleted shouldBe false
    pages.retirement.success(())
    await(stopped)
    await(pages.terminated.future) shouldBe 7
  }

  it should "stop while registration is pending and ignore a late grant" in {
    val pages = new Delayed
    val binding = pages.bind()
    val stopped = pages.stop()
    await(pages.closed.future)
    pages.retirement.success(())
    await(stopped)
    await(binding.failed) shouldBe a[IllegalStateException]
    pages.registration.success(())
    pages.listening.isCompleted shouldBe false
  }

  it should "surface terminal page loss without waiting for the registration reply" in {
    val pages = new Delayed
    val binding = pages.bind()
    val lost = new IllegalStateException("Lease lost during startup")
    pages.retirement.failure(lost)
    await(binding.failed) should be theSameInstanceAs lost
    await(pages.closed.future)
    pages.listening.isCompleted shouldBe false
  }

  for (stage <- Seq("registration", "bind")) {
    it should s"await retirement and keep the original $stage failure when retirement also fails" in {
      val pages = new Delayed
      val binding = pages.bind()
      val error = new IllegalArgumentException(stage)
      if (stage == "registration") pages.registration.failure(error)
      else {
        pages.registration.success(())
        await(pages.listening.future)
        pages.listener.failure(error)
      }
      await(pages.closed.future)
      binding.isCompleted shouldBe false
      val cleanup = new IllegalStateException("Retirement failed")
      pages.retirement.failure(cleanup)
      await(binding.failed) should be theSameInstanceAs error
      error.getSuppressed.toSeq shouldBe Seq(cleanup)
      await(pages.stop())
      pages.listening.isCompleted shouldBe (stage == "bind")
    }
  }

  for (stage <- Seq("listen", "publish")) {
    it should s"check current page readiness before $stage" in {
      val pages = new Delayed
      val binding = pages.bind()
      if (stage == "listen") {
        pages.ready = false
        pages.registration.success(())
      } else {
        pages.registration.success(())
        await(pages.listening.future)
        pages.ready = false
        pages.listener.success(7)
      }
      await(pages.closed.future)
      pages.retirement.success(())
      await(binding.failed) shouldBe a[IllegalStateException]
      if (stage == "listen") pages.listening.isCompleted shouldBe false
      else await(pages.terminated.future) shouldBe 7
    }
  }

  it should "stop on page loss without replaying it to a later actor unbind phase" in {
    val pages = new Delayed
    val binding = pages.bind()
    pages.registration.success(())
    pages.listener.success(7)
    await(binding) shouldBe 7
    val lost = new IllegalStateException("Lease lost")
    pages.retirement.failure(lost)
    await(pages.terminated.future) shouldBe 7
    await(pages.unbind())
    await(pages.termination.failed) should be theSameInstanceAs lost
    await(pages.stop().failed) should be theSameInstanceAs lost
  }

  it should "still wait for a failed listener drain on unbind after page loss" in {
    val pages = new Delayed
    val drain = Promise[Unit]()
    val binding = pages.bind(drain.future)
    pages.registration.success(())
    pages.listener.success(7)
    await(binding) shouldBe 7
    val lost = new IllegalStateException("Lease lost")
    pages.retirement.failure(lost)
    await(pages.terminated.future) shouldBe 7
    val unbinding = pages.unbind()
    unbinding.isCompleted shouldBe false
    val failure = new IllegalStateException("Listener failed")
    drain.failure(failure)
    await(unbinding.failed) should be theSameInstanceAs failure
    await(pages.stop().failed) should be theSameInstanceAs lost
    lost.getSuppressed.toSeq shouldBe Seq(failure)
  }

  it should "report remote retirement failure when unbind initiated shutdown" in {
    val pages = new Delayed
    val binding = pages.bind()
    pages.registration.success(())
    pages.listener.success(7)
    await(binding) shouldBe 7
    val unbinding = pages.unbind()
    await(pages.closed.future)
    val failure = new IllegalStateException("Retirement failed")
    pages.retirement.failure(failure)
    await(unbinding.failed) should be theSameInstanceAs failure
  }

  it should "surface a lease failure delivered after the readiness check discovers expiry" in {
    val pages = new Delayed
    val binding = pages.bind()
    pages.ready = false
    pages.registration.success(())
    await(pages.closed.future)
    val lost = new IllegalStateException("Lease expired")
    pages.retirement.failure(lost)
    await(binding.failed) should be theSameInstanceAs lost
    pages.listening.isCompleted shouldBe false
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

  it should "keep the page failure first when the listener also fails to drain" in {
    val cleanup = new IllegalStateException("timer cancellation")
    val drain = new IllegalStateException("drain")
    val host = new Host(() => throw cleanup)
    await(host.service.bind(host.install)(_ => Future.unit)(_ => Future.failed(drain)))
    await(host.unbind().failed) should be theSameInstanceAs cleanup
    await(host.stop().failed) should be theSameInstanceAs cleanup
    cleanup.getSuppressed.toSeq shouldBe Seq(drain)
  }

  it should "observe a wrapper's registration and termination signals once across readiness checks" in {
    val host = new Host()
    val grants = new AtomicInteger()
    val stops = new AtomicInteger()
    val wrapped = new ManagedSpoonbillService[Future] {
      export host.pages.{service, isReady, close}
      def started = {
        grants.incrementAndGet()
        host.pages.started.map(identity)
      }
      def termination = {
        stops.incrementAndGet()
        host.pages.termination.map(identity)
      }
    }
    val routes = ManagedHttpService(wrapped)((server, _) => server)
    await(routes.bind(host.install)(_ => Future.successful(7))(_ => Future.unit)) shouldBe 7
    await(routes.started)
    routes.isReady shouldBe true
    await(host.stop())
    await(routes.termination)
    routes.isReady shouldBe false
    grants.get() shouldBe 1
    stops.get() shouldBe 1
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
