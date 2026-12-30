package spoonbill.auth

import _root_.zio.{Exit, Fiber, Promise, Runtime, Task, ZIO}
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicInteger
import org.scalatest.flatspec.AnyFlatSpec
import scala.concurrent.Await
import scala.concurrent.duration.*
import spoonbill.core.security.Sha256Digest
import spoonbill.effect.Effect

/** The same supervisor interrupts a loader and the owner of a gate turn.
  * Neither interruption can be relied on to pass through recovery.
  */
final class ZioCoordinatorGateSpec extends AnyFlatSpec {
  private given effect: Effect[Task] = spoonbill.zio.taskEffectInstance(Runtime.default)
  private val key = Sha256Digest.ofUtf8("reader")
  private def run[A](task: Task[A]): A = Await.result(effect.toFuture(task), 5.seconds)

  private enum End { case Join, InterruptedWait, FailedWithInterruptedFinalizer }

  // Wait under the gate's mask until this fiber has a pending stop.
  private def stopped: Task[Unit] = ZIO.descriptorWith { fiber =>
    if (fiber.interrupters.isEmpty) ZIO.yieldNow *> stopped else ZIO.unit
  }

  private def interrupt(end: End)(turn: Task[Unit] => Task[Unit]): Unit = {
    val result = run {
      for {
        entered <- Promise.make[Nothing, Unit]
        loader <- (ZIO.never: Task[Unit]).interruptible.forkDaemon
        worker <- turn(entered.succeed(()) *> stopped *> (end match {
          case End.Join => loader.join
          case End.InterruptedWait => ZIO.never.interruptible
          case End.FailedWithInterruptedFinalizer => ZIO.fail(new Exception("operation")).ensuring(loader.join.orDie)
        })).forkDaemon
        _ <- entered.await
        _ <- loader.interrupt
        exit <- worker.interrupt
      } yield exit
    }
    result match {
      case Exit.Failure(cause) => assert(cause.interruptors.nonEmpty)
      case Exit.Success(_) => fail("An interrupted owner succeeded")
    }
  }

  for (end <- End.values) {
    for (kind <- List("writer", "reader", "cleanup")) {
      s"A $kind turn" should s"release the gate after $end" in {
        val gate = new BrowserCoordinatorGate[Task](2)
        interrupt(end) { work =>
          kind match {
            case "reader"  => gate.read(key)(work)
            case "cleanup" => gate.cleanup(work)
            case _         => gate(work)
          }
        }
        assert(gate.stats.runningReads == 0)
        assert(run(gate(ZIO.succeed(7))) == 7)
        assert(run(gate.read(key)(ZIO.succeed(9))) == 9)
      }
    }

    for (priorFailed <- List(false, true)) {
      "The close turn" should s"share cancellation after $end (prior turn failed=$priorFailed)" in {
        val gate = new BrowserCoordinatorGate[Task](2)
        val calls = new AtomicInteger
        def count = effect.delay { calls.incrementAndGet(); () }
        // An earlier turn must leave no result behind for the close.
        if (priorFailed) {
          val error = new IllegalStateException("earlier turn")
          assert(run(gate(ZIO.fail(error)).either) == Left(error))
        } else assert(run(gate(ZIO.succeed(7))) == 7)

        val joined = scala.concurrent.Promise[Either[Throwable, Unit]]()
        interrupt(end) { work =>
          gate.close {
            for {
              _ <- count
              started <- Promise.make[Nothing, Unit]
              waiter <- (started.succeed(()) *> gate.close(count).either.map(joined.success)).forkDaemon
              // Let the joiner start and park on the close before the owner can be interrupted.
              _ <- started.await
              _ <- waiter.status.repeatUntil(s => s.isDone || s.isInstanceOf[Fiber.Status.Suspended])
              _ <- work
            } yield ()
          }
        }
        val replay = run(gate.close(count).either)
        assert(replay.left.exists(_.isInstanceOf[CancellationException]))
        assert(Await.result(joined.future, 5.seconds) == replay)
        assert(run(gate.cleanup(count).either) == replay)
        assert(calls.get() == 1)
      }
    }
  }

  "An observed defect" should "stay a typed failure through release and close replay" in {
    val gate = new BrowserCoordinatorGate[Task](2)
    val error = new IllegalStateException("defect")
    val defect: Task[Unit] = ZIO.succeed(()).map(_ => throw error)
    assert(run(gate(defect).either) == Left(error))
    assert(run(gate.read(key)(defect).either) == Left(error))
    assert(run(gate.cleanup(defect).either) == Left(error))
    assert(run(gate.close(defect).either) == Left(error))
    assert(run(gate.close(ZIO.unit).either) == Left(error))
  }
}
