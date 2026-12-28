package spoonbill.effect

import java.util.ArrayDeque
import scala.concurrent.{ExecutionContext, Future}
import scala.util.control.NonFatal

/**
 * One sequential consumption owns one dispatcher. The next ready pull waits
 * for the current turn to return. A different loop (such as a renderer fed
 * by this one) can still make progress on the same thread.
 */
private[effect] final class StreamLoop extends ExecutionContext {
  import StreamRoutingMachine.{Dispatch, advanceDispatch, claimDispatch, dispatchClaimable, dispatchContinues}

  // The FIFO and its owner change under one lock. Unlike a routed stream,
  // this loop has no lanes to pause during cleanup.
  private val waiting  = new ArrayDeque[Runnable]()
  private var dispatch = Dispatch.Idle

  def again[F[_], A, B](item: F[A])(next: => F[B])(using F: Effect[F]): F[B] =
    if (item.isInstanceOf[Future[?]]) F.fork(next)(this)
    else next

  def execute(turn: Runnable): Unit = {
    java.util.Objects.requireNonNull(turn)
    val start = waiting.synchronized {
      val claim = dispatchClaimable(dispatch)
      dispatch = claimDispatch(dispatch, waiting.size() + 1)
      if (!claim) waiting.addLast(turn)
      claim
    }
    if (start) drain(turn)
  }

  private def drain(first: Runnable): Unit = {
    var turn = first
    try {
      while (turn != null) {
        try turn.run()
        catch { case NonFatal(error) => reportFailure(error) }
        turn = waiting.synchronized {
          dispatch = advanceDispatch(dispatch, waiting.size())
          if (dispatchContinues(dispatch)) waiting.removeFirst() else null
        }
      }
    } catch {
      // A fatal failure escapes its loop. Drop its outstanding references
      // and relinquish ownership without touching any other dispatcher.
      case error: Throwable =>
        waiting.synchronized {
          waiting.clear()
          dispatch = advanceDispatch(dispatch, 0)
        }
        throw error
    }
  }

  def reportFailure(cause: Throwable): Unit = ExecutionContext.defaultReporter(cause)
}
