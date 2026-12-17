package spoonbill.state.ownership

import java.util.concurrent.{RejectedExecutionException, Semaphore, TimeoutException}
import java.util.concurrent.atomic.AtomicBoolean
import scala.annotation.tailrec
import scala.collection.mutable
import scala.concurrent.{ExecutionContext, Future, Promise}
import scala.util.control.NonFatal
import spoonbill.effect.Effect
import StorageProtocol.*

private[spoonbill] object RemoteOwnership {
  final case class Settings(maxViews: Int, maxQueued: Int, acquireWithin: Millis, releaseWithin: Millis) {
    require(maxViews > 0 && maxQueued >= 0)
    require(List(acquireWithin, releaseWithin).forall(d => d != null && d.value <= Long.MaxValue / 1000000))
  }

  trait View[F[_]] {
    def cell: RemoteStateManager[F]
    def live: Boolean
    /** Start retirement now. All callers observe the first policy and outcome. */
    def release(retention: Retention): Future[Unit]
  }
}

/** One bounded set of view obligations for an epoch. Reserve connections
  * and asynchronous workers for acquisition and cleanup, separate from
  * both renewal and page traffic. The host owns and drains those workers.
  */
private[spoonbill] final class RemoteOwnership[F[_]](
  lease: RemoteLease,
  pages: StateRepository[F],
  acquisitions: StateRepository[[A] =>> A],
  releases: StateRepository[[A] =>> A],
  acquireWorker: ExecutionContext,
  releaseWorker: ExecutionContext,
  settings: RemoteOwnership.Settings
)(using F: Effect[F]) {
  import RemoteOwnership.*
  import RemoteOwnershipMachine.*
  import State.*

  require(lease != null && pages != null && acquisitions != null && releases != null && settings != null)
  require((acquireWorker ne releaseWorker) && List(acquireWorker, releaseWorker).forall(w =>
    w != null && (w ne ExecutionContext.parasitic) && (w ne ExecutionContext.global)))

  // All changes occur inside lease.within. Each phase has one fixed
  // budget, so only its oldest entry needs checking on a manager access.
  private val views = mutable.Map.empty[PageRef, Slot]
  private val acquiring = mutable.LinkedHashMap.empty[Slot, Long]
  private val releasing = mutable.LinkedHashMap.empty[Slot, Long]
  private val deferred = mutable.Set.empty[Slot]
  private var invalid = Option.empty[Throwable]

  // Cancellation can free a slot while the worker still has its Runnable.
  // Bound each queue independently, including those abandoned tasks.
  private final class Dispatch(worker: ExecutionContext) {
    private val permits = new Semaphore(settings.maxViews)

    def submit(run: => Unit): Boolean = {
      if (!permits.tryAcquire()) false
      else {
        val queued = new AtomicBoolean(true)
        def claim(): Boolean =
          if (!queued.compareAndSet(true, false)) false
          else { permits.release(); true }
        try {
          worker.execute(() => if (claim()) run)
          true
        } catch {
          case _: RejectedExecutionException => !claim()
          case error: InterruptedException =>
            Thread.currentThread().interrupt()
            lease.invalidate(error)
            false
          case NonFatal(error) =>
            lease.invalidate(error)
            false
        }
      }
    }
  }
  private val acquire = new Dispatch(acquireWorker)
  private val cleanup = new Dispatch(releaseWorker)

  lease.supervise(new RemoteLease.Supervisor {
    def failure(now: Long): Option[Throwable] = {
      def overdue(queue: mutable.LinkedHashMap[Slot, Long], budget: Millis, phase: String) =
        queue.headOption.collect {
          case (slot, start) if now - start < 0 || now - start >= budget.value * 1000000 =>
            val timeout = new TimeoutException(s"Remote $phase unresolved after ${budget.value} ms")
            slot.lastFailure.foreach(timeout.initCause)
            timeout
        }
      invalid.orElse(overdue(acquiring, settings.acquireWithin, "acquisition"))
        .orElse(overdue(releasing, settings.releaseWithin, "release"))
    }

    def retry(): Unit =
      lease.within((_, _) => deferred.toList).foreach(_.foreach(_.retry()))

    def stopped(): Unit = {
      views.valuesIterator.foreach(_.lost())
      views.clear()
      acquiring.clear()
      releasing.clear()
      deferred.clear()
    }
  }, acquireWorker, releaseWorker)

  def claim[A](page: PageRef, onCrash: Retention)(use: View[F] => F[A]): F[Either[Rejection, A]] =
    scoped(page, onCrash, None)(use)

  def recover[A](page: PageRef, onCrash: Retention, scope: RecoveryScope)(
    use: View[F] => F[A]
  ): F[Either[Rejection, A]] = scoped(page, onCrash, Some(scope))(use)

  private def scoped[A](page: PageRef, policy: Retention, scope: Option[RecoveryScope])(
    use: View[F] => F[A]
  ): F[Either[Rejection, A]] = F.delayAsync {
    require(page != null && policy != null && policy.valid && scope.forall(_ != null))
    val slot = new Slot(page, policy, scope)
    F.guarantee(F.flatMap(slot.enter) {
      case Left(reason) => F.pure[Either[Rejection, A]](Left(reason))
      case Right(claim) => F.delayAsync {
        slot.take(claim) match {
          case Some(view) if view.live => F.map(use(view))(a => Right(a): Either[Rejection, A])
          case _ => F.pure[Either[Rejection, A]](Left(Rejection.Lost))
        }
      }
    })(F.delay { slot.finish(policy); () })
  }

  private final class Slot(page: PageRef, policy: Retention, scope: Option[RecoveryScope]) {
    private val offered = Promise[Either[Rejection, Result.Claimed]]()
    private val settled = Promise[Unit]()
    private var state: State = Empty
    private var manager = Option.empty[RemoteStateManager[F]]
    var lastFailure = Option.empty[Throwable]

    def lost(): Unit = {
      offered.trySuccess(Left(Rejection.Lost))
      ExecutionContext.global.execute(() => settled.tryFailure(new StateRepository.Rejected(Rejection.Lost)))
    }

    def enter: F[Either[Rejection, Result.Claimed]] = F.promise { resume =>
      offered.future.onComplete(answer => resume(answer.toEither))(ExecutionContext.global)
      val action = lease.within { (epoch, now) =>
        if (page.store != epoch.store) Action.Refuse(Rejection.Stale)
        else {
          val command: Acquire = scope match {
            case Some(mode) => Command.Recover(epoch, page, policy, mode)
            case None       => Command.Claim(epoch, page, policy)
          }
          val step = state.begin(command, views.size >= settings.maxViews, views.contains(page))
          if (step.action.isInstanceOf[Action.Run]) {
            views.update(page, this)
            acquiring.update(this, now)
          }
          state = step.state
          step.action
        }
      }
      perform(action.getOrElse(Action.Refuse(Rejection.Lost)))
    }

    // Install exactly one cell, on the caller's effect. A late continuation
    // cannot adopt a cancelled offer or start a second application.
    def take(claim: Result.Claimed): Option[View[F]] = {
      val attached = new RemoteStateManager[F](pages, claim, settings.maxQueued, Some(lease))
      val accepted = lease.within { (_, _) =>
        if (state != Ready(claim)) false
        else {
          state = Live(claim.owner)
          acquiring.remove(this)
          manager = Some(attached)
          true
        }
      }
      if (!accepted.contains(true)) { attached.retire(); None }
      else Some(new View[F] {
        def cell: RemoteStateManager[F] = attached
        def live: Boolean = lease.tracks(attached)
        def release(retention: Retention): Future[Unit] = finish(retention)
      })
    }

    def finish(retention: Retention): Future[Unit] = {
      require(retention != null && retention.valid)
      perform(update(_.finish(retention)))
      settled.future
    }

    def retry(): Unit = perform(update(_.retry))

    private def update(decide: State => Step, failure: Option[Throwable] = None): Action = {
      val change = lease.within { (_, now) =>
        val step = decide(state)
        // Scheduling another attempt is not evidence that the store
        // recovered. Keep the last error if this attempt never replies.
        if (step.state ne state) failure.foreach(error => lastFailure = Some(error))
        state = step.state
        // A paused worker must not leave the epoch renewable between a
        // protocol violation and the stop notification outside this lock.
        if (step.action == Action.Fence) invalid = Some(new StateRepository.Rejected(Rejection.Lost))
        val detached = state match {
          case Waiting(work, _, _) if work.call.releasing && !releasing.contains(this) =>
            lastFailure = None
            acquiring.remove(this)
            releasing.update(this, now)
            val attached = manager
            manager = None
            attached.foreach(lease.forget)
            attached
          case Closed if invalid.isEmpty && views.get(page).contains(this) =>
            lastFailure = None
            acquiring.remove(this)
            releasing.remove(this)
            views.remove(page)
            None
          case Ready(_) =>
            lastFailure = None
            None
          case _ => None
        }
        state match {
          case Waiting(_, _, true) => deferred.add(this)
          case _                   => deferred.remove(this)
        }
        (step.action, detached)
      }
      change.fold[Action](Action.Ignore) { case (action, detached) =>
        detached.foreach(_.retire())
        action
      }
    }

    private def perform(action: Action, cause: Option[Throwable] = None): Unit = action match {
      case Action.Run(request) =>
        val worker = if (request.call.cleanup) cleanup else acquire
        if (!worker.submit(execute(request))) perform(update(_.accept(request, Reply.Refused)))
      case Action.FailAndRelease(request) =>
        perform(Action.Run(request))
        offered.tryFailure(cause.get)
      case Action.Offer(claim)   => offered.trySuccess(Right(claim))
      case Action.Refuse(reason) => offered.trySuccess(Left(reason))
      case Action.Fail           => offered.tryFailure(cause.get)
      case Action.Settled        => ExecutionContext.global.execute(() => settled.trySuccess(()))
      case Action.Fence => lease.invalidate(invalid.get)
      case Action.Ignore => ()
    }

    private def invoke(call: Call): Reply = {
      val store = if (call.cleanup) releases else acquisitions
      call match {
        case Call.Admit(change)    => Reply.Admitted(store.admit(change))
        case Call.Commit(_, id)    => Reply.Answered(store.commit(id))
        case Call.Cancel(_, id)    => Reply.Answered(store.cancel(id))
        case Call.Verify(claim, _) => Reply.Checked(store.read(claim.owner, Some(claim.revision)))
      }
    }

    // A worker can outlive its request or even the entire epoch. Validate
    // the specific attempt before every call and on every answer.
    @tailrec private def execute(work: Request): Unit =
      if (lease.within((_, _) => state.awaiting(work)).contains(true)) {
        val (reply, cause) = try (invoke(work.call), None)
        catch {
          case error: InterruptedException =>
            Thread.currentThread().interrupt()
            lease.invalidate(error)
            return
          case error: StateRepository.CallFailure if error.invalidatesLease =>
            lease.invalidate(error)
            return
          case NonFatal(error) =>
            val transient = error match {
              case failure: StateRepository.CallFailure => failure.retryableBeforeSubmission
              case _ => false
            }
            (Reply.Failed(transient), Some(error))
        }
        update(_.accept(work, reply), cause) match {
          case Action.Run(next) if next.call.cleanup == work.call.cleanup => execute(next)
          case action => perform(action, cause)
        }
      }
  }
}
