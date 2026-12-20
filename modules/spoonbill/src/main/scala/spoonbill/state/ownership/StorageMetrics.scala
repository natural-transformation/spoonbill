package spoonbill.state.ownership

import java.util.concurrent.atomic.AtomicLong
import scala.util.control.NonFatal
import StorageProtocol.{OperationId, Rejection, Result}

/** Storage observations in this JVM. Counters include retries that make
  * separate decisions. They cannot establish a particular operation's
  * outcome. Reading one number never takes a service or repository lock.
  */
final class StorageMetrics private[spoonbill] () {
  private val expired = new AtomicLong()
  private val stale = new AtomicLong()
  private val uncertain = new AtomicLong()
  private val failed = new AtomicLong()
  private val full = new AtomicLong()
  private val releasing = new AtomicLong()

  /** Confirmed sweep transitions, including expired owners moved to retention. */
  def expirations: Long = expired.get()
  /** Stale or Lost refusals, excluding cleanup that confirms the row or owner is already gone. */
  def staleOperations: Long = stale.get()
  /** Indeterminate control replies and edits entering receipt reconciliation. */
  def uncertainOutcomes: Long = uncertain.get()
  /** Renewal attempts ending without a grant and missed lease deadlines. */
  def renewalFailures: Long = failed.get()
  /** Explicit capacity refusals, including storage, queue and payload limits. */
  def capacityRefusals: Long = full.get()
  /** Gauge of outstanding owner releases until settlement or epoch shutdown. */
  def pendingReleases: Long = releasing.get()

  private[ownership] def swept(count: Int): Unit = if (count > 0) { expired.addAndGet(count); () }
  private[ownership] def renewalFailed(): Unit = { failed.incrementAndGet(); () }
  private[ownership] def capacityRefused(): Unit = { full.incrementAndGet(); () }
  private[ownership] def unresolved(): Unit = { uncertain.incrementAndGet(); () }
  private[ownership] def releasesChanged(delta: Int): Unit = { releasing.addAndGet(delta); () }

  private[ownership] def rejected(reason: Rejection): Rejection = {
    reason match {
      case Rejection.Stale | Rejection.Lost => stale.incrementAndGet()
      case Rejection.Capacity => capacityRefused()
      case _ => ()
    }
    reason
  }

  private[ownership] def admitted(answer: Either[Rejection, OperationId]): Either[Rejection, OperationId] = {
    answer match {
      case Left(reason) => rejected(reason)
      case _ => ()
    }
    answer
  }

  private[ownership] def result(reply: Result): Result = {
    reply match {
      case Result.Rejected(reason) => rejected(reason)
      case _ => ()
    }
    reply
  }

  // Only for the blocking control call, never a caller's application code.
  private[ownership] def submitted(call: => Result): Result = {
    val answer = try call catch { case NonFatal(error) => unresolved(); throw error }
    if (answer == Result.Pending || answer == Result.Unknown) unresolved()
    answer
  }
}
