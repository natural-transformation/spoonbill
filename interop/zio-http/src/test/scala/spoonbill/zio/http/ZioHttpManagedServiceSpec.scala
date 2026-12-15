package spoonbill.zio.http

import ZioHttpKeepAliveFixture.{ec, effect, runtime}
import java.io.IOException
import java.net.{InetSocketAddress, ServerSocket}
import java.util.concurrent.{CountDownLatch, TimeUnit}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.concurrent.Promise
import zio.{Duration, Task, Unsafe, ZIO}
import zio.http.{Path, Request, Server, Status, URL}

final class ZioHttpManagedServiceSpec extends AnyFlatSpec with Matchers {
  private val adapter = new ZioHttpSpoonbill[Any]

  private def run[A](program: Task[A]): A = {
    val bounded = program.timeoutFail(new RuntimeException("Managed service did not finish"))(Duration.fromSeconds(15))
    Unsafe.unsafe(implicit unsafe => runtime.unsafe.run(bounded).getOrThrowFiberFailure())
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
        adapter.managedService(fixture.config)(fixture.open).flatMap(routes => Server.install[Any](routes))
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
            routes <- acquire
            response <- routes.toHandler.runZIO(request)
            _ <- ZIO.attempt(response.status shouldBe Status.Ok)
            _ <- response.body.asString
          } yield routes
        }
        stale <- ZIO.scoped(replay.toHandler.runZIO(request))
        _ <- ZIO.attempt(stale.status shouldBe Status.ServiceUnavailable)
      } yield ()
    }
    fixture.registrations.get() shouldBe 2
    fixture.cancellations.get() shouldBe 2
  }
}
