package spoonbill.state.ownership

import avocet.Id
import java.util.UUID
import java.util.concurrent.TimeUnit
import spoonbill.core.security.ViewKey
import spoonbill.effect.Effect
import spoonbill.state.{StateDeserializer, StateManager, StateSerializer}
import StorageProtocol.*

private[spoonbill] object InMemoryStateRepository {
  /** A new namespace starts at zero even if the JVM's monotonic clock is negative. */
  def apply(limits: Limits): InMemoryStateRepository = {
    val start = System.nanoTime()
    new InMemoryStateRepository(limits, () => TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start))
  }

  final class Rejected(val reason: Rejection) extends RuntimeException(s"State operation rejected: $reason")
  final class UnreadableComponentState extends IllegalStateException("Cannot read stored component state")

  private def decode[T: StateDeserializer](nodes: Nodes, node: Id, requireRoot: Boolean): Option[T] = {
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

  private def historical(nodes: Nodes, requireRoot: Boolean): StateManager.Snapshot = new StateManager.Snapshot {
    def apply[T: StateDeserializer](node: Id): Option[T] = decode[T](nodes, node, requireRoot)
  }
}

/**
 * One process-local storage namespace. Clients may belong to independent
 * services or effects. All clients and managers share one authoritative row
 * per page. Only the store clock and pure decisions run inside the monitor.
 */
