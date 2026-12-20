package spoonbill.state.ownership

import avocet.Id
import scala.annotation.tailrec
import scala.collection.immutable.TreeMap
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
  final case class Owned(
    owner: Owner, revision: Long, nodes: Nodes, onCrash: Retention, byteCount: Int, provisional: Boolean
  ) extends Row
  final case class Retained(page: PageRef, revision: Long, nodes: Nodes, deadline: Long) extends Row

  // Keep the command only while it can commit. A receipt never needs a copy of the snapshot.
  final case class Submitted(command: Command, recoveryRevision: Option[Long])
  enum Pool { case Ordinary, Renewal, Release }
  final case class Receipt(pool: Pool, deadline: Long, forgetAt: Long, outcome: Either[Submitted, Result]) {
    def finish(result: Result): Receipt = copy(outcome = Right(result))
  }

  // Charge settled and cancelled commands until their receipt is forgotten.
  final case class Usage(renewals: Int = 0, releases: Int = 0) {
    def change(pool: Pool, delta: Int): Usage = pool match {
      case Pool.Ordinary => this
      case Pool.Renewal  => copy(renewals = renewals + delta)
      case Pool.Release  => copy(releases = releases + delta)
    }
  }

  /**
   * One deadline per unowned page and one per lease with owners. At equal
   * deadlines, positive generations and negated positive epochs are disjoint.
   * Renewing one lease moves a single entry regardless of its view count.
   */
  final case class Index(
    unclaimed: Int = 0,
    ownedCount: Int = 0,
    owners: Map[Lease, Set[ViewKey]] = Map.empty,
    deadlines: TreeMap[(Long, Long), Either[ViewKey, Lease]] = TreeMap.empty
  ) {
    def update(row: Row, epochs: Map[Lease, Long], adding: Boolean): Index = {
      def page(ref: PageRef, deadline: Long, countsUnclaimed: Boolean): Index = {
        val slot  = (deadline, ref.generation)
        val delta = if (!countsUnclaimed) 0 else if (adding) 1 else -1
        copy(
          unclaimed = unclaimed + delta,
          deadlines = if (adding) deadlines.updated(slot, Left(ref.key)) else deadlines - slot
        )
      }
      row match {
        case Rendering(render, deadline)  => page(render.page, deadline, countsUnclaimed = true)
        case Fresh(ref, deadline, _)      => page(ref, deadline, countsUnclaimed = true)
        case Retained(ref, _, _, deadline) => page(ref, deadline, countsUnclaimed = false)
        case owned: Owned =>
          val lease = owned.owner.lease
          val slot  = (epochs(lease), -lease.epoch)
          val key   = owned.owner.page.key
          val prior = owners.getOrElse(lease, Set.empty)
          val keys  = if (adding) prior + key else prior - key
          val count = ownedCount + (if (adding) 1 else -1)
          if (keys.isEmpty) copy(ownedCount = count, owners = owners - lease, deadlines = deadlines - slot)
          else copy(
            ownedCount = count,
            owners = owners.updated(lease, keys),
            deadlines = if (prior.isEmpty) deadlines.updated(slot, Right(lease)) else deadlines
          )
      }
    }

    def renew(lease: Lease, before: Long, after: Long): Index =
      if (before == after || !owners.contains(lease)) this
      else copy(deadlines = (deadlines - ((before, -lease.epoch))).updated((after, -lease.epoch), Right(lease)))

    def due(now: Long): Iterator[ViewKey] =
      deadlines.iterator.takeWhile(_._1._1 <= now).flatMap {
        case (_, Left(key))    => Iterator.single(key)
        case (_, Right(lease)) => owners(lease).iterator
      }
  }

  final case class State(
    store: StoreId,
    limits: Limits,
    now: Long = 0L,
    lastOperation: Long = 0L,
    lastGeneration: Long = 0L,
    receipts: Map[OperationId, Receipt] = Map.empty,
    usage: Usage = Usage(),
    epochs: Map[Lease, Long] = Map.empty,
    pages: Map[ViewKey, Row] = Map.empty,
    index: Index = Index(),
    deadlineCheckedThrough: Long = 0L
  ) {
    require(store != null && limits != null)

    /** Advancing the store clock makes old leases unusable even before the next sweep. */
    def at(millis: Long): State = {
      require(millis >= now && millis <= Long.MaxValue / 2)
      if (millis == now) this
      else {
        // All operations share the same two windows and ids are consecutive.
        // Each deadline crosses its cursor once. Replaying a receipt never
        // changes its place. Check the bound before adding one at Long.MaxValue.
        type Receipts = Map[OperationId, Receipt]
        @tailrec def forget(through: Long, entries: Receipts, used: Usage): (Receipts, Usage) =
          if (through == lastOperation) entries -> used
          else {
            val id = OperationId(store, through + 1)
            val receipt = entries(id)
            if (millis < receipt.forgetAt) entries -> used
            else forget(id.value, entries - id, used.change(receipt.pool, -1))
          }
        val (remaining, used) = forget(lastOperation - receipts.size, receipts, usage)
        @tailrec def timeout(through: Long, entries: Receipts): State =
          if (through == lastOperation) copy(now = millis, receipts = entries, usage = used, deadlineCheckedThrough = through)
          else {
            val id      = OperationId(store, through + 1)
            val receipt = entries(id)
            if (millis < receipt.deadline) copy(now = millis, receipts = entries, usage = used, deadlineCheckedThrough = through)
            else if (receipt.outcome.isRight) timeout(id.value, entries)
            else timeout(id.value, entries.updated(id, receipt.finish(Rejected(Rejection.Expired))))
          }
        timeout(math.max(deadlineCheckedThrough, lastOperation - remaining.size), remaining)
      }
    }

    private def canAdmit(pool: Pool): Boolean = lastOperation < Long.MaxValue && (pool match {
      case Pool.Ordinary => receipts.size - usage.renewals - usage.releases < limits.ordinary
      case Pool.Renewal  => usage.renewals < limits.renewals
      case Pool.Release  => usage.releases < limits.releases
    })

    // Churn must not spend the last release slots of existing owners.
    // Leave room for admission and one lost admission reply per owner.
    private def canOwn: Boolean =
      !limits.protectedReceipts || usage.releases + 2L * (index.ownedCount + 1L) <= limits.releases

    def admit(command: Command): (State, Either[Rejection, OperationId]) = {
      require(command != null && command.valid)
      val pool = command match {
        case _: Renew if limits.protectedReceipts   => Pool.Renewal
        case _: Release if limits.protectedReceipts => Pool.Release
        case _ => Pool.Ordinary
      }
      command.payloadRejection(limits) match {
        case Some(reason) => (this, Left(reason))
        case None if !canAdmit(pool) => (this, Left(Rejection.Capacity))
        case None =>
          val id       = OperationId(store, lastOperation + 1)
          val deadline = now + limits.commitWithin.value
          // A recovery delayed across a second retention of this generation must
          // not claim that later snapshot, even under the same instance lease.
          val expected = command match {
            case Recover(_, page, _, _) => pages.get(page.key).collect { case Retained(`page`, rev, _, _) => rev }
            case _                      => None
          }
          val ticket = Receipt(pool, deadline, deadline + limits.retryFor.value, Left(Submitted(command, expected)))
          (copy(lastOperation = id.value, receipts = receipts.updated(id, ticket), usage = usage.change(pool, 1)), Right(id))
      }
    }

    def resolve(id: OperationId): Result =
      receipts.get(id).fold[Result](Unknown)(_.outcome.getOrElse(Pending))

    def commit(id: OperationId): (State, Result) = settle(id, cancel = false)
    def cancel(id: OperationId): (State, Result) = settle(id, cancel = true)

    private def settle(id: OperationId, cancel: Boolean): (State, Result) = receipts.get(id) match {
      case Some(receipt @ Receipt(_, _, _, Left(submitted))) =>
        val (next, result) =
          if (cancel) reject(Rejection.Cancelled)
          else execute(id, submitted)
        (next.copy(receipts = receipts.updated(id, receipt.finish(result))), result)
      case _ => (this, resolve(id))
    }

    def live(lease: Lease): Boolean = epochs.get(lease).exists(now < _)

    /** Inspect only the page identity and eligibility before opening a guard. */
    def observe(lease: Lease, page: PageRef): Option[GuardedSource] =
      if (limits.namespace == Namespace.Unguarded || lease == null || page == null) None
      else guardedSource(lease, page)

    def guardedSource(lease: Lease, page: PageRef): Option[GuardedSource] =
      if (!live(lease) || !canAdmit(Pool.Ordinary) || !canOwn) None
      else sourceAt(page).filter {
        case GuardedSource.Initial            => pages.size - index.unclaimed < limits.views
        case GuardedSource.Recovery(revision) => revision < Long.MaxValue
      }

    // At commit the command already owns a receipt. Recheck the observed
    // source independently of the current admission capacity.
    private def sourceAt(page: PageRef): Option[GuardedSource] =
      pages.get(page.key).collect {
        case Fresh(`page`, deadline, _) if now < deadline => GuardedSource.Initial
        case Retained(`page`, revision, _, deadline) if now < deadline => GuardedSource.Recovery(revision)
      }

    private def current(owner: Owner): Option[Owned] =
      pages.get(owner.page.key).collect { case row: Owned if row.owner == owner && live(owner.lease) => row }

    def read(owner: Owner, cachedRevision: Option[Long]): ReadResult = current(owner) match {
      case None => ReadResult.Lost
      case Some(row) if cachedRevision.contains(row.revision) => ReadResult.Unchanged(row.revision)
      case Some(row) => ReadResult.Snapshot(row.revision, row.nodes)
    }

    private def reject(reason: Rejection): (State, Result) = (this, Rejected(reason))

    private def without(key: ViewKey): Index =
      pages.get(key).fold(index)(old => index.update(old, epochs, adding = false))

    private def put(key: ViewKey, row: Row, result: Result): (State, Result) =
      (copy(pages = pages.updated(key, row), index = without(key).update(row, epochs, adding = true)), result)

    private def remove(key: ViewKey): (State, Result) =
      (copy(pages = pages - key, index = without(key)), Released)

    private def execute(id: OperationId, submitted: Submitted): (State, Result) = submitted.command match {
      case Register(instance) => register(instance, id)
      case Renew(lease)       => renew(lease)

      case Reserve(lease, key) =>
        if (!live(lease)) reject(Rejection.Lost)
        else if (pages.contains(key)) reject(Rejection.Conflict)
        else if (lastGeneration == Long.MaxValue || index.unclaimed >= limits.unclaimed) reject(Rejection.Capacity)
        else {
          val page   = PageRef(store, key, lastGeneration + 1)
          val render = RenderToken(page, id, lease)
          val row    = Rendering(render, now + limits.renderFor.value)
          copy(lastGeneration = page.generation).put(key, row, Reserved(render))
        }

      case Publish(render, state, freshFor) => publish(render, state, freshFor)
      case Abort(render)                    => abort(render)

      case _: Claim | _: Recover if limits.namespace != Namespace.Unguarded => reject(Rejection.Stale)
      case Claim(lease, page, onCrash) =>
        acquire(id, lease, page, onCrash, None, None)
      case Recover(lease, page, onCrash, scope) =>
        acquire(id, lease, page, onCrash, Some(scope), submitted.recoveryRevision)
      case AcquireGuarded(lease, page, source, onCrash, provisional) =>
        if (limits.namespace == Namespace.Unguarded || (limits.namespace == Namespace.Projected && !provisional))
          reject(Rejection.Stale)
        else if (!live(lease)) reject(Rejection.Lost)
        else if (!sourceAt(page).contains(source)) reject(Rejection.Stale)
        else source match {
          case GuardedSource.Initial =>
            acquire(id, lease, page, onCrash, None, None, provisional)
          case GuardedSource.Recovery(revision) =>
            acquire(id, lease, page, onCrash, Some(RecoveryScope.RootOnly), Some(revision), provisional)
        }
      case Confirm(owner) =>
        if (limits.namespace == Namespace.Unguarded) reject(Rejection.Stale)
        else current(owner) match {
          case None => reject(Rejection.Lost)
          case Some(row) if !row.provisional => reject(Rejection.Stale)
          case Some(row) =>
            (copy(pages = pages.updated(owner.page.key, row.copy(provisional = false))), Confirmed)
        }
      case Write(owner, revision, node, bytes) =>
        mutate(owner, Some(revision), node, Some(bytes))
      case Delete(owner, revision, node) =>
        mutate(owner, Some(revision), node, None)
      case Release(owner, retention) => release(owner, retention)
      case Expire(candidate) => expire(candidate)
    }

    def renderRejection(render: RenderToken, published: Boolean = false): Option[Rejection] =
      if (!live(render.lease)) Some(Rejection.Lost)
      else pages.get(render.page.key) match {
        case Some(Rendering(`render`, deadline)) if !published => Option.when(now >= deadline)(Rejection.Expired)
        case Some(Fresh(page, deadline, _)) if published && page == render.page =>
          Option.when(now >= deadline)(Rejection.Expired)
        case _ => Some(Rejection.Stale)
      }

    def publish(render: RenderToken, state: Vector[Byte], freshFor: Millis): (State, Result) =
      renderRejection(render) match {
        case Some(reason) => reject(reason)
        case None if limits.namespace == Namespace.Projected && state.nonEmpty => reject(Rejection.Stale)
        case None if state.size > limits.bytesPerPage => reject(Rejection.Capacity)
        case None =>
          val page = render.page
          put(page.key, Fresh(page, now + freshFor.value, state), Published(page))
      }

    def abort(render: RenderToken): (State, Result) =
      pages.get(render.page.key) match {
        case Some(Rendering(`render`, _)) => remove(render.page.key)
        case _                          => reject(Rejection.Stale)
      }

    // The local supervisor can renew and retire in a single transaction.
    // Neither operation allocates an identity or needs a free receipt slot.
    def renew(lease: Lease): (State, Result) =
      if (!live(lease)) reject(Rejection.Lost)
      else {
        val deadline = now + limits.leaseFor.value
        (copy(epochs = epochs.updated(lease, deadline), index = index.renew(lease, epochs(lease), deadline)), Renewed)
      }

    // The local service uses a private store with ordinary claims. Its
    // direct confirmation must never change a provisioned guard policy.
    def confirmReconstruction(owner: Owner, retention: Retention): (State, Boolean) =
      current(owner) match {
        case Some(row) if limits.namespace == Namespace.Unguarded =>
          (copy(pages = pages.updated(owner.page.key, row.copy(onCrash = retention))), true)
        case _ => (this, false)
      }

    def release(owner: Owner, retention: Retention): (State, Result) =
      current(owner) match {
        case None      => reject(Rejection.Lost)
        case Some(row) => retire(row, retention, now)
      }

    /**
     * End this local epoch and settle its remaining owners before dropping
     * the expiry evidence. A late stop must not extend crash retention or
     * affect the replacement epoch of a stable instance.
     */
    def stop(lease: Lease): State = epochs.get(lease) match {
      case None => this
      case Some(deadline) =>
        val ended = math.min(now, deadline)
        val after = index.owners.getOrElse(lease, Set.empty).foldLeft(this) { (state, key) =>
          state.pages(key) match {
            case row: Owned if row.owner.lease == lease => state.retire(row, row.onCrash, ended)._1
            case _ => state
          }
        }
        after.copy(epochs = after.epochs - lease)
    }

    private def register(instance: InstanceId, id: OperationId): (State, Result) = {
      val active = epochs.filter { case (_, deadline) => now < deadline }
      if (active.keysIterator.exists(_.instance == instance)) reject(Rejection.AlreadyActive)
      else if (active.size >= limits.instances) reject(Rejection.Capacity)
      else {
        // Preserve the actual crash deadline for each unswept owner. A new
        // registration for the same instance must not overwrite that evidence.
        val kept  = epochs.filter { case (lease, _) => active.contains(lease) || index.owners.contains(lease) }
        val lease = Lease(store, instance, id.value)
        (copy(epochs = kept.updated(lease, now + limits.leaseFor.value)), Registered(lease))
      }
    }

    private def acquire(
      id: OperationId,
      lease: Lease,
      page: PageRef,
      onCrash: Retention,
      recovery: Option[RecoveryScope],
      expected: Option[Long],
      provisional: Boolean = false
    ): (State, Result) = {
      def own(nodes: Nodes, revision: Long): (State, Result) = {
        val owner = Owner(page, lease, id.value)
        val size  = nodes.valuesIterator.map(_.size).sum
        put(page.key, Owned(owner, revision, nodes, onCrash, size, provisional), Claimed(owner, revision))
      }

      if (!live(lease)) reject(Rejection.Lost)
      else pages.get(page.key) match {
        case None => reject(Rejection.Missing)
        case Some(Fresh(current, deadline, state)) =>
          if (current.store != page.store) reject(Rejection.Stale)
          else if (!StorageFence.canClaim(current.generation, page.generation, now, deadline))
            reject(if (current.generation != page.generation) Rejection.Stale else Rejection.Expired)
          else if (recovery.isDefined) reject(Rejection.NotRetained)
          else if (pages.size - index.unclaimed >= limits.views || !canOwn) reject(Rejection.Capacity)
          else own(Map(Id.TopLevel -> state), 1L)
        case Some(Retained(`page`, revision, nodes, deadline)) =>
          recovery match {
            case None => reject(Rejection.NotFresh)
            case Some(_) if now >= deadline => reject(Rejection.Expired)
            case Some(_) if !expected.contains(revision) => reject(Rejection.Stale)
            case Some(_) if revision == Long.MaxValue || !canOwn => reject(Rejection.Capacity)
            case Some(scope) =>
              // Select nodes in the commit that changes owner and revision.
              // A stale request or replay must never clear new edits.
              val baseline: Nodes = scope match {
                case RecoveryScope.AllNodes => nodes
                case RecoveryScope.RootOnly => nodes.get(Id.TopLevel).map(value => Map(Id.TopLevel -> value)).getOrElse(Map.empty)
              }
              own(baseline, revision + 1)
          }
        case Some(row: Owned) if row.owner.page == page => reject(Rejection.AlreadyOwned)
        case Some(Rendering(render, _)) if render.page == page => reject(Rejection.NotFresh)
        case _ => reject(Rejection.Stale)
      }
    }

    // A local manager captures the current revision and edits it in the same
    // atomic step. A queued repository command always supplies its earlier revision.
    def edit(owner: Owner, node: Id, bytes: Option[Vector[Byte]]): (State, Result) =
      if (limits.namespace == Namespace.Projected) reject(Rejection.Stale)
      else mutate(owner, None, node, bytes)

    private def mutate(
      owner: Owner,
      expected: Option[Long],
      node: Id,
      bytes: Option[Vector[Byte]]
    ): (State, Result) = current(owner) match {
      case None => reject(Rejection.Lost)
      case Some(row) if expected.exists(_ != row.revision) => reject(Rejection.Stale)
      case Some(row) =>
        val count = row.byteCount.toLong - row.nodes.get(node).fold(0)(_.size) + bytes.fold(0)(_.size)
        val nodes = bytes.fold(row.nodes - node)(value => row.nodes.updated(node, value))
        if (row.revision == Long.MaxValue || nodes.size > limits.nodesPerPage || count > limits.bytesPerPage)
          reject(Rejection.Capacity)
        else {
          val next = row.copy(revision = row.revision + 1, nodes = nodes, byteCount = count.toInt)
          (copy(pages = pages.updated(owner.page.key, next)), Changed(next.revision))
        }
    }

    private def retire(row: Owned, retention: Retention, ended: Long): (State, Result) = {
      val page = row.owner.page
      retention match {
        case Retention.KeepFor(duration) if !row.provisional && now < ended + duration.value =>
          put(page.key, Retained(page, row.revision, row.nodes, ended + duration.value), Released)
        case _ => remove(page.key)
      }
    }

    private def candidate(row: Row): Option[ExpiryCandidate] = row match {
      case Rendering(render, deadline) if now >= deadline => Some(ExpiryCandidate.Rendering(render, deadline))
      case Fresh(page, deadline, _) if now >= deadline    => Some(ExpiryCandidate.Fresh(page, deadline))
      case Retained(page, revision, _, deadline) if now >= deadline =>
        Some(ExpiryCandidate.Retained(page, revision, deadline))
      case row: Owned =>
        epochs.get(row.owner.lease).filter(now >= _).map(ExpiryCandidate.Owned(row.owner, row.revision, _))
      case _ => None
    }

    def expiredCandidates(limit: Int): List[ExpiryCandidate] = {
      require(limit > 0)
      index.due(now).take(limit).flatMap(key => candidate(pages(key))).toList
    }

    /** A local sweep has no outstanding command or reply to resolve. */
    def sweep(limit: Int): (State, Int) =
      expiredCandidates(limit).foldLeft((this, 0)) { case ((before, count), hint) =>
        val (after, result) = before.expire(hint)
        (after, if (result == Released) count + 1 else count)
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
