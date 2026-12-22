package spoonbill.state.ownership

import java.util.UUID
import java.util.concurrent.{ScheduledExecutorService, TimeUnit}
import scala.util.control.NonFatal
import spoonbill.core.security.ViewKey
import spoonbill.effect.{Effect, LateHandleMachine, Reporter}
import spoonbill.state.{StateManager, StateSerializer}
import StorageProtocol.*

private[spoonbill] object InMemoryLease {
  final case class Settings(period: Millis, sweepLimit: Int) {
    require(period != null && sweepLimit > 0)
  }

  trait Timer {
    def every(period: Millis)(tick: () => Unit): () => Unit
  }

  /** The host owns the executor. Closing a lease cancels only its own task. */
  def timer(executor: ScheduledExecutorService): Timer = new Timer {
    def every(period: Millis)(tick: () => Unit): () => Unit = {
      val task = executor.scheduleWithFixedDelay(
        () => tick(),
        period.value,
        period.value,
        TimeUnit.MILLISECONDS
      )
      () => { task.cancel(false); () }
    }
  }

  /**
   * Synchronous service construction. The caller owns the returned lease
   * until close and supplies its session reporter. A new service uses a
   * fresh identity unless explicitly named.
   */
  def open[F[_]: Effect](
    store: InMemoryStateRepository,
    settings: Settings,
    timer: Timer,
    instance: InstanceId = InstanceId(UUID.randomUUID()),
    reporter: Reporter
  ): Either[Rejection, InMemoryLease[F]] =
    register[F](store, settings, instance, reporter).flatMap { service =>
      if (service.start(timer)) Right(service) else Left(Rejection.Lost)
    }

  private[ownership] def validateRegistration(
    store: InMemoryStateRepository,
    settings: Settings,
    instance: InstanceId,
    reporter: Reporter
  ): Unit = {
    require(store != null && settings != null && instance != null)
    require(reporter != null, "A lease needs the service reporter")
    // Local guards isolate a private store and acquire with ordinary claims.
    require(store.limits.namespace == Namespace.Unguarded, "Local leases require a store that accepts ordinary claims")
    require(settings.period.value < store.limits.leaseFor.value, "Renew before the lease expires")
  }

  /** The page store supplies one maintenance task across successive epochs. */
  private[ownership] def register[F[_]: Effect](
    store: InMemoryStateRepository,
    settings: Settings,
    instance: InstanceId,
    reporter: Reporter
  ): Either[Rejection, InMemoryLease[F]] = {
    validateRegistration(store, settings, instance, reporter)
    store.acquire(Command.Register(instance)) match {
      case Result.Registered(lease) => Right(new InMemoryLease[F](store, lease, settings, reporter))
      case Result.Rejected(reason) => Left(reason)
      case _                       => throw new IllegalStateException("Unexpected local registration result")
    }
  }

  private[spoonbill] def cleanupAfter(error: Throwable)(cleanup: => Unit): Unit =
    try cleanup
    catch { case NonFatal(other) => if (other ne error) error.addSuppressed(other) }
}

/**
 * One service's lease on a local store. The service and store use the same
 * clock and transaction, so no remote commit or uncertain reply is involved.
 * A transport reconnect borrows an existing view within its use scope.
 */
