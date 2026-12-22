package spoonbill.server.internal.services

import avocet.dsl.*
import avocet.dsl.html.*
import cats.effect.{Deferred, IO, IOLocal}
import cats.effect.std.Queue
import cats.effect.unsafe.implicits.global
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.concurrent.{Await, ExecutionContext, Promise}
import scala.concurrent.duration.*
import spoonbill.{Extension, Qsid}
import spoonbill.cats.IO3Effect
import spoonbill.data.Bytes
import spoonbill.effect.{Effect, Reporter, Scheduler, Stream}
import spoonbill.server.{buildSpoonbillService, SpoonbillService, SpoonbillServiceConfig}
import spoonbill.state.javaSerialization.*
import spoonbill.state.ownership.{InMemoryLease, InMemoryPageStore, InMemoryStateRepository}
import spoonbill.state.ownership.StorageProtocol.*
import spoonbill.web.{PathAndQuery, Request}

final class PageStoreCancellationSpec extends AnyFlatSpec with Matchers {
  private given Effect[IO]       = new IO3Effect(global)
  private given ExecutionContext = ExecutionContext.global
  private val qsid = Qsid.of("device", "session")

  // A poll reports progress only after registering its waiter. Observe the
  // resulting rearm to cancel a waiting request without a wall-clock delay.
  private final class Idle(arms: Queue[IO, IO[Unit]]) extends SessionsService.IdleTiming[IO] {
    def unsafeScheduleOnce(delay: FiniteDuration)(job: => IO[Unit]): Scheduler.JobHandler[IO, Unit] =
      fail("Unexpected synchronous idle timer")

    def scheduleOnce(delay: FiniteDuration)(job: => IO[Unit]): IO[Scheduler.JobHandler[IO, Unit]] = IO.defer {
      val canceled = new AtomicBoolean()
      val handler = new Scheduler.JobHandler[IO, Unit] {
        def unsafeCancel(): Unit = canceled.set(true)
        def cancel(): IO[Unit]   = IO(unsafeCancel())
        def result: IO[Unit]     = IO.never
      }
      val fire = IO.defer(if (canceled.get()) fail("Fired an obsolete idle timer") else job)
      arms.offer(fire).as(handler)
    }
  }

  private def address(route: String, page: PageRef, seen: Int): PathAndQuery =
    PathAndQuery.fromString(s"/bridge/long-polling/session/$route?page=34b15d4d-a152-44b2-a0db-be6b4b1f0042&seen=$seen")
      .withParam(RenderReference.Parameter, RenderReference.encode(qsid, page))

  private def poll(service: SpoonbillService[IO], page: PageRef, seen: Int) =
    service.http(Request(Request.Method.Get, address("subscribe", page, seen), Nil, None, Stream.empty,
      Some("deviceId=device")))

  private def openPages(): InMemoryPageStore[IO] = {
    val store = InMemoryStateRepository(
      Limits(Millis(120000), Millis(30000), Millis(1000), Millis(5000), 1, 1, 1, 16, 8, 4096)
    )
    val timer = new InMemoryLease.Timer {
      def every(period: Millis)(tick: () => Unit): () => Unit = () => ()
    }
    InMemoryPageStore.open[IO](store, InMemoryLease.Settings(Millis(5000), 4), timer,
      reporter = Reporter.PrintReporter).toOption.get
  }

