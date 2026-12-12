package spoonbill.state.ownership

import avocet.Id
import spoonbill.core.security.{StorageFence, ViewKey}
import StorageProtocol.*
import StorageProtocol.Command.*
import StorageProtocol.Result.*

/**
 * Reference semantics of one store. Each call observes a single atomic state,
 * including its time. An interpreter samples the store clock inside the same
 * transaction as the decision. No caller-supplied time or cached lease can
 * authorize a change.
 */
private[ownership] object StorageMachine {
  sealed trait Row
  final case class Rendering(render: RenderToken, deadline: Long) extends Row
  final case class Fresh(page: PageRef, deadline: Long, state: Vector[Byte]) extends Row
  final case class Owned(owner: Owner, revision: Long, nodes: Nodes, onCrash: Retention) extends Row
  final case class Retained(page: PageRef, revision: Long, nodes: Nodes, deadline: Long) extends Row

  // Keep the command only while it can commit. A receipt never needs a copy of the snapshot.
  final case class Submitted(command: Command, recoveryRevision: Option[Long])
  final case class Receipt(deadline: Long, forgetAt: Long, outcome: Either[Submitted, Result]) {
    def finish(result: Result): Receipt = copy(outcome = Right(result))
  }

  final case class State(
    store: StoreId,
    limits: Limits,
    now: Long = 0L,
    lastOperation: Long = 0L,
    lastGeneration: Long = 0L,
    receipts: Map[OperationId, Receipt] = Map.empty,
    epochs: Map[Lease, Long] = Map.empty,
    pages: Map[ViewKey, Row] = Map.empty
  ) {
    require(store != null && limits != null)

    /** Advancing the store clock makes old leases unusable even before the next sweep. */
    def at(millis: Long): State = {
      require(millis >= now && millis <= Long.MaxValue / 2)
      if (millis == now) this
      else {
        val remaining = receipts.collect {
          case (id, receipt) if millis < receipt.forgetAt =>
            val timedOut = millis >= receipt.deadline && receipt.outcome.isLeft
            id -> (if (timedOut) receipt.finish(Rejected(Rejection.Expired)) else receipt)
        }
        copy(now = millis, receipts = remaining)
      }
    }

    def admit(command: Command): (State, Either[Rejection, OperationId]) = {
      require(command != null && command.valid)
      val size = command match {
        case Publish(_, bytes, _)  => bytes.size
        case Write(_, _, _, bytes) => bytes.size
        case _                     => 0
      }
      if (size > limits.bytesPerPage || receipts.size >= limits.operations || lastOperation == Long.MaxValue)
        (this, Left(Rejection.Capacity))
      else {
        val id       = OperationId(store, lastOperation + 1)
        val deadline = now + limits.commitWithin.value
        // A recovery delayed across a second retention of this generation must
        // not claim that later snapshot, even under the same instance lease.
        val expected = command match {
          case Recover(_, page, _) => pages.get(page.key).collect { case Retained(`page`, rev, _, _) => rev }
          case _                   => None
        }
        val ticket = Receipt(deadline, deadline + limits.retryFor.value, Left(Submitted(command, expected)))
        (copy(lastOperation = id.value, receipts = receipts.updated(id, ticket)), Right(id))
      }
    }

    def resolve(id: OperationId): Result =
      receipts.get(id).fold[Result](Unknown)(_.outcome.getOrElse(Pending))

    def commit(id: OperationId): (State, Result) = settle(id, cancel = false)
    def cancel(id: OperationId): (State, Result) = settle(id, cancel = true)

    private def settle(id: OperationId, cancel: Boolean): (State, Result) = receipts.get(id) match {
      case Some(receipt @ Receipt(_, _, Left(submitted))) =>
        val (next, result) =
          if (cancel) reject(Rejection.Cancelled)
          else execute(id, submitted)
        (next.copy(receipts = receipts.updated(id, receipt.finish(result))), result)
      case _ => (this, resolve(id))
    }

    private def live(lease: Lease): Boolean = epochs.get(lease).exists(now < _)

    private def current(owner: Owner): Option[Owned] =
      pages.get(owner.page.key).collect { case row: Owned if row.owner == owner && live(owner.lease) => row }

    def read(owner: Owner, cachedRevision: Option[Long]): ReadResult = current(owner) match {
      case None => ReadResult.Lost
      case Some(row) if cachedRevision.contains(row.revision) => ReadResult.Unchanged(row.revision)
      case Some(row) => ReadResult.Snapshot(row.revision, row.nodes)
    }

    private def reject(reason: Rejection): (State, Result) = (this, Rejected(reason))

    private def put(key: ViewKey, row: Row, result: Result): (State, Result) =
      (copy(pages = pages.updated(key, row)), result)

    private def remove(key: ViewKey): (State, Result) = (copy(pages = pages - key), Released)

    private def execute(id: OperationId, submitted: Submitted): (State, Result) = submitted.command match {
      case Register(instance) => register(instance, id)
      case Renew(lease) =>
        if (!live(lease)) reject(Rejection.Lost)
        else (copy(epochs = epochs.updated(lease, now + limits.leaseFor.value)), Renewed)

      case Reserve(key) =>
        if (pages.contains(key)) reject(Rejection.Conflict)
        else if (lastGeneration == Long.MaxValue || unclaimed >= limits.unclaimed) reject(Rejection.Capacity)
        else {
          val page   = PageRef(store, key, lastGeneration + 1)
          val render = RenderToken(page, id)
          val row    = Rendering(render, now + limits.renderFor.value)
          (copy(lastGeneration = page.generation, pages = pages.updated(key, row)), Reserved(render))
        }

      case Publish(render, state, freshFor) =>
        val page = render.page
        pages.get(page.key) match {
          case Some(Rendering(`render`, deadline)) if now < deadline =>
            put(page.key, Fresh(page, now + freshFor.value, state), Published(page))
          case Some(Rendering(`render`, _)) => reject(Rejection.Expired)
          case _                          => reject(Rejection.Stale)
        }

      case Abort(render) =>
        pages.get(render.page.key) match {
          case Some(Rendering(`render`, _)) => remove(render.page.key)
          case _                          => reject(Rejection.Stale)
        }

      case Claim(lease, page, onCrash) =>
        acquire(id, lease, page, onCrash, recover = false, None)
      case Recover(lease, page, onCrash) =>
        acquire(id, lease, page, onCrash, recover = true, submitted.recoveryRevision)
      case Write(owner, revision, node, bytes) =>
        mutate(owner, revision)(_.updated(node, bytes))
      case Delete(owner, revision, node) =>
        mutate(owner, revision)(_ - node)
      case Release(owner, retention) =>
        current(owner) match {
          case None      => reject(Rejection.Lost)
          case Some(row) => retire(row, retention, now)
        }
      case Expire(candidate) => expire(candidate)
    }

    private def register(instance: InstanceId, id: OperationId): (State, Result) = {
      val active = epochs.filter { case (_, deadline) => now < deadline }
      if (active.keysIterator.exists(_.instance == instance)) reject(Rejection.AlreadyActive)
      else if (active.size >= limits.instances) reject(Rejection.Capacity)
      else {
        // Preserve the actual crash deadline for each unswept owner. A new
        // registration for the same instance must not overwrite that evidence.
        val referenced = pages.valuesIterator.collect { case row: Owned => row.owner.lease }.toSet
        val kept       = epochs.filter { case (lease, _) => active.contains(lease) || referenced.contains(lease) }
        val lease      = Lease(store, instance, id.value)
        (copy(epochs = kept.updated(lease, now + limits.leaseFor.value)), Registered(lease))
      }
    }

    private def unclaimed: Int = pages.valuesIterator.count {
      case _: Rendering | _: Fresh => true
      case _                       => false
    }

    private def acquire(
      id: OperationId,
      lease: Lease,
      page: PageRef,
      onCrash: Retention,
      recover: Boolean,
      expected: Option[Long]
    ): (State, Result) = {
      def own(nodes: Nodes, revision: Long): (State, Result) = {
        val owner = Owner(page, lease, id.value)
        put(page.key, Owned(owner, revision, nodes, onCrash), Claimed(owner, revision))
      }

      if (!live(lease)) reject(Rejection.Lost)
      else pages.get(page.key) match {
        case None => reject(Rejection.Missing)
        case Some(Fresh(current, deadline, state)) =>
          if (current.store != page.store) reject(Rejection.Stale)
          else if (!StorageFence.canClaim(current.generation, page.generation, now, deadline))
            reject(if (current.generation != page.generation) Rejection.Stale else Rejection.Expired)
          else if (recover) reject(Rejection.NotRetained)
          else if (pages.size - unclaimed >= limits.views) reject(Rejection.Capacity)
          else own(Map(Id.TopLevel -> state), 1L)
        case Some(Retained(`page`, revision, nodes, deadline)) =>
          if (!recover) reject(Rejection.NotFresh)
          else if (now >= deadline) reject(Rejection.Expired)
          else if (!expected.contains(revision)) reject(Rejection.Stale)
          else if (revision == Long.MaxValue) reject(Rejection.Capacity)
          else own(nodes, revision + 1)
        case Some(row: Owned) if row.owner.page == page => reject(Rejection.AlreadyOwned)
        case Some(Rendering(render, _)) if render.page == page => reject(Rejection.NotFresh)
        case _ => reject(Rejection.Stale)
      }
    }

    private def mutate(owner: Owner, revision: Long)(change: Nodes => Nodes): (State, Result) = current(owner) match {
      case None => reject(Rejection.Lost)
      case Some(row) if row.revision != revision => reject(Rejection.Stale)
      case Some(row) =>
        val nodes = change(row.nodes)
        if (revision == Long.MaxValue || nodes.size > limits.nodesPerPage ||
            nodes.valuesIterator.map(_.size.toLong).sum > limits.bytesPerPage) reject(Rejection.Capacity)
        else put(owner.page.key, row.copy(revision = revision + 1, nodes = nodes), Changed(revision + 1))
    }

    private def retire(row: Owned, retention: Retention, ended: Long): (State, Result) = {
      val page = row.owner.page
      retention match {
        case Retention.KeepFor(duration) if now < ended + duration.value =>
          put(page.key, Retained(page, row.revision, row.nodes, ended + duration.value), Released)
        case _ => remove(page.key)
      }
    }

    private def candidate(row: Row): Option[ExpiryCandidate] = row match {
      case Rendering(render, deadline) if now >= deadline => Some(ExpiryCandidate.Rendering(render, deadline))
      case Fresh(page, deadline, _) if now >= deadline    => Some(ExpiryCandidate.Fresh(page, deadline))
      case Retained(page, revision, _, deadline) if now >= deadline =>
        Some(ExpiryCandidate.Retained(page, revision, deadline))
      case Owned(owner, revision, _, _) =>
        epochs.get(owner.lease).filter(now >= _).map(ExpiryCandidate.Owned(owner, revision, _))
      case _ => None
    }

    def expiredCandidates(limit: Int): List[ExpiryCandidate] = {
      require(limit > 0)
      pages.valuesIterator.flatMap(candidate).take(limit).toList
    }

    private def expire(hint: ExpiryCandidate): (State, Result) =
      (pages.get(hint.key), hint) match {
        case (Some(Fresh(current, until, _)), ExpiryCandidate.Fresh(page, deadline))
            if current.store == page.store && until == deadline &&
              StorageFence.canExpire(current.generation, page.generation, now, until) =>
          remove(hint.key)
        case (Some(row: Owned), ExpiryCandidate.Owned(_, _, deadline)) if candidate(row).contains(hint) =>
          retire(row, row.onCrash, deadline)
        case (Some(row: Rendering), _) if candidate(row).contains(hint) => remove(hint.key)
        case (Some(row: Retained), _) if candidate(row).contains(hint)  => remove(hint.key)
        case _ => reject(Rejection.Stale)
      }
  }
}
