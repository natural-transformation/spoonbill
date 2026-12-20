package spoonbill.state.ownership

import java.util.UUID
import java.util.concurrent.RejectedExecutionException
import scala.annotation.tailrec
import scala.concurrent.{ExecutionContext, Future, Promise}
import scala.util.{Failure, Success, Try}
import scala.util.control.NonFatal
import StorageProtocol.*

private[spoonbill] object RemoteLease {
  private[ownership] trait Supervisor {
    // Decide under the epoch lock. The lease runs any resulting cleanup
    // only after it has published the transition and released the lock.
    def check(now: Long, tick: Boolean): Either[Throwable, List[() => Unit]]
    // Runs outside the lock. Once stopped, no more updates can enter.
    def stopped(): Unit
  }

  private[ownership] trait Renders {
    def check(now: Long, tick: Boolean): List[() => Unit]
    def stopped(): Unit
  }

  final case class Settings(period: Millis, margin: Millis) {
    require(period != null && margin != null)

    private[ownership] def budget(leaseFor: Millis): Long = {
      val millis = leaseFor.value - margin.value
      require(2 * period.value < millis, "Allow two renewal ticks before the local lease deadline")
      require(millis <= Long.MaxValue / 1000000, "Lease budget must fit in monotonic nanoseconds")
      millis * 1000000
    }
  }

  /** Reserve a worker and database connections apart from page traffic.
    * The timer must run independently of both. The host owns all three.
    * Closing the returned handle also works during a blocked registration.
    */
  def start(
    control: StateRepository[[A] =>> A],
    settings: Settings,
    timer: InMemoryLease.Timer,
    worker: ExecutionContext,
    instance: InstanceId = InstanceId(UUID.randomUUID()),
    nanoTime: () => Long = () => System.nanoTime(),
    metrics: StorageMetrics = spoonbill.Metrics.storage
  ): RemoteLease = install(control, settings, timer, worker, instance, nanoTime, metrics)(identity)

  /** Finish wiring the service before registration can fail or a tick
    * can reach either supervisor. A failed build never registers.
    */
  private[ownership] def install[A](
    control: StateRepository[[B] =>> B],
    settings: Settings,
    timer: InMemoryLease.Timer,
    worker: ExecutionContext,
    instance: InstanceId,
    nanoTime: () => Long,
    metrics: StorageMetrics = spoonbill.Metrics.storage
  )(build: RemoteLease => A): A = {
    require(control != null && settings != null && timer != null && worker != null)
    require(instance != null && nanoTime != null && metrics != null)
    require((worker ne ExecutionContext.parasitic) && (worker ne ExecutionContext.global))
    val handle = new RemoteLease(control, settings, timer, worker, nanoTime, metrics)
    try {
      val service = build(handle)
      handle.begin(instance)
      service
    } catch {
      case error: Throwable =>
        // The caller has no handle on failure. Preserve a timer cleanup
        // failure on the exception it receives, just as on termination.
        InMemoryLease.cleanupAfter(error)(handle.invalidate(error))
        throw error
    }
  }
}

/** A terminal handle for one epoch. Only the reserved worker performs
  * blocking operations. Neither a timer tick nor local shutdown waits for it.
  */
