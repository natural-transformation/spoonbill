package spoonbill.state.ownership

import java.util.UUID
import scala.annotation.tailrec
import scala.concurrent.{ExecutionContext, Future, Promise}
import scala.util.{Failure, Success, Try}
import scala.util.control.NonFatal
import StorageProtocol.*

private[spoonbill] object RemoteLease {
  final case class Settings(period: Millis, margin: Millis) {
    require(period != null && margin != null)

    private[ownership] def budget(leaseFor: Millis): Long = {
      val millis = leaseFor.value - margin.value
      require(period.value < millis, "Allow time to renew before the local lease deadline")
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
    nanoTime: () => Long = () => System.nanoTime()
  ): RemoteLease = {
    require(control != null && settings != null && timer != null && worker != null)
    require(instance != null && nanoTime != null)
    require((worker ne ExecutionContext.parasitic) && (worker ne ExecutionContext.global))
    val handle = new RemoteLease(control, settings, timer, worker, nanoTime)
    handle.begin(instance)
    handle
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
  nanoTime: () => Long
) extends AutoCloseable {
  import RemoteLeaseMachine.*

  private val budget = settings.budget(control.limits.leaseFor)
  private val ready = Promise[Lease]()
  private val done = Promise[Unit]()
  private val lock = new Object
  private var state: State = State.Initial
  private var managers = Set.empty[RemoteStateManager[?]]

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

  private[ownership] def track(cell: RemoteStateManager[?]): Unit = {
    val accepted = current.contains(cell.owner.lease) && lock.synchronized {
      if (!state.current.contains(cell.owner.lease)) false
      else { managers += cell; true }
    }
    if (!accepted) cell.retire()
  }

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

  private def dispatch(event: Event): Unit = advance(event).action match {
    case Action.Run(request) =>
      attempt(worker.execute(() => execute(request))).failed.foreach(error => advance(Event.Close, Some(error)))
    case _ => ()
  }

  // Check again on the worker, including after a queue delay and before
  // committing an admission that arrived just as the old budget ran out.
  @tailrec private def execute(work: Request): Unit =
    if (advance(Event.Check).state.awaiting(work)) {
      val reply = attempt(work.id match {
        case None     => Event.Admitted(work, control.admit(work.command))
        case Some(id) => Event.Answered(work, control.commit(id))
      })
      val decision = reply match {
        case Success(event) => advance(event)
        case Failure(error: InterruptedException) => advance(Event.Close, Some(error))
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
  private def advance(event: Event, failure: Option[Throwable] = None): Step = {
    val (decision, detached, starting, cause) = lock.synchronized {
      val sample = if (state == State.Stopped || event == Event.Close) Success(0L) else attempt(nanoTime())
      val starting = state.current.isEmpty
      val (step, error) = sample match {
        case Success(now) => (RemoteLeaseMachine.step(state, event, now, budget), failure)
        case Failure(problem) => (RemoteLeaseMachine.step(state, Event.Close, 0, budget), Some(problem))
      }
      state = step.state
      val cells = if (state == State.Stopped) {
        val pending = managers
        managers = Set.empty
        pending
      } else Set.empty[RemoteStateManager[?]]
      (step, cells, starting, error)
    }
    decision.action match {
      case Action.Registered(lease) =>
        ExecutionContext.global.execute(() => ready.trySuccess(lease))
      case Action.Stop(reason) =>
        detached.foreach(_.retire())
        val cancelled = attempt(unschedule())
        val outcome = cause.orElse(reason.map(new StateRepository.Rejected(_))) match {
          case Some(error) =>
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
    decision
  }
}