  "An owned view" should "inherit the attach context and survive cancellation of a waiting poll until idle" in {
    val pages = openPages()
    try {
      val checked = for {
        local     <- IOLocal("default")
        setup     <- Deferred[IO, String]
        destroyed <- Deferred[IO, Int]
        arms      <- Queue.unbounded[IO, IO[Unit]]
        config = SpoonbillServiceConfig[IO, Int, Unit](
          stateLoader = (_, _) => IO.raiseError(new AssertionError("Unexpected reload")),
          document = state => Html(body(p(s"count $state"))),
          extensions = List(Extension[IO, Int, Unit]("context") { _ =>
            local.get.flatMap(setup.complete).as(
              Extension.Handlers[IO, Int, Unit](onDestroy = state => destroyed.complete(state).void)
            )
          })
        )
        service = buildSpoonbillService(config, Some(pages), idleTiming = Some(new Idle(arms)))
        rendered <- pages.render(qsid.viewKey, 7, Millis(30000))(page => IO.pure(page))
        page      = rendered.toOption.get
        _        <- local.set("attach")
        first    <- poll(service, page, 0)
        _        <- first.body.fold(Bytes.empty)(_ ++ _)
        context  <- setup.get
        _        <- arms.take *> arms.take // Initial idle timer, then progress from the first poll.
        _        <- local.set("later request")
        pending  <- poll(service, page, 1).start
        _        <- arms.take.guarantee(pending.cancel)
        outcome  <- pending.join
        resumed  <- poll(service, page, 1).start
        expire   <- arms.take
        message  <- Stream(Bytes.wrap("""[6,"0"]""".getBytes("UTF-8"))).mat[IO]()
        posted   <- service.http(Request(Request.Method.Post, address("publish", page, 1), Nil, None, message,
                      Some("deviceId=device")))
        second   <- resumed.joinWithNever
        payload  <- second.body.fold(Bytes.empty)(_ ++ _)
        before   <- destroyed.tryGet
        _        <- expire
        last     <- destroyed.get
        after    <- pages.claim(page, Retention.Discard)(_ => IO.unit)
      } yield {
        context shouldBe "attach"
        first.header("spoonbill-frame") shouldBe Some("1")
        outcome.isCanceled shouldBe true
        posted.status.code shouldBe 200
        second.header("spoonbill-frame") shouldBe Some("2")
        payload.asUtf8String shouldBe "[16]"
        before shouldBe None
        last shouldBe 7
        after shouldBe Left(Rejection.Missing)
      }
      Await.result(checked.timeout(10.seconds).unsafeToFuture(), 12.seconds)
    } finally pages.close()
  }

  private final class Worker extends ExecutionContext {
    val stopping = new AtomicBoolean()
    val refused  = new AtomicBoolean()
    def execute(task: Runnable): Unit = {
      if (stopping.get()) {
        refused.set(true)
        throw new RejectedExecutionException("application executor stopped")
      }
      ExecutionContext.global.execute(task)
    }
    def reportFailure(error: Throwable): Unit = ExecutionContext.global.reportFailure(error)
  }

  // Never fire the ten-second deadlines. Successful teardown must cancel
  // both the wait for extension delivery and the onDestroy deadline.
  private def deadlines(timers: Queue[IO, IO[Unit]]) = new SessionsService.RequiredTiming[IO] {
    def scheduleOnce(delay: FiniteDuration)(job: => IO[Unit]): IO[Scheduler.JobHandler[IO, Unit]] = IO.defer {
      val canceled = Promise[Unit]()
      val timer = new Scheduler.JobHandler[IO, Unit] {
        def unsafeCancel(): Unit = { canceled.trySuccess(()); () }
        def cancel(): IO[Unit]   = IO(unsafeCancel())
        def result: IO[Unit]     = IO.never
      }
      timers.offer(IO.fromFuture(IO.pure(canceled.future))).as(timer)
    }
  }