private[spoonbill] final class InMemoryLease[F[_]] private (
  store: InMemoryStateRepository,
  lease: Lease,
  settings: InMemoryLease.Settings,
  reporter: Reporter
)(using F: Effect[F]) {
  import LateHandleMachine.{Command as HandleCommand, Event, State}

  private val monitor    = new Object
  private var timerState = State.Waiting
  private var cancel     = Option.empty[() => Unit]

  private def running: Boolean = monitor.synchronized(timerState != State.Finished)

  // Called under the monitor together with installing or detaching the handle.
  private def advance(event: Event): HandleCommand = {
    val (next, command) = LateHandleMachine.step(timerState, event)
    timerState = next
    command
  }

  private def start(timer: InMemoryLease.Timer): Boolean = failClosed {
    val unschedule = timer.every(settings.period)(() => maintain())
    // A tick can run before the timer returns its cancellation handle.
    val installed = monitor.synchronized {
      if (advance(Event.Install) == HandleCommand.StoreHandle) {
        cancel = Some(unschedule)
        true
      } else false
    }
    if (!installed) { unschedule(); false }
    else if (!store.active(lease)) { finish(expired = true); false }
    else true
  }

  private[ownership] def maintain(): Boolean = {
    if (running) background {
      val renewed = try store.maintain(lease, settings.sweepLimit)
      catch { case NonFatal(error) => store.metrics.renewalFailed(); throw error }
      if (!renewed) finish(expired = true)
    }
    running
  }

  private def report(send: => Unit): Unit =
    try send
    catch { case NonFatal(_) => () }

  // Timer callbacks have no waiting caller. A cleanup finalizer must
  // preserve the original outcome even if the clock or reporter fails.
  private def background(operation: => Unit): Unit =
    try failClosed(operation)
    catch {
      case NonFatal(error) => report(reporter.error("Local storage lease stopped", error))
    }

  private def failClosed[A](operation: => A): A =
    try operation
    catch {
      case NonFatal(error) =>
        InMemoryLease.cleanupAfter(error)(close())
        throw error
    }

  /** Invalidate managers and settle owned rows before cancelling the timer. */
  def close(): Unit = finish(expired = false)

  private def finish(expired: Boolean): Unit = {
    var unschedule = Option.empty[() => Unit]
    var warn = false
    try monitor.synchronized {
      val command = advance(Event.Finish)
      if (command != HandleCommand.Ignore) {
        warn = expired
        if (command == HandleCommand.CancelAndFinish) unschedule = cancel
        cancel = None
        store.stop(lease)
      }
    } finally {
      // Only the first finish owns the warning. A normal shutdown and a
      // timer callback that lost the race to shutdown are both silent.
      try unschedule.foreach(_())
      finally if (warn) {
        store.metrics.renewalFailed()
        report(reporter.warning("Local storage lease expired before renewal. A new lease is required for new views."))
      }
    }
  }

  private[ownership] def isReady: Boolean = running && store.active(lease)
  def active: F[Boolean] = F.delay(isReady)

  // The finalizer can run before reserve or while rendering. Serialize
  // only the store decisions and cleanup, never a codec or application.
  private final class Reservation {
    private var closed = false
    private var held   = Option.empty[RenderToken]

    def take(key: ViewKey): Either[Rejection, PageRef] = synchronized {
      if (closed || !running) Left(store.metrics.rejected(Rejection.Lost))
      else store.reserve(lease, key) match {
        case Result.Reserved(token) =>
          held = Some(token)
          Right(token.page)
        case Result.Rejected(reason) => Left(reason)
        case _                       => throw new IllegalStateException("Unexpected local reservation result")
      }
    }

    def rejection: Option[Rejection] = synchronized {
      held match {
        case None        => Some(store.metrics.rejected(Rejection.Lost))
        case Some(token) => store.renderRejection(token).map(store.metrics.rejected)
      }
    }

    def publish(bytes: Vector[Byte], freshFor: Millis): Either[Rejection, Unit] = synchronized {
      held match {
        case None => Left(store.metrics.rejected(Rejection.Lost))
        case Some(token) => store.publish(token, bytes, freshFor) match {
          case Result.Published(_) =>
            held = None
            Right(())
          case Result.Rejected(reason) => Left(reason)
          case _                       => throw new IllegalStateException("Unexpected local publication result")
        }
      }
    }

    def finish(): Unit = synchronized {
      // Revoke the local permission to publish even if abort itself fails.
      val pending = held
      closed = true
      held = None
      pending.foreach(store.abort)
    }
  }

  /** Return the completed response only once its exact generation is claimable. */
  private[ownership] def renderLoaded[S: StateSerializer, A](key: ViewKey, freshFor: Millis)(load: => F[S])(
    build: (PageRef, S) => F[A]
  ): F[Either[Rejection, A]] = F.delayAsync {
    require(freshFor != null)
    val slot = new Reservation
    def reject(reason: Rejection): F[Either[Rejection, A]] = F.pure(Left(reason))
    def prepare(page: PageRef, state: S): F[Either[Rejection, A]] = F.delayAsync {
      slot.rejection.fold {
        val encoded = summon[StateSerializer[S]].serialize(state)
        if (encoded.length > store.limits.bytesPerPage) reject(store.metrics.rejected(Rejection.Capacity))
        else {
          val bytes = encoded.toVector
          // A codec may have outlived the reservation or even the epoch.
          slot.rejection.fold {
            F.flatMap(build(page, state))(response => F.delay(slot.publish(bytes, freshFor).map(_ => response)))
          }(reject)
        }
      }(reject)
    }

    F.guarantee(
      F.flatMap(F.delay(slot.take(key))) {
        case Left(reason) => reject(reason)
        case Right(page) => F.delayAsync(slot.rejection.fold(F.flatMap(load)(state => prepare(page, state)))(reject))
      }
    )(F.delay(background(slot.finish())))
  }

  final class View private[InMemoryLease] (owner: Owner, slot: Acquisition) extends PageStore.View[F] {
    val manager: StateManager[F] = store.manager[F](owner)
    /** Same owner and row, with the root required after a successful bootstrap read. */
    def attachedManager: StateManager[F] = store.manager[F](owner, requireRoot = true)
    def live: F[Boolean] = F.delay(store.active(owner))

    /** Retirement may release storage before draining or invoking callbacks. */
    def release(retention: Retention): F[Unit] = F.delay {
      require(retention != null && retention.valid)
      failClosed(slot.finish(retention))
    }
  }

  def claim[A](page: PageRef, onCrash: Retention)(use: View => F[A]): F[Either[Rejection, A]] =
    scoped(Command.Claim(lease, page, onCrash), onCrash)(use)

  def recover[A](page: PageRef, onCrash: Retention)(use: View => F[A]): F[Either[Rejection, A]] =
    scoped(Command.Recover(lease, page, onCrash), onCrash)(use)

  private[ownership] def guarded(ref: PageRef, retention: Retention): Option[GuardedPage[F]] =
    if (!running) None
    else store.guardedSource(lease, ref).map { source =>
      new GuardedPage[F] {
        private val slot = new Acquisition
        val page: PageRef = ref
        val recovering: Boolean = source != GuardedSource.Initial
        def acquire(reconstruct: Boolean): F[Either[Rejection, StateManager[F]]] = F.delay {
          val onCrash = if (reconstruct) Retention.Discard else retention
          slot.take(store.acquireGuarded(lease, ref, onCrash, source), reconstruct).map(store.manager[F](_))
        }
        def acquireProjected(): F[Either[Rejection, StateManager[F]]] = F.delay {
          slot.take(store.acquireGuarded(lease, ref, Retention.Discard, source), reconstruct = true)
            .map(store.projectedManager[F](_))
        }
        def confirmReconstruction(): F[Boolean] = F.delay(slot.confirmReconstruction(retention))
        def live: F[Boolean] = F.delay(slot.live)
        def release(): F[Unit] = F.delay(failClosed(slot.finish(retention)))
      }
    }

  /**
   * Some effects can run the finalizer before acquisition finishes. Close
   * and acquire under one lock, without running caller code there. An
   * explicit release settles the slot even if the use scope never returns.
   */
  private final class Acquisition {
    private var closed = false
    private var started = false
    private var provisional = false
    private var held   = Option.empty[Owner]

    def take(acquire: => Result, reconstruct: Boolean = false): Either[Rejection, Owner] = synchronized {
      if (closed || started || !running) Left(store.metrics.rejected(Rejection.Lost))
      else {
        started = true
        acquire match {
          case Result.Claimed(owner, _) =>
            held = Some(owner)
            provisional = reconstruct
            Right(owner)
          case Result.Rejected(reason) => Left(reason)
          case _                       => throw new IllegalStateException("Unexpected local acquisition result")
        }
      }
    }

    def live: Boolean = synchronized(!closed && held.exists(owner => store.active(owner)))

    def confirmReconstruction(retention: Retention): Boolean = synchronized {
      val confirmed = !closed && provisional && held.exists(owner => store.confirmReconstruction(owner, retention))
      if (confirmed) provisional = false
      confirmed
    }

    def finish(policy: Retention): Unit = synchronized {
      if (!closed) {
        closed = true
        held.foreach(owner => store.release(owner, if (provisional) Retention.Discard else policy))
      }
    }
  }

  private def scoped[A](
    command: Command.Claim | Command.Recover,
    fallback: Retention
  )(use: View => F[A]): F[Either[Rejection, A]] = F.delayAsync {
    val slot = new Acquisition
    F.guarantee(
      F.flatMap(F.delay(slot.take(store.acquire(command)))) {
        case Left(reason) => F.pure[Either[Rejection, A]](Left(reason))
        case Right(owner) => F.delayAsync {
          // A continuation can resume after cancellation, shutdown or expiry.
          if (slot.live) F.map(use(new View(owner, slot)))(value => Right(value): Either[Rejection, A])
          else F.pure[Either[Rejection, A]](Left(store.metrics.rejected(Rejection.Lost)))
        }
      }
    )(F.delay(background(slot.finish(fallback))))
  }
}