private[spoonbill] final class InMemoryStateRepository private[ownership] (
  val limits: Limits,
  clockMillis: () => Long
) {
  import InMemoryStateRepository.*
  import StorageMachine.{GuardedSource, State}

  private val monitor = new Object
  private var state   = State(StoreId(UUID.randomUUID()), limits)

  private def transaction[A](step: State => (State, A)): A = monitor.synchronized {
    val now = clockMillis()
    // Keep the observed time even if a malformed request then throws.
    state = state.at(now)
    val (next, answer) = step(state)
    state = next
    answer
  }

  private def query[A](read: State => A): A = transaction(s => (s, read(s)))

  // The local service can acquire an identity and its receipt in one
  // transaction. No reply can be lost between admission and commit.
  private def submit(before: State, command: Command): (State, Result) = {
    val (pending, ticket) = before.admit(command)
    ticket match {
      case Left(reason) => (before, Result.Rejected(reason))
      case Right(id)    => pending.commit(id)
    }
  }

  private[ownership] def acquire(command: Command.Register | Command.Claim | Command.Recover): Result =
    transaction { before =>
      // An expired service must not consume the last slot a restart needs.
      val allowed = command match {
        case Command.Register(_)             => true
        case Command.Claim(lease, _, _)      => before.live(lease)
        case Command.Recover(lease, _, _, _) => before.live(lease)
      }
      if (allowed) submit(before, command) else (before, Result.Rejected(Rejection.Lost))
    }

  private[ownership] def guardedSource(lease: Lease, page: PageRef): Option[GuardedSource] =
    query(_.guardedSource(lease, page))

  /** Recheck the observation and acquire under the same store lock. A new
    * retention of this generation must go through its own guard opening.
    */
  private[ownership] def acquireGuarded(
    lease: Lease, page: PageRef, retention: Retention, expected: GuardedSource
  ): Result = transaction { before =>
    if (!before.live(lease)) (before, Result.Rejected(Rejection.Lost))
    else if (!before.guardedSource(lease, page).contains(expected)) (before, Result.Rejected(Rejection.Stale))
    else expected match {
      case GuardedSource.Initial     => submit(before, Command.Claim(lease, page, retention))
      // The guard authorizes a rebuilt document. A child at the same DOM
      // address can belong to a different component, even with the same codec.
      case GuardedSource.Recovery(_) => submit(before, Command.Recover(lease, page, retention, RecoveryScope.RootOnly))
    }
  }

  // Both ends of a render must see the same live epoch. Neither a late
  // publish nor a cleanup may infer a reservation from the view key.
  private[ownership] def reserve(lease: Lease, key: ViewKey): Result = transaction { before =>
    if (before.live(lease)) submit(before, Command.Reserve(key))
    else (before, Result.Rejected(Rejection.Lost))
  }

  private[ownership] def renderRejection(lease: Lease, token: RenderToken): Option[Rejection] =
    query(state => if (state.live(lease)) state.renderRejection(token) else Some(Rejection.Lost))

  private[ownership] def publish(lease: Lease, token: RenderToken, bytes: Vector[Byte], freshFor: Millis): Result =
    transaction { before =>
      if (before.live(lease)) before.publish(token, bytes, freshFor)
      else (before, Result.Rejected(Rejection.Lost))
    }

  private[ownership] def abort(token: RenderToken): Unit = {
    transaction(_.abort(token))
    ()
  }

  private[ownership] def active(lease: Lease): Boolean = query(_.live(lease))
  private[ownership] def active(owner: Owner): Boolean = query(_.read(owner, None) != ReadResult.Lost)

  private[ownership] def maintain(lease: Lease, limit: Int): Boolean = transaction { before =>
    val (next, renewed) = before.renew(lease)
    if (renewed == Result.Renewed) (next.sweep(limit)._1, true)
    else (before, false)
  }

  private[ownership] def confirmReconstruction(owner: Owner, retention: Retention): Boolean = {
    require(retention != null && retention.valid)
    transaction(_.confirmReconstruction(owner, retention))
  }

  private[ownership] def release(owner: Owner, retention: Retention): Unit = {
    require(retention != null && retention.valid)
    // Lost means that this exact owner has already retired or expired.
    transaction(_.release(owner, retention))
    ()
  }

  private[ownership] def stop(lease: Lease): Unit = monitor.synchronized {
    // Even a failed clock sample must fence every manager. In that case
    // count retention conservatively from the last successful observation.
    try {
      val now = clockMillis()
      state = state.at(now)
    } finally state = state.stop(lease)
  }

  def client[F[_]](using F: Effect[F]): StateRepository[F] = new StateRepository[F] {
    def limits: Limits = InMemoryStateRepository.this.limits
    def admit(command: Command): F[Either[Rejection, OperationId]] = F.delay(transaction(_.admit(command)))
    def commit(operation: OperationId): F[Result]                 = F.delay(transaction(_.commit(operation)))
    def cancel(operation: OperationId): F[Result]                 = F.delay(transaction(_.cancel(operation)))
    def resolve(operation: OperationId): F[Result]                = F.delay(query(_.resolve(operation)))
    def read(owner: Owner, cachedRevision: Option[Long]): F[ReadResult] =
      F.delay(query(_.read(owner, cachedRevision)))
    def expiredCandidates(limit: Int): F[List[ExpiryCandidate]] = F.delay(query(_.expiredCandidates(limit)))
  }

  /** Reclaim at most limit due rows at one store time, including owners whose lease expired. */
  def sweep[F[_]](limit: Int)(using F: Effect[F]): F[Int] = F.delay(transaction(_.sweep(limit)))

  /** A projected view owns its objects, including all component state. Only
    * the marker is shared. Check the owner and access this local map together
    * so a delayed snapshot save cannot publish after release or lease loss.
    */
  private[ownership] def projectedManager[F[_]](owner: Owner)(using F: Effect[F]): StateManager[F] =
    new StateManager[F] {
      private var local = Map.empty[Id, Any]

      private def access[A](operation: => A): F[A] = F.delay {
        query { current =>
          if (current.read(owner, None) == ReadResult.Lost) throw new Rejected(Rejection.Lost)
          operation
        }
      }

      def read[T: StateDeserializer](node: Id): F[Option[T]] = access(local.get(node).asInstanceOf[Option[T]])

      def snapshot: F[StateManager.Snapshot] = access {
        val captured = local
        new StateManager.Snapshot {
          def apply[T: StateDeserializer](nodeId: Id): Option[T] = captured.get(nodeId).asInstanceOf[Option[T]]
        }
      }

      def write[T: StateSerializer](node: Id, value: T): F[Unit] = access {
        require(node != null)
        if (local.size >= limits.nodesPerPage && !local.contains(node)) throw new Rejected(Rejection.Capacity)
        local = local.updated(node, value)
      }
      def delete(node: Id): F[Unit] = access { local = local - node }
    }

  /**
   * Only a successful claim or recovery supplies an owner. Handles have no
   * private cache. A read validates the owner and takes an immutable snapshot
   * before decoding. A write prepares its bytes before entering the store,
   * where admission and commit share one decision with no pending receipt.
   * Overlapping writes take effect in commit order, even when a serializer
   * that started earlier finishes later. Release never waits for a codec.
   */
  def manager[F[_]](owner: Owner, requireRoot: Boolean = false)(using F: Effect[F]): StateManager[F] = new StateManager[F] {
    private def current(): Nodes = query(_.read(owner, None)) match {
      case ReadResult.Snapshot(_, nodes) => nodes
      case ReadResult.Lost               => throw new Rejected(Rejection.Lost)
      case ReadResult.Unchanged(_)       => throw new IllegalStateException("Missing requested snapshot")
    }

    def snapshot: F[StateManager.Snapshot] = F.delay(historical(current(), requireRoot))

    def read[T: StateDeserializer](node: Id): F[Option[T]] = F.delay(decode[T](current(), node, requireRoot))

    private def edit(node: Id, bytes: Option[Vector[Byte]]): Unit = {
      require(node != null)
      transaction(_.edit(owner, node, bytes)) match {
        case Result.Changed(_)       => ()
        case Result.Rejected(reason) => throw new Rejected(reason)
        case _                       => throw new IllegalStateException("Unexpected local mutation result")
      }
    }

    def write[T: StateSerializer](node: Id, value: T): F[Unit] = F.delay {
      // Avoid invoking application code on a known stale handle. Ownership
      // can change during serialization, so edit checks it again under lock.
      current()
      val bytes = implicitly[StateSerializer[T]].serialize(value)
      if (bytes.length > limits.bytesPerPage) throw new Rejected(Rejection.Capacity)
      edit(node, Some(bytes.toVector))
    }

    def delete(node: Id): F[Unit] = F.delay(edit(node, None))
  }
}
