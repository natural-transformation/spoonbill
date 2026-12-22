package spoonbill.zio.http

import ZioHttpKeepAliveFixture.{AppTask, ec, effect, runtime}
import java.io.IOException
import java.net.{InetSocketAddress, ServerSocket}
import java.util.concurrent.{CountDownLatch, TimeUnit}
import java.util.concurrent.atomic.AtomicInteger
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.concurrent.Promise
import spoonbill.server.ManagedSpoonbillService
import zio.{Duration, Task, Unsafe, ZIO}
import zio.http.{Path, Request, Server, Status, URL}

final class ZioHttpManagedServiceSpec extends AnyFlatSpec with Matchers {
  private val adapter = new ZioHttpSpoonbill[Any]

  private def run[A](program: Task[A]): A = {
    val bounded = program.timeoutFail(new RuntimeException("Managed service did not finish"))(Duration.fromSeconds(15))
    Unsafe.unsafe(implicit unsafe => runtime.unsafe.run(bounded).getOrThrowFiberFailure())
  }

  // Keep the real service but control the registration and retirement acknowledgements.
  private final class Registration(delayRetirement: Boolean = false, throwOnClose: Boolean = false) {
    private val fixture = new ManagedPageFixture
    private val starts = new AtomicInteger()
    private val ends = new AtomicInteger()
    private val closes = new AtomicInteger()
    val waiting = Promise[Unit]()
    val closing = Promise[Unit]()
    val registered = Promise[Unit]()
    val retired = Promise[Unit]()
    @volatile var ready = true
    @volatile var onReady: () => Unit = () => ()

    val acquire = adapter.managedService(fixture.config) { config =>
      val pages = fixture.open(config)
      new ManagedSpoonbillService[AppTask] {
        export pages.service
        def started = {
          starts.incrementAndGet()
          waiting.trySuccess(())
          registered.future
        }
        def termination = { ends.incrementAndGet(); retired.future }
        def isReady = {
          val result = ready && pages.isReady
          onReady()
          result
        }
        def close(): Unit = {
          closes.incrementAndGet()
          pages.close()
          closing.trySuccess(())
          if (!delayRetirement) retired.trySuccess(())
          if (throwOnClose) throw new IOException("Wrapper failed after initiating retirement")
        }
      }
    }

    // Let even a failed assertion or timeout finish a masked finalizer.
    def unblock = ZIO.succeed {
      registered.trySuccess(())
      retired.trySuccess(())
    }

    def checkReleased(): Unit = {
      starts.get() shouldBe 1
      ends.get() shouldBe 1
      closes.get() shouldBe 1
      fixture.cancellations.get() shouldBe 1
    }
  }

  "Managed routes" should "validate lazily before acquiring a page registration" in {
    val fixture = new ManagedPageFixture
    val invalid = adapter.managedService(fixture.config, wsMaxQueuedMessages = 0)(fixture.open)
    run(ZIO.scoped(invalid).either) should matchPattern { case Left(_: IllegalArgumentException) => }
    fixture.registrations.get() shouldBe 0
  }

  it should "release immediately if route construction fails inside a longer lived scope" in {
    val fixture = new ManagedPageFixture
    // Give only the adapter a bad mount. The page service must have returned a live handle.
    val opened = Promise[Unit]()
    val broken = adapter.managedService(fixture.config.copy(rootPath = null)) { _ =>
      val pages = fixture.open(fixture.config)
      opened.success(())
      pages
    }
    run(ZIO.scoped {
      for {
        result <- broken.either
        _ <- ZIO.attempt {
          opened.isCompleted shouldBe true
          result should matchPattern { case Left(_: NullPointerException) => }
          fixture.cancellations.get() shouldBe 1
        }
        _ <- adapter.managedService(fixture.config)(fixture.open)
      } yield ()
    })
    fixture.registrations.get() shouldBe 2
    fixture.cancellations.get() shouldBe 2
  }

  it should "release the registration on a failed listener bind" in {
    val fixture = new ManagedPageFixture
    val occupied = new ServerSocket()
    try {
      occupied.bind(new InetSocketAddress("127.0.0.1", 0))
      val start = ZIO.scoped[Server] {
        adapter.managedService(fixture.config)(fixture.open).flatMap(handle => Server.install[Any](handle.routes))
      }.provide(Server.defaultWith(_.binding("127.0.0.1", occupied.getLocalPort)))
      // The native Netty transport and the JDK report different IOException subtypes.
      val failure = run(start.exit)
      failure.causeOption.get.squash shouldBe a[IOException]
      fixture.registrations.get() shouldBe 1
      fixture.cancellations.get() shouldBe 1
    } finally occupied.close()
  }

