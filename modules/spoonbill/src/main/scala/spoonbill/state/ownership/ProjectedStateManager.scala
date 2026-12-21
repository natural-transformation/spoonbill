package spoonbill.state.ownership

import avocet.Id
import spoonbill.effect.Effect
import spoonbill.state.{StateDeserializer, StateManager, StateSerializer}
import StorageProtocol.Rejection

/** Only the marker crosses the storage boundary. The owner check and
  * access to the view's immutable map share one critical section.
  */
private[ownership] abstract class ProjectedStateManager[F[_]: Effect](maximum: Int, metrics: StorageMetrics)
    extends StateManager[F] {
  private var local = Map.empty[Id, Any]

  protected def access[A](operation: => A): F[A]

  def read[T: StateDeserializer](node: Id): F[Option[T]] = access(local.get(node).asInstanceOf[Option[T]])

  def snapshot: F[StateManager.Snapshot] = access {
    val captured = local
    new StateManager.Snapshot {
      def apply[T: StateDeserializer](nodeId: Id): Option[T] = captured.get(nodeId).asInstanceOf[Option[T]]
    }
  }

  private def put(node: Id, value: Any, baseline: Boolean): F[Unit] = access {
    require(node != null)
    val present = local.contains(node)
    if (!present && local.size >= maximum) throw new StateRepository.Rejected(metrics.rejected(Rejection.Capacity))
    if (!baseline || !present) local = local.updated(node, value)
  }

  def write[T: StateSerializer](node: Id, value: T): F[Unit] = put(node, value, baseline = false)

  // An ordinary transition can win while a baseline waits in the component queue.
  override private[spoonbill] def writeComponent[T: StateSerializer](node: Id, value: T): F[Unit] =
    put(node, value, baseline = true)

  def delete(node: Id): F[Unit] = access { local = local - node }
}

private[ownership] final class RemoteProjectedManager[F[_]](
  lease: RemoteLease, cell: RemoteStateManager[F], maximum: Int
)(using F: Effect[F]) extends ProjectedStateManager[F](maximum, lease.metrics) {
  override private[spoonbill] def lostOwner(error: Throwable): Boolean = cell.refusals.lost(error)
  override private[spoonbill] def componentEdits = cell.manager.componentEdits

  // Validate the marker without decoding it. A shutdown or exact release
  // between the reply and the local update must still refuse the update.
  protected def access[A](operation: => A): F[A] =
    F.flatMap(cell.manager.snapshot)(_ => F.delay(lease.whileTracked(cell)(operation)))
}
