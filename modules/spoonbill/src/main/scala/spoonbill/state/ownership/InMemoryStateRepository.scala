package spoonbill.state.ownership

import avocet.Id
import java.util.UUID
import java.util.concurrent.TimeUnit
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

  private def decode[T: StateDeserializer](nodes: Nodes, node: Id): Option[T] =
    nodes.get(node).flatMap(bytes => implicitly[StateDeserializer[T]].deserialize(bytes.toArray))

  private def historical(nodes: Nodes): StateManager.Snapshot = new StateManager.Snapshot {
    def apply[T: StateDeserializer](node: Id): Option[T] = decode[T](nodes, node)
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
  import StorageMachine.State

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

  /**
   * Only a successful claim or recovery supplies an owner. Handles have no
   * private cache. A read validates the owner and takes an immutable snapshot
   * before decoding. A write prepares its bytes before entering the store,
   * where admission and commit share one decision with no pending receipt.
   * Overlapping writes take effect in commit order, even when a serializer
   * that started earlier finishes later. Release never waits for a codec.
   */
  def manager[F[_]](owner: Owner)(using F: Effect[F]): StateManager[F] = new StateManager[F] {
    private def current(): Nodes = query(_.read(owner, None)) match {
      case ReadResult.Snapshot(_, nodes) => nodes
      case ReadResult.Lost               => throw new Rejected(Rejection.Lost)
      case ReadResult.Unchanged(_)       => throw new IllegalStateException("Missing requested snapshot")
    }

    def snapshot: F[StateManager.Snapshot] = F.delay(historical(current()))

    def read[T: StateDeserializer](node: Id): F[Option[T]] = F.delay(decode[T](current(), node))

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
