package spoonbill.state.ownership

import avocet.Id
import java.util.UUID
import spoonbill.core.security.ViewKey
import spoonbill.state.{StateDeserializer, StateManager}
import StorageProtocol.*

/**
 * The transaction boundary for one storage namespace. All handles on that namespace
 * share the clock, identity allocator, receipts, capacity limits and page records.
 * A backend failure fails the effect. Contention has an explicit result.
 *
 * Admission binds an immutable command to a new store-issued id and fixes its
 * deadline. Only commit can apply the command. Losing an admission reply therefore
 * leaves at most a bounded pending receipt. After submission, use the same id to
 * commit again, resolve a lost reply or cancel a still pending operation.
 *
 * Implementations must serialize each decision with updates to the affected
 * lease and page. A successful receipt records history, never current authority.
 */
trait StateRepository[F[_]] {
  /**
   * Fixed for the namespace. Measure the local lease budget from the first
   * submission, allowing for clock drift. Replaying a receipt never extends it.
   */
  def limits: Limits

  /** Provisioned identity shared by all clients. The public remote service
    * requires it on all six clients for every namespace.
    */
  def storeId: Option[StoreId] = None

  /** An adapter whose calls outlive the waiting effect must also signal
    * invalid authority on the worker, before replying. Bind a new client
    * to this epoch so a late reply cannot invalidate its replacement.
    */
  def supervised(invalidate: Throwable => Unit): StateRepository[F] = this

  /** Validate the command and check payloadRejection before sending or
    * storing bytes. The receiver must enforce the namespace policy too.
    */
  def admit(command: Command): F[Either[Rejection, OperationId]]
  /** Apply a pending command at most once or return its recorded outcome. */
  def commit(operation: OperationId): F[Result]
  /** Cancel only a pending command. A completed command keeps its outcome. */
  def cancel(operation: OperationId): F[Result]
  /** Inspect a receipt without applying the command. Unknown proves neither outcome. */
  def resolve(operation: OperationId): F[Result]

  /** Validate ownership and revision in the same transaction as the snapshot read. */
  def read(owner: Owner, cachedRevision: Option[Long]): F[ReadResult]

  /** Hints only. Expire must check the exact candidate again at commit. */
  def expiredCandidates(limit: Int): F[List[ExpiryCandidate]]
}

/** Optional capability of the synchronous control client for graceful shutdown.
  * Atomically fence the exact store, instance and epoch against every operation.
  * Settle its unfinished renders and owners using their recorded crash policies.
  * Retention runs from the earlier of shutdown and expiry. Preserve published
  * fresh pages and historical receipts. Repeating a call after a lost reply,
  * including after a replacement registers, must be safe and idempotent.
  */
trait LeaseRetirement extends StateRepository[[A] =>> A] {
  def retire(lease: Lease): Unit
}

/** Check the exact reservation before application work and the fresh
  * page before releasing the response. A receipt records only history.
  */
trait RenderRepository extends StateRepository[[A] =>> A] {
  def renderRejection(token: RenderToken, published: Boolean): Option[Rejection]
}

/** A guard observes the eligible source before it opens. The observation
  * grants no access to state. Acquisition must still check it at commit.
  */
trait GuardedRepository extends RenderRepository {
  def observe(lease: Lease, page: PageRef): Option[GuardedSource]
}

object StateRepository {
  /** A backend can opt a failed read or admission into one retry. After
    * submission only the original operation id can be used, regardless of cause.
    */
  trait CallFailure { self: Throwable =>
    def retryableBeforeSubmission: Boolean
    /** The store can no longer vouch for the namespace or its clock. */
    def invalidatesLease: Boolean = false
  }

  /** Use only when the submitting executor proves this attempt never
    * started and cannot run later. A timeout or lost reply cannot establish
    * that. A refusal says nothing about an earlier attempt with the same id.
    */
  final class DispatchRejected(cause: Throwable)
      extends java.util.concurrent.RejectedExecutionException("State worker rejected dispatch", cause)

  final class Rejected private[StateRepository] (
    val reason: Rejection,
    @transient private[StateRepository] val source: OwnerRefusals
  ) extends RuntimeException(s"State operation rejected: $reason") {
    def this(reason: Rejection) = this(reason, null)
  }

