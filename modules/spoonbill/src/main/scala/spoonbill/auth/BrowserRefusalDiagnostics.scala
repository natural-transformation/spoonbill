package spoonbill.auth

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import scala.util.control.NonFatal
import spoonbill.effect.Reporter
import spoonbill.security.transaction.{OperationError, TransactionFailure}

/**
 * Counters are local to one coordinator, keyed only by the calling operation
 * and a closed provider failure code. Reporting at powers of two bounds the
 * volume even when many concurrent requests receive the same refusal.
 */
private[auth] final class BrowserRefusalDiagnostics(reporter: Reporter) {
  private val counts = new ConcurrentHashMap[(String, String), AtomicLong]()

  def record(operation: String, failure: BrowserFailure): Unit =
    try {
      val reason = failure match {
        case BrowserFailure.Settlement(TransactionFailure.Rejected(error)) =>
          s"Settlement.Rejected.${error.productPrefix}"
        case BrowserFailure.Settlement(result) => s"Settlement.${result.productPrefix}"
        case other => other.productPrefix
      }
      val count = counts.computeIfAbsent((operation, reason), _ => new AtomicLong()).incrementAndGet()
      if (count > 0 && (count & (count - 1)) == 0) {
        val message = s"Browser provider refusal operation=$operation reason=$reason count=$count"
        failure match {
          case BrowserFailure.StorageFailure |
              BrowserFailure.Settlement(TransactionFailure.StorageFailure | TransactionFailure.CommitUnknown |
                TransactionFailure.Rejected(OperationError.StorageFailure)) => reporter.error(message)
          case _ => reporter.warning(message)
        }
      }
    } catch {
      // Diagnosis is best effort. A failing host reporter cannot change the
      // refusal returned to the browser or interrupt release of an acquired view.
      case NonFatal(_) => ()
    }
}
