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

  /** Capacity of actual staging arrays. Only a filling response can
    * reserve space. Sealing gives all of its credit to the writer.
    * The listener supplies free and held from the same atomic snapshot.
    */
  enum Lease {
    case Filling(bytes: Long)
    case Writing(bytes: Long)
    case Released

    def held: Long = this match {
      case Filling(n) => n
      case Writing(n) => n
      case Released   => 0L
    }
  }

  enum Operation {
    case Reserve(bytes: Long)
    case Seal, Release
  }

  enum Decision { case Allow, Full, Closed }

  def allocate(free: Long, lease: Lease, operation: Operation): (Long, Lease, Decision) =
    (lease, operation) match {
      case (Lease.Filling(n), Operation.Reserve(bytes)) =>
        if (bytes >= 0L && bytes <= free) (free - bytes, Lease.Filling(n + bytes), Decision.Allow)
        else (free, lease, Decision.Full)
      case (Lease.Filling(n), Operation.Seal) => (free, Lease.Writing(n), Decision.Allow)
      case (_, Operation.Release)             => (free + lease.held, Lease.Released, Decision.Allow)
      case _                                  => (free, lease, Decision.Closed)
    }
}
