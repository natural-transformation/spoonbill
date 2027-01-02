package spoonbill.web

/** Internal marker for an intentional refusal by the owner of the response.
  * It must not be reported as a failing I/O device by the writer.
  */
private[spoonbill] trait ResponseRefused extends Throwable

/** Decisions shared by HTTP writers, mirrored in SpoonbillCore.Commitment. */
private[spoonbill] object ResponseCommitment {
  /** A 101 belongs only to a separately negotiated protocol switch. */
  def isFinal(status: Int): Boolean = status >= 200 && status <= 599

  /** An unsized HTTP/1.0 body cannot signal failure once headers are sent.
    * Only a successful EOF permits the writer to commit the staged bytes.
    */
  final case class Budget(bytes: Int, empty: Int)
  enum Staging {
    case Append(next: Budget)
    case Commit, TooLarge, TooManyEmpty
  }

  def stage(budget: Budget, size: Option[Long]): Staging = size match {
    case None => Staging.Commit
    case Some(n) if n < 0 || n > budget.bytes => Staging.TooLarge
    case Some(0L) if budget.empty == 0 => Staging.TooManyEmpty
    case Some(0L) => Staging.Append(budget.copy(empty = budget.empty - 1))
    case Some(n) => Staging.Append(budget.copy(bytes = budget.bytes - n.toInt))
  }
}
