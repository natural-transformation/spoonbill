package storageconsumer

import spoonbill.core.security.ViewKey
import spoonbill.state.ownership.GuardedRepository
import spoonbill.state.ownership.StorageProtocol.*

/** Rebuild the identifiers a remote adapter would decode from the receiver.
  * Allocation, fencing and all transaction decisions belong to the receiver.
  */
final class ExternalStorageAdapter(receiver: GuardedRepository) extends GuardedRepository {
  override val storeId: Option[StoreId] = receiver.storeId
  val limits: Limits = receiver.limits

  private def operation(id: OperationId): OperationId = OperationId(id.store, id.value)
  private def lease(id: Lease): Lease = Lease(id.store, InstanceId(id.instance.value), id.epoch)
  private def page(id: PageRef): PageRef = PageRef(id.store, ViewKey.parse(id.key.value).get, id.generation)

  private def decode(answer: Result): Result = answer match {
    case Result.Registered(id) => Result.Registered(lease(id))
    case Result.Reserved(token) =>
      Result.Reserved(RenderToken(page(token.page), operation(token.reservation), lease(token.lease)))
    case Result.Published(id) => Result.Published(page(id))
    case Result.Claimed(owner, revision) =>
      Result.Claimed(Owner(page(owner.page), lease(owner.lease), owner.acquisition), revision)
    case other => other
  }

  def admit(command: Command): Either[Rejection, OperationId] = {
    require(command != null && command.valid)
    command.payloadRejection(limits) match {
      case Some(reason) => Left(reason)
      case None => receiver.admit(command).map(operation)
    }
  }

  def commit(id: OperationId): Result = decode(receiver.commit(id))
  def cancel(id: OperationId): Result = decode(receiver.cancel(id))
  def resolve(id: OperationId): Result = decode(receiver.resolve(id))
  def read(owner: Owner, cachedRevision: Option[Long]): ReadResult = receiver.read(owner, cachedRevision)
  def expiredCandidates(limit: Int): List[ExpiryCandidate] = receiver.expiredCandidates(limit)
  def renderRejection(token: RenderToken, published: Boolean): Option[Rejection] =
    receiver.renderRejection(token, published)
  def observe(lease: Lease, page: PageRef): Option[GuardedSource] = receiver.observe(lease, page)
}