  it should "run the acquired destructor and cancel its deadlines when the application executor shuts down" in {
    val worker = new Worker
    val pages = openPages()
    try {
      val checked = for {
        local     <- IOLocal("default")
        delivered <- Deferred[IO, Unit]
        destroyed <- Deferred[IO, (String, Int)]
        arms      <- Queue.unbounded[IO, IO[Unit]]
        timers    <- Queue.unbounded[IO, IO[Unit]]
        config = SpoonbillServiceConfig[IO, Int, Unit](
          stateLoader = (_, _) => IO.raiseError(new AssertionError("Unexpected reload")),
          document = state => Html(body(p(s"count $state"))),
          extensions = List(Extension[IO, Int, Unit]("resource") { _ =>
            local.get.map { acquired =>
              Extension.Handlers[IO, Int, Unit](
                onState = _ => delivered.complete(()).void,
                onDestroy = state => destroyed.complete(acquired -> state).void
              )
            }
          })
        )(worker)
        service = buildSpoonbillService(config, Some(pages), Some(new Idle(arms)), Some(deadlines(timers)))
        rendered <- pages.render(qsid.viewKey, 7, Millis(30000))(page => IO.pure(page))
        page      = rendered.toOption.get
        _        <- local.set("attach")
        first    <- poll(service, page, 0)
        _        <- first.body.fold(Bytes.empty)(_ ++ _)
        _        <- delivered.get
        _        <- timers.take.flatten *> timers.take.flatten // Claim and extension setup.
        expire   <- arms.take *> arms.take
        _        <- local.set("shutdown")
        _        <- IO(worker.stopping.set(true))
        result   <- (expire *> destroyed.get <* timers.take.flatten <* timers.take.flatten).timeout(3.seconds)
        after    <- pages.claim(page, Retention.Discard)(_ => IO.unit)
      } yield {
        worker.refused.get() shouldBe true
        result shouldBe ("attach" -> 7)
        after shouldBe Left(Rejection.Missing)
      }
      Await.result(checked.timeout(8.seconds).unsafeToFuture(), 9.seconds)
    } finally pages.close()
  }

  it should "ask a waiting poll to retry and destroy its view once on shutdown without an idle timeout" in {
    val worker = new Worker
    val pages  = openPages()
    try {
      val checked = for {
        destroyed <- Queue.unbounded[IO, Int]
        arms      <- Queue.unbounded[IO, IO[Unit]]
        timers    <- Queue.unbounded[IO, IO[Unit]]
        config = SpoonbillServiceConfig[IO, Int, Unit](
          stateLoader = (_, _) => IO.raiseError(new AssertionError("Unexpected reload")),
          document = state => Html(body(p(s"count $state"))),
          extensions = List(Extension[IO, Int, Unit]("resource") { _ =>
            IO.pure(Extension.Handlers[IO, Int, Unit](onDestroy = state => destroyed.offer(state)))
          })
        )(worker)
        service = buildSpoonbillService(config, Some(pages), Some(new Idle(arms)), Some(deadlines(timers)))
        rendered <- pages.render(qsid.viewKey, 7, Millis(30000))(page => IO.pure(page))
        page      = rendered.toOption.get
        first    <- poll(service, page, 0)
        _        <- first.body.fold(Bytes.empty)(_ ++ _)
        _        <- timers.take.flatten *> timers.take.flatten
        _        <- arms.take *> arms.take
        response <- poll(service, page, 1).start.bracket { pending =>
                      // The rearm proves the second poll is waiting before shutdown.
                      arms.take *> IO(worker.stopping.set(true)) *> IO(pages.close()) *> pending.joinWithNever
                    }(_.cancel)
        payload  <- response.body.fold(Bytes.empty)(_ ++ _)
        last     <- destroyed.take
        _        <- IO(pages.close())
        _        <- timers.take.flatten *> timers.take.flatten
        extra    <- destroyed.tryTake
      } yield {
        first.header("spoonbill-frame") shouldBe Some("1")
        response.status.code shouldBe 503
        response.header("spoonbill-frame") shouldBe None
        response.header("spoonbill-dom") shouldBe None
        payload.asUtf8String shouldBe ""
        worker.refused.get() shouldBe true
        last shouldBe 7
        extra shouldBe None
      }
      Await.result(checked.timeout(8.seconds).unsafeToFuture(), 9.seconds)
    } finally pages.close()
  }
}
