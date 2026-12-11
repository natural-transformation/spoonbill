package spoonbill.action

import _root_.cats.effect.IO
import _root_.cats.effect.unsafe.IORuntime
import _root_.cats.effect.unsafe.implicits.global
import org.scalatest.flatspec.AnyFlatSpec
import scala.concurrent.{Await, ExecutionContext}
import scala.concurrent.duration.*
import spoonbill.cats.IO3Effect
import spoonbill.effect.Effect
import spoonbill.server.internal.services.{GuardedPageChecks, LongPollingSessionChecks}

/** The long-polling checks that need cancellation, under cats-effect. */
class LongPollingIOSpec extends AnyFlatSpec {
  private given Effect[IO]       = new IO3Effect(global)
  private given ExecutionContext = ExecutionContext.global

  /** Starts an effect and returns the function that cancels it and waits for that. */
  private def cancelable(effect: IO[Unit]): () => Unit = {
    val cancel = effect.unsafeRunCancelable()
    () => { Await.result(cancel(), 30.seconds); () }
  }

  "A long poll" should "give a joined poll the one view when the first poll is cancelled during the attach" in {
    LongPollingSessionChecks.cancelledFirstPoll[IO](cancelable)
  }

  it should "neither skip nor repeat the frame of a poll that was cancelled after its pull" in {
    LongPollingSessionChecks.cancelledAfterPull[IO](cancelable)
  }

  it should "not hang after a render that was cancelled between its record and its state" in {
    LongPollingSessionChecks.cancelledRender[IO](cancelable)
  }

  it should "finish the cleanup of a render that was cancelled while it removed an expired state" in {
    LongPollingSessionChecks.cancelledCleanup[IO](cancelable)
  }

  it should "run a WebSocket attach that was cancelled after its claim to its end" in {
    LongPollingSessionChecks.cancelledWebSocketAttach[IO](cancelable)
  }

  "An attach whose stored state reads as no state" should "be told to reload" in {
    LongPollingSessionChecks.unreadableState[IO]
  }

  "An attach whose stored state is being deleted" should "wait for the deletion and then be told to reload" in {
    LongPollingSessionChecks.attachDuringDeletion[IO]
  }

  "A call of a storage that is cancelled while it waits for a deletion" should "leave its place to another" in {
    LongPollingSessionChecks.cancelledWait[IO](cancelable)
  }

  "A guarded page whose attach is cancelled while its guard opens" should "wait for another attach, or expire" in {
    GuardedPageChecks.cancelledOpening[IO](cancelable)
  }

  "A render that takes the id of a guarded page" should "write its state and its record also when it is cancelled" in {
    // Run cancel on the calling thread until it waits for the blocked render.
    val direct = IORuntime(ExecutionContext.parasitic, ExecutionContext.global, global.scheduler, () => (), global.config)
    GuardedPageChecks.cancelledReplacement[IO] { effect =>
      val fiber = effect.start.unsafeRunSync()
      () => fiber.cancel.flatMap(_ => fiber.join).map(_.isCanceled).unsafeToFuture()(direct)
    }
  }

  "A guarded page whose state has expired" should "be told to reload" in {
    GuardedPageChecks.expiredPage[IO]
  }
}
