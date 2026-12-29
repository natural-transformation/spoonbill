package spoonbill.effect.scoped

import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import scala.concurrent.{Await, Future, Promise}
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*
import org.scalatest.freespec.AnyFreeSpec
import spoonbill.effect.Effect
import ScopeMachine.{Cause, Exit, Outcome}

final class ReceiptSpec extends AnyFreeSpec with ReceiptContract {
  receiptTests(new FutureStreamBackend(Effect.futureEffect))

  "A receipt assigns exactly one disposition to every cause in every order" in {
    import ReceiptMachine.*
    import Event.*, Disposition.*
    val primary, cleanup = new Cause
    val result = Outcome(Exit.Failed(primary), Some(cleanup))
    val events = List(Complete(result), Complete(result), Handle(primary), Handle(primary), Handle(cleanup), End, End)
    val started = step(State.Ready, Start(1)).state
    var histories = 0
    for (history <- events.permutations) {
      var state = started
      var reports = List.empty[Cause]
      var notifications = List.empty[Outcome]
      for (event <- history) {
        val d = step(state, event)
        reports ++= d.report
        notifications ++= d.notifyWaiters
        state = d.state
      }
      assert(notifications == List(result))
      val sent = history.indexOf(Complete(result))
      val ended = history.indexOf(End)
      val expected = result.causes.iterator.map { cause =>
        val took = history.slice(sent + 1, ended).contains(Handle(cause))
        assert(reports.count(_ eq cause) == (if (took) 0 else 1))
        cause -> (if (took) Handled else Reported)
      }.toMap
      assert(state == State.Stored(result, expected))
      assert(step(state, Start(2)).state == state)
      assert(step(state, Stop).stop.isEmpty)
      histories += 1
    }
    assert(histories == 630)
  }
}

/** Exercise the actual completion commit and the host's independent waiter.
  * The parent may exit first, but it never inherits the exchange's errors.
  */