  // An application, codec or another view can fail with the same public
  // rejection. Only the original owner can recognize its own loss. The
  // marker retains neither the view nor the store in a caller's exception.
  private[spoonbill] final class OwnerRefusals {
    def reject(reason: Rejection): Rejected = new Rejected(reason, this)
    def lost(error: Throwable): Boolean = error match {
      case refusal: Rejected => refusal.reason == Rejection.Lost && (this eq refusal.source)
      case _                 => false
    }
  }

  final class UnreadableComponentState extends IllegalStateException("Cannot read stored component state")

  private[ownership] def decode[T: StateDeserializer](nodes: Nodes, node: Id, requireRoot: Boolean): Option[T] = {
    val stored = nodes.get(node)
    val decoded = stored.flatMap(bytes => implicitly[StateDeserializer[T]].deserialize(bytes.toArray))
    // Only a missing child can use its initializer. An unreadable child
    // would otherwise restart its loader on every render it requests.
    // Bootstrap needs root absence to choose reload or denial. Once live,
    // the application must never substitute the original root for an edit.
    val required = if (node == Id.TopLevel) requireRoot else stored.isDefined
    if (required && decoded.isEmpty) throw new UnreadableComponentState
    decoded
  }

  private[ownership] def historical(nodes: Nodes, requireRoot: Boolean): StateManager.Snapshot =
    new StateManager.Snapshot {
      def apply[T: StateDeserializer](node: Id): Option[T] = decode[T](nodes, node, requireRoot)
    }
}

/** Values exchanged with a trusted storage adapter. Constructors check
  * shape and store consistency. Only the store can issue fresh identities
  * and establish current authority over a page.
  */
object StorageProtocol {
  type Nodes = Map[Id, Vector[Byte]]

  /** Fixed for the store, including the HTTP render before any guard opens. */
  enum Namespace { case Unguarded, Guarded, Projected }
  enum GuardedSource {
    case Initial
    case Recovery(revision: Long)
  }

  /** Store time is monotone, in milliseconds. Leave room for two consecutive deadlines. */
  final case class Millis(value: Long) {
    require(value > 0 && value <= Long.MaxValue / 4)
  }

  /** Renewal and release quotas are part of the total receipt bound.
    * Both can be zero in a local store, which needs no receipts for either.
    */
  final case class Limits(
    leaseFor: Millis,
    renderFor: Millis,
    commitWithin: Millis,
    retryFor: Millis,
    instances: Int,
    unclaimed: Int,
    views: Int,
    operations: Int,
    nodesPerPage: Int,
    bytesPerPage: Int,
    renewals: Int = 0,
    releases: Int = 0,
    namespace: Namespace = Namespace.Unguarded
  ) {
    require(namespace != null)
    require(List(leaseFor, renderFor, commitWithin, retryFor).forall(_ != null))
    require(List(instances, unclaimed, views, operations, nodesPerPage, bytesPerPage).forall(_ > 0))
    require((renewals == 0 && releases == 0) ||
      (renewals > 0 && releases >= 2 && renewals.toLong + releases < operations))

    def ordinary: Int = operations - renewals - releases
    def protectedReceipts: Boolean = renewals > 0
  }

  final case class InstanceId(value: UUID) {
    require(value != null)
  }

  /** Persist with the allocator high-water marks. A new empty store needs a new id. */
  final case class StoreId(value: UUID) {
    require(value != null)
  }
  final case class OperationId(store: StoreId, value: Long) {
    require(store != null && value > 0)
  }
  final case class Lease(store: StoreId, instance: InstanceId, epoch: Long) {
    require(store != null && instance != null && epoch > 0)
  }
  final case class PageRef(store: StoreId, key: ViewKey, generation: Long) {
    require(store != null && key != null && generation > 0)
  }
  /** Only the reserving epoch may publish. Cleanup can still name the
    * exact reservation after the lease or its original receipt expires.
    */
  final case class RenderToken(page: PageRef, reservation: OperationId, lease: Lease) {
    require(page != null && reservation != null && lease != null)
    require(page.store == reservation.store && page.store == lease.store)
  }
  final case class Owner(page: PageRef, lease: Lease, acquisition: Long) {
    require(page != null && lease != null && page.store == lease.store && acquisition > 0)
  }

  enum Retention {
    case Discard
    case KeepFor(duration: Millis)

    def valid: Boolean = this match {
      case Discard           => true
      case KeepFor(duration) => duration != null
    }
  }

  enum ExpiryCandidate {
    case Rendering(render: RenderToken, deadline: Long)
    case Fresh(page: PageRef, deadline: Long)
    case Owned(owner: Owner, revision: Long, deadline: Long)
    case Retained(page: PageRef, revision: Long, deadline: Long)