private[spoonbill] final class RemoteLease private (
  control: StateRepository[[A] =>> A],
  settings: RemoteLease.Settings,
  timer: InMemoryLease.Timer,
  worker: ExecutionContext,
  nanoTime: () => Long,
  private[ownership] val metrics: StorageMetrics
) extends AutoCloseable {
  import RemoteLeaseMachine.*

  private val budget = settings.budget(control.limits.leaseFor)
  private[ownership] val period: Millis = settings.period
  private val ready = Promise[Lease]()
  private val done = Promise[Unit]()
  private val lock = new Object
  private var state: State = State.Initial
  private var managers = Set.empty[RemoteStateManager[?]]
  private var recentFailures = Vector.empty[Throwable]
  private var supervisor = Option.empty[RemoteLease.Supervisor]
  private var renders = Option.empty[RemoteLease.Renders]
  private var reserved = List(worker)

  // Install before dispatch. A tick inside every sees Initial and has no work.
  private val unschedule = timer.every(settings.period)(() => {
    if (lock.synchronized(state != State.Initial)) dispatch(Event.Tick)
  })

  /** Historical startup outcome. Recheck current before serving, even on success. */
  def registration: Future[Lease] = ready.future
  /** Normal close succeeds. Expiry, rejection and backend failures fail this signal. */
  def termination: Future[Unit] = done.future

  private def begin(instance: InstanceId): Unit = dispatch(Event.Start(instance))
  def current: Option[Lease] = advance(Event.Check).state.current
  def close(): Unit = { advance(Event.Close); () }

  private[ownership] def supervise(
    owner: RemoteLease.Supervisor, acquire: ExecutionContext, release: ExecutionContext
  ): Unit = lock.synchronized {
    require(supervisor.isEmpty && state != State.Stopped, "One ownership supervisor per live epoch")
    reserve(acquire, release)
    supervisor = Some(owner)
  }

  private[ownership] def superviseRenders(
    owner: RemoteLease.Renders, render: ExecutionContext, cleanup: ExecutionContext
  ): Unit = lock.synchronized {
    require(renders.isEmpty && state != State.Stopped, "One render supervisor per live epoch")
    reserve(render, cleanup)
    renders = Some(owner)
  }

  private def reserve(first: ExecutionContext, second: ExecutionContext): Unit = {
    require(!reserved.exists(w => (w eq first) || (w eq second)), "Keep lease, view and render workers separate")
    reserved = first :: second :: reserved
  }

  // Serialize ownership transitions with the clock sample, deadline
  // checks and renewal. The caller interprets any work after returning.
  private[ownership] def within[A](
    update: (Lease, Long) => A, recordFailure: () => Unit = () => ()
  ): Option[A] = {
    var result = Option.empty[A]
    advance(Event.Check, update = (lease, now) => result = Some(update(lease, now)), recordFailure = recordFailure)
    result
  }

  private[ownership] def invalidate(error: Throwable): Unit = { advance(Event.Close, Some(error)); () }

  // The lease holds a strong reference to the cell and its cached page.
  // Retire the cell when release starts, even if the storage call never returns.
  private[ownership] def track(cell: RemoteStateManager[?]): Unit = {
    val accepted = within { (lease, _) =>
      if (lease != cell.owner.lease) false
      else { managers += cell; true }
    }
    if (!accepted.contains(true)) cell.retire()
  }

  private[ownership] def tracks(cell: RemoteStateManager[?]): Boolean =
    within((_, _) => managers.contains(cell)).contains(true)

  // A local projection may change only while its exact cell is tracked.
  // Never run a codec, user callback or storage operation under this lock.
  private[ownership] def whileTracked[A](cell: RemoteStateManager[?])(operation: => A): A =
    within((_, _) => Option.when(managers.contains(cell))(attempt(operation))).flatten
      .getOrElse(throw new StateRepository.Rejected(metrics.rejected(Rejection.Lost))).get

  private[ownership] def forget(cell: RemoteStateManager[?]): Unit =
    lock.synchronized { managers -= cell }

  private def attempt[A](body: => A): Try[A] =
    try Success(body)
    catch {
      case error: InterruptedException =>
        Thread.currentThread().interrupt()
        Failure(error)
      case NonFatal(error) => Failure(error)
    }

  private def dispatch(event: Event): Unit = {
    advance(event).action match {
      case Action.Run(request) =>
        attempt(worker.execute(() => execute(request))).failed.foreach {
          case error: RejectedExecutionException =>
            metrics.capacityRefused()
            advance(Event.Failed(request, transient = false), Some(error))
          case error => advance(Event.Close, Some(error), failedControl = Some(request))
        }
      case _ => ()
    }
  }

  // Check again on the worker, including after a queue delay and before
  // committing an admission that arrived just as the old budget ran out.
  @tailrec private def execute(work: Request): Unit =
    if (advance(Event.Check).state.awaiting(work)) {
      val reply = attempt(work.id match {
        case None     => Event.Admitted(work, metrics.admitted(control.admit(work.command)))
        case Some(id) => Event.Answered(work, metrics.result(metrics.submitted(control.commit(id))))
      })
      val decision = reply match {
        case Success(event) => advance(event)
        case Failure(error: InterruptedException) => advance(Event.Close, Some(error), failedControl = Some(work))
        case Failure(error: StateRepository.CallFailure) if error.invalidatesLease =>
          advance(Event.Close, Some(error), failedControl = Some(work))
        case Failure(error) =>
          val transient = error match {
            case failure: StateRepository.CallFailure => failure.retryableBeforeSubmission
            case _ => false
          }
          advance(Event.Failed(work, transient), Some(error))
      }
      decision.action match {
        case Action.Run(next) => execute(next)
        case _                => ()
      }
    }

  // Sample under the lock so a thread resuming after a pause cannot
  // publish an earlier clock reading. Detach all cells in the same step.
  @tailrec private def advance(
    event: Event, failure: Option[Throwable] = None, update: (Lease, Long) => Unit = (_, _) => (),
    recordFailure: () => Unit = () => (), failedControl: Option[Request] = None
  ): Step = {
    var cleanup = List.empty[() => Unit]
    val (decision, detached, starting, cause, failures) = lock.synchronized {
      val sample = if (state == State.Stopped || event == Event.Close) Success(0L) else attempt(nanoTime())
      val starting = state.current.isEmpty
      val (step, error) = sample match {
        case Success(now) =>
          val step = RemoteLeaseMachine.step(state, event, now, budget)
          // Observe the renewal decision before a view deadline can stop
          // the epoch. A queued renewal need not have run when a page fails.
          (state, step) match {
            case (State.Running(_, Some(_), _), Step(_, Action.Stop(Some(_)))) => metrics.renewalFailed()
            case (State.Running(_, Some(_), Some(_)), Step(_, Action.Stop(None)))
                if failedControl.exists(state.awaiting) => metrics.renewalFailed()
            case (State.Running(_, Some(_), Some(_)), Step(State.Running(_, _, None), Action.Ignore)) =>
              metrics.renewalFailed()
            case _ => ()
          }
          if (step.state.current.isEmpty) (step, failure)
          else {
            // A failed call can itself discover a deadline. Record only
            // diagnostics before the check, never accept a late outcome.
            recordFailure()
            supervisor.map(_.check(now, event == Event.Tick)).getOrElse(Right(Nil)) match {
              case Left(problem) => (RemoteLeaseMachine.lost, Some(problem))
              case Right(actions) =>
                cleanup = actions ::: renders.fold(List.empty[() => Unit])(_.check(now, event == Event.Tick))
                if (cleanup.isEmpty) step.state.current.foreach(update(_, now))
                (step, failure)
            }
          }
        case Failure(problem) => (RemoteLeaseMachine.step(state, Event.Close, 0, budget), Some(problem))
      }
      state = step.state
      // Bound the diagnostic history during a long outage. A confirmed
      // grant clears it, so unrelated failures cannot taint a later expiry.
      val history = error.fold(recentFailures)(e => (recentFailures.filterNot(_ eq e) :+ e).takeRight(2))
      step.action match {
        case Action.Registered(_) | Action.Renewed | Action.Stop(_) => recentFailures = Vector.empty
        case _ if state != State.Stopped => recentFailures = history
        case _ => ()
      }
      val cells = if (state == State.Stopped) {
        val pending = managers
        managers = Set.empty
        pending
      } else Set.empty[RemoteStateManager[?]]
      (step, cells, starting, error, history)
    }
    cleanup.foreach(_())
    // Expiring another slot may have consumed this caller's budget or
    // stopped the epoch. Recheck before performing its update exactly once.
    if (cleanup.nonEmpty && event == Event.Check) advance(event, failure, update, recordFailure)
    else {
      notifyDecision(decision, detached, starting, cause, failures)
      decision
    }
  }

  private def notifyDecision(
    decision: Step, detached: Set[RemoteStateManager[?]], starting: Boolean,
    cause: Option[Throwable], failures: Vector[Throwable]
  ): Unit =
    decision.action match {
      case Action.Registered(lease) =>
        ExecutionContext.global.execute(() => ready.trySuccess(lease))
      case Action.Stop(reason) =>
        detached.foreach(_.retire())
        supervisor.foreach(_.stopped())
        renders.foreach(_.stopped())
        val cancelled = attempt(unschedule())
        // A failed call can itself be the first observation of expiry.
        // Preserve Lost as the outcome and the last call as its cause.
        val terminal = reason match {
          case Some(value) if !starting || cause.isEmpty =>
            val refusal = new StateRepository.Rejected(value)
            failures.lastOption.foreach(refusal.initCause)
            Some(refusal)
          case _ => cause
        }
        val outcome = terminal match {
          case Some(error) =>
            failures.foreach(other => if ((other ne error) && (other ne error.getCause)) error.addSuppressed(other))
            cancelled.failed.foreach(other => if (other ne error) error.addSuppressed(other))
            Failure(error)
          case None => cancelled
        }
        // A confirmed registration owns its signal even if close runs
        // before the asynchronous delivery. Neither callback runs here.
        if (starting) ExecutionContext.global.execute(() =>
          ready.failure(outcome.failed.getOrElse(new StateRepository.Rejected(Rejection.Lost)))
        )
        ExecutionContext.global.execute(() => done.complete(outcome))
      case _ => ()
    }
}