  it should "release a late acquisition on interruption and open a fresh service on replay" in {
    val fixture = new ManagedPageFixture
    val opened = Promise[Unit]()
    val resume = new CountDownLatch(1)
    val acquire = adapter.managedService(fixture.config) { config =>
      val pages = fixture.open(config)
      opened.trySuccess(())
      if (!resume.await(8, TimeUnit.SECONDS)) {
        pages.close()
        throw new IllegalStateException("Opening the page service timed out")
      }
      pages
    }
    fixture.registrations.get() shouldBe 0
    run {
      for {
        owner <- ZIO.blocking(ZIO.scoped(acquire *> ZIO.never)).fork
        _ <- ZIO.fromFuture(_ => opened.future)
        _ <- owner.interruptFork
        _ <- ZIO.succeed(resume.countDown())
        exit <- owner.await
        _ <- ZIO.attempt {
          exit.isInterrupted shouldBe true
          fixture.cancellations.get() shouldBe 1
        }
        request = Request.get(URL(Path.root))
        replay <- ZIO.scoped {
          for {
            handle <- acquire
            response <- handle.routes.toHandler.runZIO(request)
            _ <- ZIO.attempt(response.status shouldBe Status.Ok)
            _ <- response.body.asString
          } yield handle.routes
        }
        stale <- ZIO.scoped(replay.toHandler.runZIO(request))
        _ <- ZIO.attempt(stale.status shouldBe Status.ServiceUnavailable)
      } yield ()
    }
    fixture.registrations.get() shouldBe 2
    fixture.cancellations.get() shouldBe 2
  }

  it should "interrupt a pending registration and wait for retirement inside a still open scope" in {
    val control = new Registration(delayRetirement = true, throwOnClose = true)
    run(ZIO.scoped {
      (for {
        owner <- control.acquire.fork
        _ <- ZIO.fromFuture(_ => control.waiting.future)
        _ <- owner.interruptFork
        _ <- ZIO.fromFuture(_ => control.closing.future)
        pending <- owner.poll
        _ <- ZIO.succeed(control.retired.success(()))
        result <- owner.await
        _ <- ZIO.attempt {
          pending shouldBe None
          result.isInterrupted shouldBe true
          control.registered.isCompleted shouldBe false
        }
      } yield ()).ensuring(control.unblock)
    })
    control.checkReleased()
  }

  for (lost <- Seq(false, true)) {
    val failure = if (lost) "lease loss before registration completes" else "registration failure"
    it should s"propagate $failure and release before the caller recovers" in {
      val control = new Registration(delayRetirement = true)
      val error = new IOException(failure)
      run(ZIO.scoped {
        (for {
          acquiring <- control.acquire.either.fork
          _ <- ZIO.fromFuture(_ => control.waiting.future)
          _ <- if (lost) ZIO.succeed(control.retired.failure(error))
               else ZIO.succeed(control.registered.failure(error)) *>
                 ZIO.fromFuture(_ => control.closing.future) *>
                 ZIO.succeed(control.retired.failure(new IOException("Retirement also failed")))
          result <- acquiring.join
          _ <- ZIO.attempt {
            result shouldBe Left(error)
            control.closing.isCompleted shouldBe true
          }
        } yield ()).ensuring(control.unblock)
      })
      control.checkReleased()
    }
  }

  it should "recheck readiness before publishing a successful registration" in {
    val control = new Registration()
    control.ready = false
    control.registered.success(())
    run(ZIO.scoped(control.acquire).either) should matchPattern { case Left(_: IllegalStateException) => }
    control.checkReleased()
  }

  it should "propagate a terminal error discovered during the readiness check" in {
    val control = new Registration()
    val failure = new IOException("Lost while checking readiness")
    control.registered.success(())
    control.onReady = () => { control.retired.failure(failure); () }
    run(ZIO.scoped(control.acquire).either) shouldBe Left(failure)
    control.checkReleased()
  }

  it should "resume dispatch after a temporary loss of readiness without reopening the service" in {
    val control = new Registration()
    control.registered.success(())
    val request = Request.get(URL(Path.root))
    run(ZIO.scoped {
      for {
        handle <- control.acquire
        _ <- ZIO.succeed { control.ready = false }
        paused <- handle.isReady
        refused <- handle.routes.toHandler.runZIO(request)
        _ <- ZIO.succeed { control.ready = true }
        ready <- handle.isReady
        accepted <- handle.routes.toHandler.runZIO(request)
        _ <- accepted.body.asString
        _ <- ZIO.attempt {
          paused shouldBe false
          refused.status shouldBe Status.ServiceUnavailable
          ready shouldBe true
          accepted.status shouldBe Status.Ok
        }
      } yield ()
    })
    control.checkReleased()
  }
}