    def key: ViewKey = ref.key

    def ref: PageRef = this match {
      case Rendering(render, _) => render.page
      case Fresh(page, _)       => page
      case Owned(owner, _, _)   => owner.page
      case Retained(page, _, _) => page
    }

    def valid: Boolean = this match {
      case Rendering(render, deadline)        => render != null && deadline > 0
      case Fresh(page, deadline)              => page != null && deadline > 0
      case Owned(owner, revision, deadline)   => owner != null && revision > 0 && deadline > 0
      case Retained(page, revision, deadline) => page != null && revision > 0 && deadline > 0
    }
  }

  /** Component addresses identify nodes within a live view. A new component
    * tree can safely adopt only the root unless it can verify child identities.
    */
  enum RecoveryScope { case AllNodes, RootOnly }

  enum Command {
    case Register(instance: InstanceId)
    case Renew(lease: Lease)
    case Reserve(lease: Lease, key: ViewKey)
    case Publish(render: RenderToken, state: Vector[Byte], freshFor: Millis)
    case Abort(render: RenderToken)
    case Claim(lease: Lease, page: PageRef, onCrash: Retention)
    case Recover(lease: Lease, page: PageRef, onCrash: Retention, scope: RecoveryScope = RecoveryScope.AllNodes)
    case AcquireGuarded(lease: Lease, page: PageRef, source: GuardedSource, onCrash: Retention, provisional: Boolean)
    case Confirm(owner: Owner)
    case Write(owner: Owner, expectedRevision: Long, node: Id, bytes: Vector[Byte])
    case Delete(owner: Owner, expectedRevision: Long, node: Id)
    // Retire the current revision, including a write whose reply has not arrived.
    case Release(owner: Owner, retention: Retention)
    case Expire(candidate: ExpiryCandidate)

    /** After checking valid, call this before sending bytes to a remote
      * store or retaining them in a pending receipt.
      */
    def payloadRejection(limits: Limits): Option[Rejection] = this match {
      case Publish(_, bytes, _) if limits.namespace == Namespace.Projected && bytes.nonEmpty => Some(Rejection.Stale)
      case _: Write | _: Delete if limits.namespace == Namespace.Projected => Some(Rejection.Stale)
      case Publish(_, bytes, _) if bytes.size > limits.bytesPerPage        => Some(Rejection.Capacity)
      case Write(_, _, _, bytes) if bytes.size > limits.bytesPerPage       => Some(Rejection.Capacity)
      case _ => None
    }

    /** Reject malformed input before retaining it, especially a crash policy used by later sweeps. */
    def valid: Boolean = this match {
      case Register(instance)  => instance != null
      case Renew(lease)        => lease != null
      case Reserve(lease, key) => lease != null && key != null
      case Publish(render, state, freshFor) => render != null && state != null && freshFor != null
      case Abort(render)                    => render != null
      case Claim(lease, page, policy)       => lease != null && page != null && policy != null && policy.valid
      case Recover(lease, page, policy, scope) =>
        lease != null && page != null && policy != null && policy.valid && scope != null
      case AcquireGuarded(lease, page, source, policy, _) =>
        lease != null && page != null && policy != null && policy.valid && (source match {
          case GuardedSource.Initial            => true
          case GuardedSource.Recovery(revision) => revision > 0
          case null                             => false
        })
      case Confirm(owner) => owner != null
      case Write(owner, revision, node, bytes) =>
        owner != null && revision > 0 && node != null && bytes != null
      case Delete(owner, revision, node) => owner != null && revision > 0 && node != null
      case Release(owner, policy)        => owner != null && policy != null && policy.valid
      case Expire(candidate)             => candidate != null && candidate.valid
    }
  }

  enum Rejection {
    case AlreadyActive, Capacity, Lost, Conflict, Stale, Expired
    case AlreadyOwned, NotFresh, NotRetained, Missing, Cancelled
  }

  enum Result {
    case Registered(lease: Lease)
    case Renewed
    case Reserved(render: RenderToken)
    case Published(page: PageRef)
    case Claimed(owner: Owner, revision: Long)
    case Confirmed
    case Changed(revision: Long)
    case Released
    case Rejected(reason: Rejection)
    case Pending
    // No receipt. The caller cannot infer whether this operation committed.
    case Unknown
  }

  enum ReadResult {
    case Snapshot(revision: Long, nodes: Nodes)
    case Unchanged(revision: Long)
    case Lost
  }
}
