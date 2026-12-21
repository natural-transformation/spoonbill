package spoonbill.state.ownership

import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.{AtomicBoolean, AtomicLong, AtomicReference}
import scala.annotation.tailrec
import scala.collection.mutable
import scala.concurrent.{ExecutionContext, Future, Promise}
import scala.util.control.NonFatal
import spoonbill.effect.Effect
import spoonbill.state.StateManager
import StorageProtocol.*

private[spoonbill] object RemoteOwnership {
  final case class Settings(maxViews: Int, maxQueued: Int, acquireWithin: Millis, releaseWithin: Millis,
                            maxComponentEdits: Int = 1024) {
    require(maxViews > 0 && maxQueued >= 0 && maxComponentEdits > 0)
    require(List(acquireWithin, releaseWithin).forall(d => d != null && d.value <= Long.MaxValue / 1000000))

    private[ownership] def validate(period: Millis, acquisition: Limits, release: Limits, pages: Limits): Unit = {
      def check(budget: Millis, limits: Limits): Unit = {
        require(2 * period.value < budget.value, "Allow two ticks before the ownership deadline")
        require(budget.value <= limits.commitWithin.value + limits.retryFor.value,
          "The ownership deadline must fit in the receipt window")
      }
      check(acquireWithin, acquisition)
      check(releaseWithin, release)
      check(releaseWithin, pages)
    }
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
  * both renewal and page traffic. Size the cleanup queue for maxViews
  * waiting tasks and allow for a tick and a full burst of releases.
  * The host owns and drains those workers.
  */
private[spoonbill] final class RemoteOwnership[F[_]](
  lease: RemoteLease,
  pages: StateRepository[F],
  acquisitions: StateRepository[[A] =>> A],
  releases: StateRepository[[A] =>> A],
  acquireWorker: ExecutionContext,
  releaseWorker: ExecutionContext,
  settings: RemoteOwnership.Settings,
  notifications: ExecutionContext = ExecutionContext.global
)(using F: Effect[F]) {
  import RemoteOwnership.*
  import RemoteOwnershipMachine.*
  import State.*

  require(lease != null && pages != null && acquisitions != null && releases != null && settings != null)
  require((acquireWorker ne releaseWorker) && List(acquireWorker, releaseWorker).forall(w =>
    w != null && (w ne ExecutionContext.parasitic) && (w ne ExecutionContext.global)))
  settings.validate(lease.period, acquisitions.limits, releases.limits, pages.limits)
  private val metrics = lease.metrics
  private val client = pages.supervised(lease.invalidate)
  private val edits = new RemoteEdits[F](lease, settings.releaseWithin, settings.maxComponentEdits, notifications)

  // All changes occur under the epoch lock. Fixed budgets keep both
  // queues in deadline order. Only an overdue prefix needs attention.
  private val views = mutable.Map.empty[PageRef, Slot]
  private val guardCalls = mutable.Set.empty[() => Unit]
  private val acquiring = mutable.LinkedHashMap.empty[Slot, Long]
  private val releasing = mutable.LinkedHashMap.empty[Slot, Long]
  private val deferred = mutable.LinkedHashSet.empty[Slot]
  private val refused = mutable.LinkedHashSet.empty[Slot]
  private var invalid = Option.empty[Throwable]

  private val acquire = new RemoteDispatch(lease, acquireWorker, settings.maxViews)
  private val cleanup = new RemoteDispatch(lease, releaseWorker, settings.maxViews)
  private val completions = new AtomicLong()

  // Take refused cleanup work directly on a returning cleanup worker.
  // A stale task (e.g. a superseded cancellation) also frees capacity.
  // Limit each pass so a sustained burst cannot starve the executor queue.
  @tailrec private def drain(remaining: Int): Unit = if (remaining > 0) {
    val next = lease.within((_, _) => refused.headOption.map(slot => slot -> slot.resume())).flatten
    next match {
      case Some((slot, work)) =>
        slot.execute(work)
        drain(remaining - 1)
      case None => ()
    }
  }

  lease.supervise(new RemoteLease.Supervisor {
    def check(now: Long, tick: Boolean): Either[Throwable, List[() => Unit]] = {
      def due(start: Long, budget: Millis): Boolean = now - start < 0 || now - start >= budget.value * 1000000
      def timeout(slot: Slot, phase: String, budget: Millis): Throwable = {
        val error = new TimeoutException(s"Remote $phase unresolved after ${budget.value} ms")
        slot.lastFailure.foreach(error.initCause)
        error
      }
      if (invalid.isDefined) Left(invalid.get)
      else if (releasing.headOption.exists(pair => due(pair._2, settings.releaseWithin)))
        Left(timeout(releasing.head._1, "release", settings.releaseWithin))
      else {
        // Check the whole due prefix for an unresolved submission before
        // removing any slot. A terminal stop must still notify every caller.
        val dueNow =
          if (!acquiring.headOption.exists(pair => due(pair._2, settings.acquireWithin))) Nil
          else acquiring.iterator.takeWhile(pair => due(pair._2, settings.acquireWithin))
            .map { case (slot, _) => slot -> slot.expiry }.toList
        dueNow.find(_._2.action == Action.Fence) match {
          case Some((slot, _)) => Left(timeout(slot, "acquisition", settings.acquireWithin))
          case None =>
            val expired = dueNow.map { case (slot, step) => slot.expire(step, now) }
            // Claim this tick's attempts before dispatch. A refusal during
            // expiry cleanup cannot consume the same tick a second time.
            val retries = if (!tick) Nil else deferred.toList.map { slot =>
              val work = slot.resume()
              () => slot.dispatch(work)
            }
            Right(expired ::: edits.check(now, tick) ::: retries)
        }
      }
    }

    def stopped(): Unit = {
      metrics.releasesChanged(-releasing.size)
      guardCalls.foreach(_())
      guardCalls.clear()
      views.valuesIterator.foreach(_.lost())
      views.clear()
      acquiring.clear()
      releasing.clear()
      deferred.clear()
      refused.clear()
    }
  }, acquireWorker, releaseWorker)

  def claim[A](page: PageRef, onCrash: Retention)(use: View[F] => F[A]): F[Either[Rejection, A]] =
    scoped(page, onCrash, None)(use)

  private[ownership] def attach(page: PageRef, setup: PageStore.Setup[F])(
    use: View[F] => F[Unit]
  ): F[Either[Rejection, Unit]] = scoped(page, Retention.Discard, None, Some(setup))(use)

  def recover[A](page: PageRef, onCrash: Retention, scope: RecoveryScope)(
    use: View[F] => F[A]
  ): F[Either[Rejection, A]] = scoped(page, onCrash, Some(scope))(use)

  /** Observe before authorization. The handle can only submit the exact
    * source returned here, including its retained revision on recovery.
    */
  def guarded(page: PageRef, retention: Retention): F[Option[GuardedPage[F]]] = F.delayAsync {
    require(page != null && retention != null && retention.valid)
    acquisitions match {
      case store: GuardedRepository if store.limits.namespace != Namespace.Unguarded =>
        val source = guardCall(Promise[Option[GuardedSource]](), None) {
          retry {
            lease.current.filter(_.store == page.store).flatMap(store.observe(_, page))
          }
        }
        F.map(source) { observed =>
          observed.filter(_ => lease.current.exists(_.store == page.store)).map { exact =>
            new Guard(page, exact, retention): GuardedPage[F]
          }
        }
      case _ => F.none[GuardedPage[F]]
    }
  }

  // Observation and confirmation cannot create owners. They share the
  // bounded acquisition queue but never occupy a cleanup worker. Wake
  // their waiters on shutdown even if a database call is still blocked.
  private def guardCall[A](reply: Promise[A], refused: A)(body: => A): F[A] = F.delayAsync {
    val stop = () => { reply.trySuccess(refused); () }
    val call = F.promise[A] { resume =>
      reply.future.onComplete(answer => resume(answer.toEither))(ExecutionContext.global)
      val admitted = lease.within { (_, _) =>
        if (reply.isCompleted) false
        else if (guardCalls.size >= settings.maxViews) { metrics.capacityRefused(); false }
        else guardCalls.add(stop)
      }
      if (!admitted.contains(true)) stop()
      else {
        val rejection = acquire.submit {
          if (!reply.isCompleted) {
            try reply.trySuccess(body)
            catch {
              case error: InterruptedException =>
                Thread.currentThread().interrupt()
                lease.invalidate(error)
              case error: StateRepository.CallFailure if error.invalidatesLease =>
                lease.invalidate(error)
              case NonFatal(error) => reply.tryFailure(error)
            }
          }
        }
        if (rejection.isDefined) { metrics.capacityRefused(); stop() }
      }
    }
    F.guarantee(call)(F.delay {
      stop()
      lease.within((_, _) => guardCalls.remove(stop))
      ()
    })
  }

  private def retry[A](call: => A, submitted: Boolean = false): A =
    try call
    catch {
      case error: StateRepository.CallFailure if error.invalidatesLease => throw error
      case error: StateRepository.CallFailure if error.retryableBeforeSubmission => call
      case NonFatal(_) if submitted => call
    }

  private final class Guard(val page: PageRef, source: GuardedSource, retention: Retention) extends GuardedPage[F] {
    val recovering: Boolean = source != GuardedSource.Initial
    private val started = new AtomicBoolean()
    private val confirming = new AtomicBoolean()
    private val confirmation = Promise[Boolean]()
    private final case class Held(view: View[F], provisional: Boolean, acquiredRevision: Long)
    private val held = new AtomicReference(Option.empty[Held])
    private val signal = new AtomicReference[() => Unit](() => ())
    private val slot = new Slot(page, retention, None, Some(() => {
      confirmation.trySuccess(false)
      signal.get()()
    }))

    override def onLoss(stop: () => Unit): Unit = signal.set(stop)
    def live: F[Boolean] = F.delay(held.get().exists(_.view.live))
    def release(): F[Unit] = F.delay {
      started.set(true)
      slot.cancel()
      confirmation.trySuccess(false)
      ()
    }

    def acquire(reconstruct: Boolean): F[Either[Rejection, StateManager[F]]] =
      take(Namespace.Guarded, reconstruct)
    def acquireProjected(): F[Either[Rejection, StateManager[F]]] =
      take(Namespace.Projected, provisional = true)

    // The guard owns this slot beyond the acquisition effect. Until
    // handoff, cancellation must seal even a queued or submitted claim.
    private def take(mode: Namespace, provisional: Boolean): F[Either[Rejection, StateManager[F]]] = F.delayAsync {
      type Answer = Either[Rejection, StateManager[F]]
      if (pages.limits.namespace != mode || !started.compareAndSet(false, true))
        F.pure[Answer](Left(metrics.rejected(Rejection.Lost)))
      else F.guarantee(F.flatMap(slot.enter(Some(source -> provisional))) {
        case Left(reason) => F.pure[Answer](Left(reason))
        case Right(claim) => F.delay[Answer] {
          slot.take(claim).flatMap { view =>
            val manager =
              if (mode == Namespace.Projected) new RemoteProjectedManager[F](lease, view.cell, pages.limits.nodesPerPage)
              else view.cell.attachedManager
            if (!view.live) Left(metrics.rejected(Rejection.Lost))
            else {
              held.set(Some(Held(view, provisional, claim.revision)))
              Right(manager)
            }
          }
        }
      })(F.delay { if (held.get().isEmpty) slot.cancel() })
    }

    def confirmReconstruction(): F[Boolean] = F.delayAsync {
      held.get() match {
        case Some(Held(view, true, minimum)) if view.live && confirming.compareAndSet(false, true) =>
          val result = guardCall(confirmation, false)(confirm(view, minimum))
          F.map(result)(confirmed => confirmed && view.live)
        case _ => F.pure(false)
      }
    }

    private def confirm(view: View[F], minimum: Long): Boolean = {
      val owner = view.cell.owner
      def active = !confirmation.isCompleted && view.live
      def lost(): Boolean = { slot.cancel(); false }
      val admission = retry {
        if (active) metrics.admitted(acquisitions.admit(Command.Confirm(owner))) else Left(Rejection.Cancelled)
      }
      admission match {
        case Left(Rejection.Lost) => lost()
        case Left(reason) if reason != null => false
        case Right(id) if id != null && id.store == page.store && id.value > owner.acquisition =>
          // A lost reply can only replay this id. Even a successful
          // receipt can outlive the owner, so verify it before delivery.
          val answer = retry(
            if (active) metrics.result(metrics.submitted(acquisitions.commit(id))) else Result.Rejected(Rejection.Cancelled),
            submitted = true
          )
          answer match {
            case Result.Confirmed =>
              retry {
                active && (acquisitions.read(owner, None) match {
                  case ReadResult.Snapshot(revision, nodes) if revision >= minimum && nodes != null => true
                  case ReadResult.Lost =>
                    metrics.rejected(Rejection.Lost)
                    lost()
                  case _ => invalidConfirmation()
                })
              }
            case Result.Rejected(Rejection.Lost) => lost()
            case Result.Rejected(reason) if reason != null => false
            case Result.Pending | Result.Unknown => false
            case _ => invalidConfirmation()
          }
        case _ => invalidConfirmation()
      }
    }

    private def invalidConfirmation(): Nothing = {
      val error = new IllegalStateException("Invalid remote confirmation reply")
      lease.invalidate(error)
      throw error
    }
  }

  private def scoped[A](
    page: PageRef, policy: Retention, scope: Option[RecoveryScope], setup: Option[PageStore.Setup[F]] = None
  )(
    use: View[F] => F[A]
  ): F[Either[Rejection, A]] = F.delayAsync {
    require(page != null && policy != null && policy.valid && scope.forall(_ != null))
    val slot = new Slot(page, policy, scope, setup.map(s => () => s.lost()))
    def acquire: F[Either[Rejection, Result.Claimed]] = F.delayAsync {
      if (setup.forall(_.begin(() => F.delay(slot.cancel())))) slot.enter()
      else F.pure[Either[Rejection, Result.Claimed]](Left(Rejection.Cancelled))
    }
    F.guarantee(F.flatMap(acquire) {
      case Left(reason) => F.pure[Either[Rejection, A]](Left(reason))
      case Right(claim) => F.delayAsync {
        slot.take(claim) match {
          case Right(view) if view.live => F.map(use(view))(a => Right(a): Either[Rejection, A])
          case Right(_) => F.pure[Either[Rejection, A]](Left(metrics.rejected(Rejection.Lost)))
          case Left(reason) => F.pure[Either[Rejection, A]](Left(reason))
        }
      }
    })(F.delay { slot.finish(policy); () })
  }

  private final class Slot(
    page: PageRef, policy: Retention, scope: Option[RecoveryScope], private var onLoss: Option[() => Unit]
  ) {
    private val offered = Promise[Either[Rejection, Result.Claimed]]()
    private val settled = Promise[Unit]()
    // A slot submits only one acquisition id. Its commit and cancellation
    // can both return the refusal, even after the slot or epoch has closed.
    private val acquisitionRefused = new AtomicBoolean()
    private var state: State = Empty
    private var manager = Option.empty[RemoteStateManager[F]]
    private val drain = new edits.Drain((now, error) => {
      // An unconfirmed deletion must not let recovery adopt the old children.
      val step = state.finish(Retention.Discard)
      val detached = publish(step, now, Some(error))
      () => { detached.foreach(_()); performLocal(step.action) }
    })
    var lastFailure = Option.empty[Throwable]

    def lost(): Unit = {
      // The managed service already stops every registered input on
      // termination and reports the epoch failure once. A normal host
      // shutdown must not report a storage error for each open view.
      drain.detach(Option.when(onLoss.isEmpty)(new StateRepository.Rejected(Rejection.Lost)))()
      onLoss = None
      offered.trySuccess(Left(Rejection.Lost))
      ExecutionContext.global.execute(() => settled.tryFailure(new StateRepository.Rejected(Rejection.Lost)))
    }

    def enter(guard: Option[(GuardedSource, Boolean)] = None): F[Either[Rejection, Result.Claimed]] = F.promise { resume =>
      offered.future.onComplete(answer => resume(answer.toEither))(ExecutionContext.global)
      val action = lease.within { (epoch, now) =>
        if (page.store != epoch.store) Action.Refuse(Rejection.Stale)
        else {
          val command: Acquire = guard match {
            case Some((source, provisional)) => Command.AcquireGuarded(epoch, page, source, policy, provisional)
            case None => scope match {
              case Some(mode) => Command.Recover(epoch, page, policy, mode)
              case None       => Command.Claim(epoch, page, policy)
            }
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
      performLocal(action.getOrElse(Action.Refuse(Rejection.Lost)))
    }

    // Install exactly one cell, on the caller's effect. A late continuation
    // cannot adopt a cancelled offer or start a second application.
    def take(claim: Result.Claimed): Either[Rejection, View[F]] = {
      val attached = new RemoteStateManager[F](client, claim, settings.maxQueued, Some(lease), Some(drain))
      val accepted = lease.within { (_, _) =>
        if (state != Ready(claim)) false
        else {
          state = Live(claim.owner)
          acquiring.remove(this)
          manager = Some(attached)
          true
        }
      }
      if (!accepted.contains(true)) {
        attached.retire()
        Left(if (accepted.isEmpty) metrics.rejected(Rejection.Lost) else Rejection.Expired)
      } else Right(new View[F] {
        def cell: RemoteStateManager[F] = attached
        def live: Boolean = lease.tracks(attached)
        def release(retention: Retention): Future[Unit] = finish(retention)
      })
    }

    // A setup timer can win before dispatch or while a commit or
    // verification is stalled. Wake the child without awaiting storage.
    def cancel(): Unit = {
      finish(policy)
      offered.trySuccess(Left(Rejection.Cancelled))
      ()
    }

    def finish(retention: Retention): Future[Unit] = {
      require(retention != null && retention.valid)
      performLocal(update(_.finish(retention)))
      settled.future
    }

    // Called under the lease lock. Every deferred slot belongs to a
    // specific attempt, claimed here before either retry path dispatches.
    def resume(): Request = state.retry match {
      case Step(next, Action.Run(work)) =>
        state = next
        deferred.remove(this)
        refused.remove(this)
        work
      case _ => throw new IllegalStateException("Missing deferred ownership request")
    }

    def expiry: Step = state.expire(policy)

    def expire(step: Step, now: Long): () => Unit = {
      // No manager exists before handoff. Revoke the offer or pending
      // admission before accepting any answer sampled at this deadline.
      publish(step, now)
      () => {
        performLocal(step.action)
        // A pre-submission refusal already delivered Capacity. Only a
        // known owner being released can still have an unanswered offer.
        if (step.action.isInstanceOf[Action.Run]) offered.trySuccess(Left(Rejection.Expired))
      }
    }

    private def publish(step: Step, now: Long, failure: Option[Throwable] = None): Option[() => Unit] = {
      state = step.state
      val detached = state match {
        case Waiting(work, _, _) if work.call.releasing && !releasing.contains(this) =>
          lastFailure = None
          acquiring.remove(this)
          releasing.update(this, now)
          metrics.releasesChanged(1)
          val attached = manager
          // A normal release already has a retiring caller. Signalling
          // loss during setup failure could race its error with a reload.
          val notify = onLoss.filter(_ => failure.isDefined)
          onLoss = None
          manager = None
          attached.foreach(lease.forget)
          attached.map { cell =>
            val stop = drain.detach(failure)
            () => {
              cell.retire()
              notify.foreach(signal => notifications.execute(() => signal()))
              stop()
            }
          }
        case Closed if invalid.isEmpty && views.get(page).contains(this) =>
          lastFailure = None
          acquiring.remove(this)
          if (releasing.remove(this).isDefined) metrics.releasesChanged(-1)
          views.remove(page)
          None
        case Ready(_) =>
          lastFailure = None
          None
        case _ => None
      }
      state match {
        case Waiting(_, _, Schedule.CleanupWorker) =>
          deferred.add(this)
          refused.add(this)
        case Waiting(_, _, Schedule.Tick) =>
          deferred.add(this)
          refused.remove(this)
        case _ =>
          deferred.remove(this)
          refused.remove(this)
      }
      detached
    }

    private def update(
      decide: State => Step, recordFailure: () => Unit = () => ()
    ): Action = {
      val change = lease.within((_, now) => {
        val step = decide(state)
        (step.action, publish(step, now))
      }, recordFailure)
      change.fold[Action](Action.Ignore) { case (action, detached) =>
        detached.foreach(_())
        action
      }
    }

    // Never interpolate a raw reply. It may contain a page key, an owner
    // or a snapshot. Only the operation and outcome kinds are diagnostic.
    private def answer(work: Request, reply: Reply, cause: Option[Throwable]): Action = {
      // Count the worker's observation independently of which reply wins
      // delivery. Releases can retry with a fresh id after a refusal.
      reply match {
        case Reply.Refused => metrics.capacityRefused()
        case Reply.Admitted(Left(reason)) => metrics.rejected(reason)
        case Reply.Answered(Result.Rejected(Rejection.Lost)) if work.call.releasing => ()
        case Reply.Answered(Result.Rejected(reason)) =>
          if (work.call.releasing || acquisitionRefused.compareAndSet(false, true)) metrics.rejected(reason)
        case Reply.Checked(ReadResult.Lost) => metrics.rejected(Rejection.Lost)
        case _ => ()
      }
      def operation: String = work.call match {
        case Call.Commit(command, _) => s"${command.productPrefix} commit"
        case Call.Admit(command)     => s"${command.productPrefix} admission"
        case other                   => other.productPrefix
      }
      val failure = cause.orElse(reply match {
        case Reply.Admitted(Left(reason)) => Some(new StateRepository.Rejected(reason))
        case Reply.Answered(Result.Rejected(reason)) => Some(new StateRepository.Rejected(reason))
        case Reply.Answered(result @ (Result.Pending | Result.Unknown)) =>
          Some(new IllegalStateException(s"$operation returned ${result.productPrefix}"))
        case _ => None
      })
      update(current => {
        val step = current.accept(work, reply)
        if (step.action == Action.Fence) {
          val kind = reply match {
            case Reply.Answered(result) if result != null => result.productPrefix
            case Reply.Checked(result) if result != null  => result.productPrefix
            case _ => reply.productPrefix
          }
          val lost = new StateRepository.Rejected(Rejection.Lost)
          val detail = failure match {
            case Some(error: StateRepository.Rejected) =>
              new IllegalStateException(s"$operation returned Rejected(${error.reason})", error)
            case _ => new IllegalStateException(s"Unexpected $kind for $operation")
          }
          lost.initCause(detail)
          invalid = Some(lost)
        }
        step
      }, () => if (state.awaiting(work)) failure.foreach(error => lastFailure = Some(error)))
    }

    def dispatch(request: Request, retryMissedCompletion: Boolean = true): Unit = {
      val worker = if (request.cleanup) cleanup else acquire
      val before = completions.get()
      val rejection = worker.submit {
        execute(request)
        if (request.cleanup) {
          completions.incrementAndGet()
          RemoteOwnership.this.drain(settings.maxViews)
        }
      }
      rejection.foreach { error =>
        perform(answer(request, Reply.Refused, Some(error)))
        // A worker can return between the executor refusal and publishing
        // the wait. Allow one more dispatch if its drain missed this slot.
        if (request.cleanup && retryMissedCompletion && before != completions.get()) {
          lease.within((_, _) => Option.when(refused.contains(this))(resume())).flatten
            .foreach(work => dispatch(work, retryMissedCompletion = false))
        }
      }
    }

    // Local decisions have no worker reply to count in answer.
    private def performLocal(action: Action): Unit = {
      action match {
        case Action.Refuse(reason) => metrics.rejected(reason)
        case _ => ()
      }
      perform(action)
    }

    private def perform(action: Action, cause: Option[Throwable] = None): Unit = action match {
      case Action.Run(request) => dispatch(request)
      case Action.FailAndRelease(request) =>
        dispatch(request)
        offered.tryFailure(cause.get)
      case Action.Offer(claim)   => offered.trySuccess(Right(claim))
      case Action.Refuse(reason) => offered.trySuccess(Left(reason))
      case Action.Fail           => offered.tryFailure(cause.get)
      case Action.Settled        => ExecutionContext.global.execute(() => settled.trySuccess(()))
      case Action.Fence => lease.invalidate(invalid.get)
      case Action.Ignore => ()
    }

    private def invoke(work: Request): Reply = {
      val store = if (work.cleanup) releases else acquisitions
      work.call match {
        case Call.Admit(change)    => Reply.Admitted(store.admit(change))
        case Call.Commit(_, id)    => Reply.Answered(metrics.submitted(store.commit(id)))
        case Call.Cancel(_, id)    => Reply.Answered(metrics.submitted(store.cancel(id)))
        case Call.Verify(claim, _) => Reply.Checked(store.read(claim.owner, Some(claim.revision)))
      }
    }

    private def begin(work: Request): Boolean = {
      val action = lease.within { (_, now) =>
        // Don't turn queue pressure into a potentially unresolved commit
        // with no time left for even one retry tick. Never reset the clock.
        val room = !state.isInstanceOf[Prepared] ||
          now - acquiring(this) < (settings.acquireWithin.value - lease.period.value) * 1000000
        val step = state.start(work, room)
        if (step.state ne state) publish(step, now)
        step.action
      }
      action match {
        case Some(Action.Run(_)) => true
        case Some(other) => performLocal(other); false
        case None => false
      }
    }

    // A worker can outlive its request or even the entire epoch. Validate
    // the specific attempt before every call and on every answer.
    @tailrec final def execute(work: Request): Unit =
      if (begin(work)) {
        val (reply, cause) = try (invoke(work), None)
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
        answer(work, reply, cause) match {
          case Action.Run(next) if next.cleanup == work.cleanup => execute(next)
          case action => perform(action, cause)
        }
      }
  }
}
