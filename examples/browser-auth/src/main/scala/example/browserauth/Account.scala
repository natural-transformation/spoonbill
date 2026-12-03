package example.browserauth

import java.util.UUID
import spoonbill.security.transaction.OperationError

/**
 * Immutable account policy shared by both hosts. Recovery-code proofs and
 * encrypted disclosures are persisted alongside the account in its transaction.
 */
private[browserauth] final case class Account(
  id: UUID,
  name: String,
  version: Long,
  enabled: Boolean,
  password: Vector[Byte],
  factor: Option[Vector[Byte]]
) {
  def principal: Principal = Principal(id, name)

  /** Pure decision; the host persists this account and recovery artifacts atomically. */
  def applySecurityChange(change: SecurityChange): Either[OperationError, Account] =
    if (!enabled) Left(OperationError.HostDenied)
    else if (version == Long.MaxValue) Left(OperationError.CapacityExceeded)
    else {
      val nextFactor = change match {
        case SecurityChange.RegenerateRecovery               => Right(factor)
        case SecurityChange.EnableFactor if factor.isEmpty   => Right(Some(Account.enrollmentFactor))
        case SecurityChange.ReplaceFactor if factor.nonEmpty => Right(Some(Account.replacementFactor))
        case SecurityChange.DisableFactor if factor.nonEmpty => Right(None)
        case _                                               => Left(OperationError.HostDenied)
      }
      nextFactor.map(value => copy(version = version + 1L, factor = value))
    }
}

private[browserauth] object Account {
  private val enrollmentFactor  = DomainPolicy.factorHash("123456")
  private val replacementFactor = DomainPolicy.factorHash("654321")
}
