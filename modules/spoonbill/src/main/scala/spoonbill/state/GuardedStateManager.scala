package spoonbill.state

import avocet.Id
import java.util.concurrent.atomic.{AtomicBoolean, AtomicReference}
import scala.annotation.tailrec
import scala.util.control.NonFatal
import spoonbill.effect.{DrainGateMachine, Effect, Queue}
import spoonbill.effect.syntax.*
import spoonbill.server.SessionAccessDenied

/** Guards every state-manager entry point without recursively reading through
  * this wrapper. Closing stops new mutations and drains admitted writes before
  * a local replacement can restore the same underlying manager. A distributed
  * repository still requires a receiver-side ownership fence in its transaction.
  */
private[spoonbill] final class GuardedStateManager[F[_]: Effect, S: StateDeserializer](
  underlying: StateManager[F],
  authorize: S => F[Unit],
  persist: Option[S => F[Unit]] = None,
  onPersistenceFailure: Option[Throwable => F[Unit]] = None,
  authorizeEach: Option[List[S] => F[Unit]] = None,
  // Admits the current and the candidate presentation and persists the
  // candidate in one step, replacing authorizeEach followed by persist for a
  // top-level write. It fails the write on any refusal, with no fallback.
  observedRootWrite: Option[(S, S) => F[Unit]] = None,
  // A supervised delete reports a denial to its drain first. Ordinary
  // guard teardown could otherwise retain the page before it is discarded.
  authorizeComponentDelete: Option[S => F[Unit]] = None
) extends StateManager[F] {
  // A top-level write's current and candidate presentation share one fresh
  // authority observation when the guard supports it; otherwise each one is
  // checked in order. Either way both are checked on every write.
  private def authorizeAll(states: List[S]): F[Unit] = authorizeEach match {
    case Some(check) => check(states)
    case None        => states.foldLeft(Effect[F].unit)((checked, state) => checked.flatMap(_ => authorize(state)))
  }
  private case class Writes(gate: DrainGateMachine.State, waiters: List[Effect.Promise[Unit]])
  private val writes = new AtomicReference(Writes(DrainGateMachine.initial, Nil))
  private val persistentWrites = persist.map { _ =>
    val queue = Queue[F, () => F[Unit]](128)
    Effect[F].runAsync(queue.stream.foreach(job => job()))(_ => ())
    queue
  }

  private def inWriteOrder(
    operation: => F[Unit], onFailure: Option[Throwable => F[Unit]] = onPersistenceFailure
  ): F[Unit] = persistentWrites match {
    case None => Effect[F].delayAsync(operation)
    case Some(queue) => Effect[F].promise[Unit] { callback =>
      val job = () => Effect[F].delayAsync(operation).recoverF { case error =>
        onFailure.fold(Effect[F].fail[Unit](error))(fail => fail(error))
      }.map(_ => callback(Right(())))
        .recover { case error => callback(Left(error)) }
      if (!queue.offerUnsafe(job)) callback(Left(new SessionAccessDenied))
    }
  }

  private def current: F[S] = underlying.read[S](Id.TopLevel).flatMap {
    case Some(value) => Effect[F].pure(value)
    case None => Effect[F].fail(new SessionAccessDenied)
  }
  private def check: F[Unit] = current.flatMap(authorize)

  def snapshot: F[StateManager.Snapshot] = current.flatMap { live =>
    // Deny before taking a snapshot. The root is normally the same object as
    // the checked current state; only a concurrently written root needs its
    // own observation.
    authorize(live).flatMap(_ => underlying.snapshot).flatMap { snapshot =>
      snapshot[S](Id.TopLevel) match {
        case Some(state) =>
          val checked =
            if (state.asInstanceOf[AnyRef] eq live.asInstanceOf[AnyRef]) Effect[F].unit else authorize(state)
          checked.as(new StateManager.Snapshot {
            // Legacy in-memory snapshots may be live views; pin the authorized root
            // so rendering and its producer guard refer to the same presentation.
            def apply[T: StateDeserializer](nodeId: Id): Option[T] =
              if (nodeId == Id.TopLevel) Some(state.asInstanceOf[T]) else snapshot[T](nodeId)
          })
        case None => Effect[F].fail(new SessionAccessDenied)
      }
    }
  }

  def read[T: StateDeserializer](nodeId: Id): F[Option[T]] = check.flatMap(_ => underlying.read[T](nodeId))

  def write[T: StateSerializer](nodeId: Id, value: T): F[Unit] = mutation(inWriteOrder {
    // Top-level identity is the runtime's existing StateManager type boundary.
    val admitted =
      if (nodeId != Id.TopLevel) check
      else
        current.flatMap { live =>
          val candidate = value.asInstanceOf[S]
          observedRootWrite match {
            case Some(write) => write(live, candidate)
            case None =>
              authorizeAll(List(live, candidate)).flatMap(_ => persist.fold(Effect[F].unit)(save => save(candidate)))
          }
        }
    // The in-memory root is published only after its authorization and persistence succeeded.
    admitted.flatMap(_ => Effect[F].delayAsync(underlying.write(nodeId, value)))
  })

  override private[spoonbill] def lostOwner(error: Throwable): Boolean = underlying.lostOwner(error)
  override private[spoonbill] def componentEdits = underlying.componentEdits

  override private[spoonbill] def writeComponent[T: StateSerializer](node: Id, value: T): F[Unit] = {
    require(node != Id.TopLevel)
    mutation(inWriteOrder(check.flatMap(_ => underlying.writeComponent(node, value))))
  }

  override private[spoonbill] def deleteComponent(node: Id): F[Unit] = {
    require(node != Id.TopLevel)
    val verify = authorizeComponentDelete.getOrElse(authorize)
    val failure = if (authorizeComponentDelete.isDefined) None else onPersistenceFailure
    mutation(inWriteOrder(current.flatMap(verify).flatMap(_ => underlying.deleteComponent(node)), failure))
  }

  def delete(nodeId: Id): F[Unit] = mutation(inWriteOrder(check.flatMap { _ =>
    if (nodeId == Id.TopLevel && persist.nonEmpty) Effect[F].fail(new SessionAccessDenied)
    else underlying.delete(nodeId)
  }))

  private def mutation(operation: => F[Unit]): F[Unit] = {
    @tailrec def begin(): Unit = {
      val before = writes.get()
      val next = DrainGateMachine.entered(before.gate)
      if (!DrainGateMachine.changed(before.gate, next)) throw new SessionAccessDenied
      if (!writes.compareAndSet(before, before.copy(gate = next))) begin()
    }
    @tailrec def finish(): Unit = {
      val before = writes.get()
      val gate = DrainGateMachine.finished(before.gate)
      val drain = DrainGateMachine.drained(gate)
      val after = before.copy(gate = gate, waiters = if (drain) Nil else before.waiters)
      if (!writes.compareAndSet(before, after)) finish()
      else if (drain) before.waiters.foreach(_(Right(())))
    }
    // Register and start together, without a cancellation boundary between
    // incrementing the admitted-write count and starting its completion observer.
    Effect[F].promise[Unit] { callback =>
      begin()
      val completed = new AtomicBoolean(false)
      def end(result: Either[Throwable, Unit]): Unit =
        if (completed.compareAndSet(false, true)) {
          finish()
          callback(result)
        }
      try Effect[F].runAsync(Effect[F].delayAsync(operation))(end)
      catch { case NonFatal(error) => end(Left(error)) }
    }
  }

  def closeAndDrain(): F[Unit] = Effect[F].promise[Unit] { callback =>
    @tailrec def close(): Unit = {
      val before = writes.get()
      val gate = DrainGateMachine.close(before.gate)
      val drained = DrainGateMachine.drained(gate)
      val after = before.copy(gate = gate, waiters = if (drained) Nil else callback :: before.waiters)
      if (!writes.compareAndSet(before, after)) close()
      else if (drained) callback(Right(()))
    }
    close()
  }.flatMap(_ => persistentWrites.fold(Effect[F].unit)(_.close()))
}
