package spoonbill.internal

import avocet.Id
import scala.collection.mutable
import scala.concurrent.ExecutionContext
import scala.util.control.NonFatal
import spoonbill.effect.{CompletionLatchMachine, Effect, Reporter}
import spoonbill.effect.syntax.*
import spoonbill.state.{StateDeserializer, StateManager, StateSerializer}

/** Local address handoff. Distributed authorization remains in StateManager. */
private[spoonbill] final class ComponentOwnership[F[_]: Effect](
  storage: StateManager[F],
  reporter: Reporter,
  executionContext: ExecutionContext
) {
  private val Model = ComponentOwnershipMachine
  import ComponentOwnershipMachine.Baseline
  private val lock            = new Object
  private val tails           = mutable.Map.empty[Id, Owner]
  private val live            = mutable.Set.empty[Owner]
  private var registry = Model.Registry(new Model.Version)
  private def closed: Boolean = Model.closed(registry)
  private final class Snapshot(
    val version: AnyRef,
    val baselines: Map[Id, Baseline],
    underlying: StateManager.Snapshot
  ) extends StateManager.Snapshot {
    val source                                              = ComponentOwnership.this
    def apply[T: StateDeserializer](address: Id): Option[T] = underlying[T](address)
  }

  /**
   * Capture owner baselines before the storage read. A handoff or loader
   * completion invalidates affected captures without rejecting other owners.
   */
  def snapshot: F[StateManager.Snapshot] = Effect[F]
    .delay(lock.synchronized {
      (registry.version, tails.iterator.map { case (address, owner) => address -> owner.baseline }.toMap)
    })
    .flatMap { case (version, baselines) =>
      storage.snapshot.map(value => new Snapshot(version, baselines, value))
    }

  def closeAdmission(): Unit = lock.synchronized { registry = Model.close(registry) }

  // Reopening many gated addresses can produce a burst of baseline
  // writes just as large as the burst of deletes that opened them.
  def writeLoaded[T: StateSerializer](address: Id, value: T): F[Unit] = storage.componentEdits match {
    case Some(edits) if address != Id.TopLevel =>
      // Recheck the guard on each attempt, but encode the initial value
      // only once, after the first grant. Keep a copy across retry ticks.
      lazy val bytes = summon[StateSerializer[T]].serialize(value).clone()
      val encode: StateSerializer[T] = _ => bytes
      Effect[F].promise { callback =>
        edits.enqueue(storage.writeComponent(address, value)(using encode), deleting = false)(callback)
      }
    case _ => storage.write(address, value)
  }

  private final class Signal[A] {
    private final case class Held(state: CompletionLatchMachine.State, result: Option[Either[Throwable, A]],
      waiters: List[Effect.Promise[A]])
    private var held = Held(CompletionLatchMachine.State.Pending, None, Nil)
    def await: F[A] = Effect[F].promise { cb =>
      val ready = synchronized {
        val (next, command) = CompletionLatchMachine.step(held.state, CompletionLatchMachine.Event.Observe)
        command match {
          case CompletionLatchMachine.Command.Register => held = held.copy(state = next, waiters = cb :: held.waiters); None
          case _ => held.result
        }
      }
      ready.foreach(cb)
    }
    def complete(value: Either[Throwable, A]): Unit = {
      val callbacks = synchronized {
        val (next, command) = CompletionLatchMachine.step(held.state, CompletionLatchMachine.Event.Complete)
        if (command != CompletionLatchMachine.Command.Publish) Nil
        else { val xs = held.waiters; held = Held(next, Some(value), Nil); xs }
      }
      callbacks.reverse.foreach(_(value))
    }
  }

  def bind(address: Id, deleteOnRetire: Boolean): Owner = {
    val (owner, previous) = lock.synchronized {
      val (next, binding) = Model.bind(registry, address)
      binding match {
        case Model.Binding.Closed => throw new spoonbill.server.SessionAccessDenied
        case Model.Binding.Exhausted => throw new ArithmeticException("long overflow")
        case Model.Binding.Assigned(incarnation, predecessor) =>
          val previous = tails.get(address)
          val owner = new Owner(address, incarnation, predecessor.isDefined, deleteOnRetire)
          registry = next
          tails.put(address, owner)
          live += owner
          (owner, previous)
      }
    }
    previous match {
      case None => owner.open(Right(()))
      case Some(old) =>
        old.retire()
        old.done.await.runAsync(owner.open)
    }
    owner
  }

  /**
   * Includes retired components no longer reachable through the rendered tree.
   */
  def closeAndDrain(): F[Unit] = Effect[F].delay {
    val owners = lock.synchronized { registry = Model.close(registry); live.toList }
    owners.foreach(_.retire())
    owners
  }.flatMap { owners =>
    owners
      .map(_.awaitRetired.map[Option[Throwable]](_ => None).recover { case error => Some(error) })
      .sequence
      .flatMap { errors =>
        errors.flatten.headOption.fold(Effect[F].unit)(Effect[F].fail[Unit])
      }
  }

  final class Owner private[ComponentOwnership] (
    val address: Id,
    val incarnation: Long,
    val reused: Boolean,
    deleteOnRetire: Boolean
  ) {
    private val ready                    = new Signal[Boolean]
    private[ComponentOwnership] val done = new Signal[Unit]
    private var lifecycle                = Model.OwnerState()
    private var predecessorError         = Option.empty[Throwable]
    private[ComponentOwnership] def baseline: Baseline = Baseline(incarnation, Model.baselineRevision(lifecycle))

    /**
     * Validate every traversal, including snapshots suspended across handoff.
     */
    def snapshotIsCurrent(snapshot: StateManager.Snapshot): Boolean = lock.synchronized {
      snapshot match {
        case value: Snapshot if value.source eq ComponentOwnership.this =>
          Model.acceptsSnapshot(lifecycle, incarnation, closed, reused, value.baselines.get(address),
            value.version eq registry.version)
        case _ => false
      }
    }

    /**
     * Mark the first stored baseline before notification. Reloads and repeated
     * refreshes of this same owner do not invalidate its established snapshots.
     */
    def establishBaseline(): Unit = lock.synchronized {
      lifecycle = Model.establishBaseline(lifecycle)
    }

    def isOpen: Boolean       = lock.synchronized(Model.canAdmit(lifecycle, closed))
    def isActive: Boolean     = lock.synchronized(!closed && Model.active(lifecycle))
    def awaitOpen: F[Boolean] = ready.await
    def awaitRetired: F[Unit] = done.await

    /**
     * A late read may finish, but cannot return a successor's state to this
     * owner.
     */
    def read[A](operation: => F[A]): F[Option[A]] = awaitOpen.flatMap {
      case true if isOpen => Effect[F].delayAsync(operation).map(value => Option.when(isOpen)(value))
      case _              => Effect[F].pure(None)
    }

    private[ComponentOwnership] def open(result: Either[Throwable, Unit]): Unit = {
      val available = lock.synchronized {
        predecessorError = result.left.toOption
        lifecycle = Model.predecessorCompleted(lifecycle, result.isRight, reused)
        Model.open(lifecycle)
      }
      ready.complete(result.map(_ => available))
      cleanIfDrained()
    }

    /**
     * Reserve through write AND notification; no application code under lock.
     */
    def admit(): Option[Lease] = lock.synchronized {
      val before = lifecycle
      val next = Model.reserve(before, closed)
      if (!Model.changed(before, next)) None
      else { lifecycle = next; Some(new Lease) }
    }

    final class Lease private[Owner] () {
      private var settled = false
      def release(): Unit = {
        lock.synchronized {
          if (!settled) { settled = true; lifecycle = Model.released(lifecycle) }
        }
        cleanIfDrained()
      }
      def run[A](operation: => F[A]): F[A] = Effect[F].uncancelable {
        Effect[F]
          .delayAsync(operation)
          .flatMap { value =>
            Effect[F].delay(release()).as(value)
          }
          .recoverF { case error =>
            release()
            Effect[F].fail(error)
          }
      }
    }

    /** Immediate retirement; drain/deletion never awaits its own render. */
    def retire(): Unit = {
      lock.synchronized { lifecycle = Model.retire(lifecycle) }
      ready.complete(Right(false))
      cleanIfDrained()
    }

    private def cleanIfDrained(): Unit = {
      val start = lock.synchronized {
        val before = lifecycle
        val next = Model.claimCleanup(before)
        val start = Model.changed(before, next)
        if (start) lifecycle = next
        start
      }
      if (start) {
        def completed(result: Either[Throwable, Unit]): Unit = {
          lock.synchronized {
            lifecycle = Model.completed(lifecycle, result.isRight)
            val version = if (result.isRight && deleteOnRetire) new Model.Version else registry.version
            registry = Model.retired(registry, address, incarnation, result.isRight, deleteOnRetire, version)
            if (result.isRight && tails.get(address).contains(this)) tails.remove(address)
            if (result.isRight) live -= this
          }
          result.left.foreach { error =>
            try reporter.error("Component address cleanup failed", error)
            catch { case NonFatal(_) => () }
          }
          done.complete(result)
        }
        def action = lock.synchronized(Model.cleanup(lifecycle, closed, deleteOnRetire))
        def cleanup: F[Unit] = action match {
          case Model.Cleanup.PropagateFailure => Effect[F].fail[Unit](predecessorError.get)
          case Model.Cleanup.DeleteNode => storage.deleteComponent(address)
          // Whole-view removal follows the drain once admission is closed.
          case Model.Cleanup.SkipDelete => Effect[F].unit
        }
        try storage.componentEdits match {
          // Queue the work before forking. Recheck closure when it reaches the head.
          case Some(edits) if action == Model.Cleanup.DeleteNode => edits.enqueue(cleanup, deleting = true)(completed)
          case _ => Effect[F].fork(Effect[F].delayAsync(cleanup))(executionContext).runAsync(completed)
        } catch { case NonFatal(error) => completed(Left(error)) }
      }
    }
  }
}
