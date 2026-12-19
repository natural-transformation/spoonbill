package spoonbill.state.ownership

import java.util.concurrent.{RejectedExecutionException, Semaphore}
import java.util.concurrent.atomic.AtomicBoolean
import scala.concurrent.ExecutionContext
import scala.util.control.NonFatal

// Cancellation can free a slot while the worker still has its Runnable.
// Bound each queue independently, including those abandoned tasks.
private[ownership] final class RemoteDispatch(lease: RemoteLease, worker: ExecutionContext, maximum: Int) {
  private val permits = new Semaphore(maximum)

  def submit(run: => Unit): Option[RejectedExecutionException] = {
    if (!permits.tryAcquire()) Some(new RejectedExecutionException("Remote storage worker queue full"))
    else {
      val queued = new AtomicBoolean(true)
      def claim(): Boolean =
        if (!queued.compareAndSet(true, false)) false
        else { permits.release(); true }
      try {
        worker.execute(() => if (claim()) run)
        None
      } catch {
        case error: RejectedExecutionException => Option.when(claim())(error)
        case error: InterruptedException =>
          Thread.currentThread().interrupt()
          lease.invalidate(error)
          None
        case NonFatal(error) =>
          lease.invalidate(error)
          None
      }
    }
  }
}
