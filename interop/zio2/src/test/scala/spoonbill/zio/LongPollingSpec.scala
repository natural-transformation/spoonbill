package spoonbill.zio

import _root_.zio.{Duration, Runtime, Task, Unsafe, ZIO}
import org.scalatest.flatspec.AnyFlatSpec
import scala.concurrent.ExecutionContext
import spoonbill.effect.Effect
import spoonbill.server.internal.services.{GuardedPageChecks, LongPollingSessionChecks}

/** ZIO 2 checks for cancellation and error handling in long polling and WebSocket attachment. */
class LongPollingSpec extends AnyFlatSpec {
  private given Effect[Task]     = new Zio2Effect[Any, Throwable](Runtime.default, identity, identity)
  private given ExecutionContext = ExecutionContext.global

  /** Starts an effect and returns the function that interrupts it and waits for that. */
  private def interruptible(effect: Task[Unit]): () => Unit =
    Unsafe.unsafe { implicit unsafe =>
      val fiber = Runtime.default.unsafe.fork(effect)
      // A bound, so an interruption that never returns fails the test.
      val interrupt = fiber.interrupt
        .timeoutFail(new IllegalStateException("The interruption did not return"))(Duration.fromSeconds(30))
      () => { Runtime.default.unsafe.run(interrupt).getOrThrowFiberFailure(); () }
    }

  "A long poll" should "give a joined poll the one view when the first poll is interrupted during the attach" in {
    LongPollingSessionChecks.cancelledFirstPoll[Task](interruptible)
  }

  it should "neither skip nor repeat the frame of a poll that was interrupted after its pull" in {
    LongPollingSessionChecks.cancelledAfterPull[Task](interruptible)
  }

  it should "not hang after a render that was interrupted between its record and its state" in {
    LongPollingSessionChecks.cancelledRender[Task](interruptible)
  }

  it should "finish the cleanup of a render that was interrupted while it removed an expired state" in {
    LongPollingSessionChecks.cancelledCleanup[Task](interruptible)
  }

  it should "run a WebSocket attach that was cancelled after its claim to its end" in {
    LongPollingSessionChecks.cancelledWebSocketAttach[Task](interruptible)
  }

  // Deliberately wrap errors both ways. These reloads must work even when
  // Spoonbill cannot recognize its own exceptions.
  private sealed trait AppError
  private final case class Unexpected(error: Throwable)           extends AppError
  private final case class AppErrorException(error: AppError) extends Throwable
  private type AppIO[A] = ZIO[Any, AppError, A]

  "An attach whose stored state reads as no state" should "be told to reload under an error type that wraps every error" in {
    given Effect[AppIO] = zioEffectInstance[Any, AppError](Runtime.default)(Unexpected(_))(AppErrorException(_))
    LongPollingSessionChecks.unreadableState[AppIO]
  }

  "An attach whose stored state is being deleted" should "wait for the deletion and then be told to reload" in {
    LongPollingSessionChecks.attachDuringDeletion[Task]
  }

  "A call of a storage that is cancelled while it waits for a deletion" should "leave its place to another" in {
    LongPollingSessionChecks.cancelledWait[Task](interruptible)
  }

  "A guarded page whose attach is interrupted while its guard opens" should "wait for another attach, or expire" in {
    GuardedPageChecks.cancelledOpening[Task](interruptible)
  }

  "A render that takes the id of a guarded page" should "write its state and its record also when it is cancelled" in {
    GuardedPageChecks.cancelledReplacement[Task] { effect =>
      Unsafe.unsafe { implicit unsafe =>
        val fiber = Runtime.default.unsafe.fork(effect)
        () => {
          // Send the interruption now and observe the exit after the write resumes.
          Runtime.default.unsafe.run(fiber.interruptFork).getOrThrowFiberFailure()
          Runtime.default.unsafe.runToFuture(fiber.await.map(_.isInterrupted))
        }
      }
    }
  }

  "A guarded page whose state has expired" should "be told to reload under an error type that wraps every error" in {
    given Effect[AppIO] = zioEffectInstance[Any, AppError](Runtime.default)(Unexpected(_))(AppErrorException(_))
    GuardedPageChecks.expiredPage[AppIO]
  }

  "The zioEffectInstance example" should "reload when the state disappears while the guard opens" in {
    import ErrorMappingExample.zioEffect
    GuardedPageChecks.missingLocalView[ErrorMappingExample.AppIO](reconstruct = false)
  }

  it should "reload when the guard needs to reconstruct a page without a location" in {
    import ErrorMappingExample.zioEffect
    GuardedPageChecks.missingLocalView[ErrorMappingExample.AppIO](reconstruct = true)
  }
}