trait ReceiptContract extends org.scalatest.freespec.AnyFreeSpecLike {
  protected final def receiptTests[F[_]](backend: StreamBackend[F]): Unit = {
    val f = backend.effect
    def await[A](a: Future[A]): A = Await.result(a, 10.seconds)
    def run[A](a: F[A]): A = await(f.toFuture(a))
    val source = Stream.Values[F, Int](Vector(1))

    final class Exchange {
      val reports = new ConcurrentLinkedQueue[Throwable]
      private val runtime = StreamRuntime.bind(backend, e => { reports.add(e); () })
      private val opened = Promise[Scope[F]]()
      private val leave = Promise[Unit]()
      private val done = f.toFuture(runtime.scoped { page =>
        opened.success(page)
        StreamControl.await(leave)(using f)
      })
      val page = await(opened.future)
      val receipt = page.newReceipt()
      val writes = new AtomicInteger
      val closing, release = Promise[Unit]()
      val failure = new Exception("write")
      val cleanup = new Exception("close")

      def launch(close: Throwable = cleanup, plan: Stream[F, Int] = source): Future[Outcome] = {
        val target = new Sink[F, Int] {
          def write(value: Int): F[Unit] = f.delayAsync { writes.incrementAndGet(); f.fail(failure) }
          def finish(): F[Unit] = f.fail(new AssertionError("finished a failed transfer"))
        }
        val sink = Resource[F, Sink[F, Int]](
          _.acquire(f.pure(target))(_ => f.unit),
          _ => f.unit,
          _ => f.delayAsync {
            closing.trySuccess(())
            f.flatMap(StreamControl.await(release)(using f))(_ => f.fail(close))
          }
        )
        f.toFuture(receipt.transfer(plan, sink))
      }

      def finish(): Unit = {
        release.trySuccess(())
        leave.trySuccess(())
        Await.ready(done, 10.seconds).value.get.failed.foreach(e => assert(e.isInstanceOf[StreamCanceled]))
        run(page.awaitReleased())
        assert(page.activeChildren == 0)
      }
    }

    "The host receipt" - {
      for {
        stopPage <- List(false, true)
        order <- List("end first", "handle primary", "read only", "same cause")
      } s"$order with page stopping=$stopPage" in {
        val x = new Exchange
        val r = x.receipt
        val same = order == "same cause"
        try {
          val firstWaiter = f.toFuture(r.outcome)
          val copy = x.launch(if (same) x.failure else x.cleanup)
          await(x.closing.future)
          if (stopPage) run(x.page.requestStop())
          if (order == "end first") r.end()
          assert(!firstWaiter.isCompleted)
          x.release.success(())
          val stored = await(firstWaiter)
          assert(await(copy) == stored)
          assert(run(r.outcome) == stored)
          assert(stored.primary.exists(c => StreamControl.error(c) eq x.failure))
          assert(stored.causes.size == (if (same) 1 else 2))
          if (order == "handle primary") {
            assert(r.handled(stored.primary.get))
            assert(!r.handled(stored.primary.get))
          }
          r.end()
          stored.causes.foreach(c => assert(!r.handled(c)))
          r.end()
        } finally x.finish()
        val expected = order match {
          case "handle primary" => List(x.cleanup)
          case "same cause" => List(x.failure)
          case _ => List(x.failure, x.cleanup)
        }
        assert(x.reports.asScala.toList.size == expected.size && x.reports.asScala.toSet == expected.toSet)
      }

      "keep one occurrence when a stopped segment closes with the writer's error" in {
        val x = new Exchange
        val input = new Input[F, Int] {
          def read(): F[Option[Int]] = f.pure(Some(1))
          def interrupt(): F[Unit] = f.unit
          def close(): F[Unit] = f.fail(x.failure)
        }
        try {
          val offer = run(x.page.offer(Resource[F, Input[F, Int]](_.acquire(f.pure(input))(_.close()), _.interrupt(), _.close())))
          val copy = x.launch(x.failure, offer.stream)
          await(x.closing.future)
          x.release.success(())
          val result = await(copy)
          assert(result.cleanupError == result.primary)
          assert(result.causes.size == 1 && x.receipt.handled(result.primary.get))
          x.receipt.end()
          assert(x.reports.isEmpty)
        } finally x.finish()
      }

      "refuse replay while running and after completion" in {
        val x = new Exchange
        try {
          val copy = x.launch()
          await(x.closing.future)
          assert(await(x.launch().failed).isInstanceOf[StreamCanceled])
          x.release.success(())
          val stored = await(copy)
          assert(await(x.launch().failed).isInstanceOf[StreamCanceled])
          assert(run(x.receipt.outcome) == stored)
          assert(x.writes.get == 1)
          stored.causes.foreach(c => assert(x.receipt.handled(c)))
          x.receipt.end()
          assert(x.reports.isEmpty)
        } finally x.finish()
      }

      for (who <- List("page", "host stop", "exchange end")) s"settle a launch refused by $who" in {
        val x = new Exchange
        try {
          val waiting = f.toFuture(x.receipt.outcome)
          who match {
            case "page" => run(x.page.requestStop())
            case "host stop" => x.receipt.requestStop()
            case _ => x.receipt.end()
          }
          // A host can fail to start the effect at all. Withdrawal then
          // settles a previously registered waiter without a worker exit.
          if (who != "page") assert(await(waiting) == Outcome(Exit.Canceled))
          assert(await(x.launch().failed).isInstanceOf[StreamCanceled])
          assert(await(waiting) == Outcome(Exit.Canceled))
          assert(run(x.receipt.outcome) == Outcome(Exit.Canceled))
          assert(x.writes.get == 0 && x.reports.isEmpty)
        } finally x.finish()
      }

      "stop the suffix after the issuer has retired without stopping the page" in {
        val x = new Exchange
        val arrived, interrupted = Promise[Unit]()
        val empty = new Input[F, Int] {
          def read(): F[Option[Int]] = f.none
          def interrupt(): F[Unit] = f.unit
          def close(): F[Unit] = f.unit
        }
        val sink = new Sink[F, Int] {
          def write(n: Int): F[Unit] = f.uncancelable(f.delayAsync {
            arrived.trySuccess(())
            StreamControl.await(interrupted)(using f)
          })
          def finish(): F[Unit] = f.fail(new AssertionError("finished a stopped transfer"))
        }
        val output = Resource[F, Sink[F, Int]](
          _.acquire(f.pure(sink))(_ => f.unit),
          _ => f.delay { interrupted.trySuccess(()); () },
          _ => f.unit
        )
        try {
          val offer = run(x.page.offer(Resource[F, Input[F, Int]](_.acquire(f.pure(empty))(_.close()), _.interrupt(), _.close())))
          val copy = f.toFuture(x.receipt.transfer(offer.stream ++ source, output))
          await(arrived.future)
          assert(x.page.activeChildren == 1)
          x.receipt.requestStop()
          await(interrupted.future)
          assert(await(copy) == Outcome(Exit.Canceled))
          assert(run(x.page.use(source)(_.pull())).contains(1))
          x.receipt.end()
          assert(x.reports.isEmpty)
        } finally {
          interrupted.trySuccess(())
          x.finish()
        }
      }
    }
  }
}
