package spoonbill.server.internal.services

import java.util.concurrent.{ScheduledExecutorService, TimeUnit, TimeoutException}
import scala.concurrent.{ExecutionContext, Future, Promise}
import scala.util.control.NonFatal
import spoonbill.state.ownership.{LeaseRetirement, StateRepository}
import spoonbill.state.ownership.StorageProtocol.{Lease, Millis}

/** End a confirmed epoch on the reserved control worker after local shutdown.
  * The deadline bounds the host's wait. A submitted call can still commit.
  */
private[spoonbill] object RemoteRetirement {
  def apply(
    control: StateRepository[[A] =>> A],
    worker: ExecutionContext,
    timer: ScheduledExecutorService,
    within: Millis
  ): Option[Lease => Future[Unit]] = control match {
    case store: LeaseRetirement => Some(lease => {
      val done = Promise[Unit]()
      val start = System.nanoTime()
      val budget = TimeUnit.MILLISECONDS.toNanos(within.value)
      def expire(): Unit = {
        done.tryFailure(new TimeoutException(s"Remote lease retirement unresolved after ${within.value} ms"))
        ()
      }
      def pending: Boolean = {
        val elapsed = System.nanoTime() - start
        if (elapsed < 0 || elapsed >= budget) expire()
        !done.isCompleted
      }
      val timeout = timer.schedule(new Runnable { def run(): Unit = expire() }, within.value, TimeUnit.MILLISECONDS)
      def finish(): Unit = {
        if (pending) {
          try store.retire(lease)
          catch {
            // A lost reply can only repeat the exact, idempotent retirement.
            case error: StateRepository.CallFailure if error.invalidatesLease => throw error
            case NonFatal(_) if pending => store.retire(lease)
          }
          if (pending) done.trySuccess(())
        }
      }
      try worker.execute(() =>
        try finish()
        catch {
          case error: InterruptedException =>
            Thread.currentThread().interrupt()
            done.tryFailure(error)
          case NonFatal(error) => done.tryFailure(error)
        }
      )
      catch { case NonFatal(error) => done.tryFailure(error) }

      // Never run an application's termination callbacks on either reserved thread.
      done.future.andThen { case _ => timeout.cancel(false) }(ExecutionContext.global)
    })
    case _ => None
  }
}
