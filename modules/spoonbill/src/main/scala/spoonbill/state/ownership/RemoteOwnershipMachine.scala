package spoonbill.state.ownership

import StorageProtocol.*

/** One obligation, from before admission through proof of release. The
  * interpreter charges all requests in a phase to its original deadline.
  */
private[ownership] object RemoteOwnershipMachine {
  type Acquire = Command.Claim | Command.Recover | Command.AcquireGuarded
  type Change = Acquire | Command.Release

  enum Call {
    case Admit(command: Change)
    case Commit(command: Change, id: OperationId)
    case Cancel(command: Acquire, id: OperationId)
    case Verify(claim: Result.Claimed, policy: Retention)

    def releasing: Boolean = this match {
      case Admit(_: Command.Release) | Commit(_: Command.Release, _) => true
      case _ => false
    }
  }

  // Keep the immediate retry on its running worker. Once a submitted
  // commit has to wait, resolve it independently of fresh admissions.
  final case class Request(call: Call, retried: Boolean = false, resolving: Boolean = false) {
    def cleanup: Boolean = resolving || call.releasing || call.isInstanceOf[Call.Cancel]
  }

  enum Schedule {
    case Now, Tick, CleanupWorker
  }

  enum Reply {
    case Admitted(answer: Either[Rejection, OperationId])
    case Answered(result: Result)
    case Checked(result: ReadResult)
    case Failed(transient: Boolean)
    case Refused
  }

  enum Action {
    case Ignore, Settled, Fail, Fence
    case Refuse(reason: Rejection)
    case Offer(claim: Result.Claimed)
    case Run(request: Request)
    case FailAndRelease(request: Request)
  }

  final case class Step(state: State, action: Action = Action.Ignore)

  import Call.*
  import Reply.*
  import State.*

  private def run(request: Request, racing: Option[Request] = None): Step =
    Step(Waiting(request, racing), Action.Run(request))
  private def release(owner: Owner, retention: Retention): Step =
    run(Request(Admit(Command.Release(owner, retention))))
  private def refuse(reason: Rejection): Step = Step(Closed, Action.Refuse(reason))
  private val invalid = Step(Closed, Action.Fence)

  enum State {
    case Empty, Closed
    // Admission alone cannot acquire a page. Arm the unresolved interval
    // only at the last authority check before the first commit call.
    case Prepared(request: Request)
    // A cancelled caller can settle a submitted acquisition on the release
    // worker while its original commit is blocked. Either answer can win.
    case Waiting(request: Request, racing: Option[Request] = None, schedule: Schedule = Schedule.Now)
    case Ready(claim: Result.Claimed)
    case Live(owner: Owner)

    def begin(command: Acquire, full: Boolean, occupied: Boolean): Step = this match {
      case Empty if occupied => refuse(Rejection.AlreadyOwned)
      case Empty if full     => refuse(Rejection.Capacity)
      case Empty             => run(Request(Admit(command)))
      case _                 => Step(this, Action.Refuse(Rejection.Cancelled))
    }

    def awaiting(work: Request): Boolean = this match {
      case Waiting(current, _, Schedule.Now) => current eq work
      case _ => false
    }

    def start(work: Request, roomForRetry: Boolean): Step = this match {
      case Prepared(current) if current eq work =>
        if (roomForRetry) run(work) else refuse(Rejection.Capacity)
      case _ if awaiting(work) => Step(this, Action.Run(work))
      case _ => Step(this)
    }

    /** Only called while the acquisition deadline is active. A slow
      * verification or handoff already has a token we can release.
      */
    def expire(policy: Retention): Step = this match {
      case Prepared(_) | Waiting(Request(Admit(_: Acquire), _, _), _, _) => refuse(Rejection.Capacity)
      case Waiting(Request(Verify(claim, _), _, _), _, _) => release(claim.owner, policy)
      case Ready(claim) => release(claim.owner, policy)
      case _ => invalid
    }

    def retry: Step = this match {
      case Waiting(work, racing, Schedule.Tick | Schedule.CleanupWorker) => run(work, racing)
      case _ => Step(this)
    }

    def finish(policy: Retention): Step = this match {
      case Empty => Step(Closed)
      case Prepared(_) | Waiting(Request(Admit(_: Acquire), _, _), _, _) => refuse(Rejection.Cancelled)
      case Waiting(work @ Request(Commit(command: Acquire, id), _, _), _, _) =>
        run(Request(Cancel(command, id)), Some(work))
      case Waiting(Request(Verify(claim, _), _, _), _, _) => release(claim.owner, policy)
      case Ready(claim) => release(claim.owner, policy)
      case Live(owner)  => release(owner, policy)
      case _            => Step(this)
    }

    def accept(work: Request, reply: Reply): Step = this match {
      case waiting: Waiting if awaiting(work) => decide(waiting, reply)
      case Waiting(Request(Cancel(command, id), _, _), Some(original), _) if original eq work =>
        reply match {
          case Answered(result) if result != Result.Unknown && result != Result.Pending =>
            acquired(command, id, result, cancelled = true)
          case _ => Step(this)
        }
      case _ => Step(this)
    }
  }

  private def acquired(command: Acquire, id: OperationId, result: Result, cancelled: Boolean): Step = {
    val (lease, page, policy) = command match {
      case Command.Claim(lease, page, policy)      => (lease, page, policy)
      case Command.Recover(lease, page, policy, _) => (lease, page, policy)
      case Command.AcquireGuarded(lease, page, _, policy, _) => (lease, page, policy)
    }
    def expected(revision: Long): Boolean = command match {
      case Command.AcquireGuarded(_, _, GuardedSource.Initial, _, _) => revision == 1
      case Command.AcquireGuarded(_, _, GuardedSource.Recovery(prior), _, _) =>
        prior > 0 && prior < Long.MaxValue && revision == prior + 1
      case _ => revision > 0
    }
    result match {
      case claim @ Result.Claimed(owner, revision) if expected(revision) && owner == Owner(page, lease, id.value) =>
        if (cancelled) release(owner, policy) else run(Request(Verify(claim, policy)))
      case Result.Rejected(Rejection.Lost) => invalid // Acquisition loses only on epoch loss.
      case Result.Rejected(reason) if reason != null => refuse(reason)
      case _ => invalid
    }
  }

  private def decide(waiting: Waiting, reply: Reply): Step = {
    val work = waiting.request
    def later(call: Call = work.call, schedule: Schedule = Schedule.Tick): Step = {
      val next = Request(call, resolving = call.isInstanceOf[Commit])
      Step(Waiting(next, waiting.racing, schedule))
    }
    def retry: Step = run(work.copy(retried = true), waiting.racing)
    (work.call, reply) match {
      case (Admit(command), Admitted(Right(id))) if id != null =>
        val (lease, previous) = command match {
          case Command.Claim(lease, _, _)      => (lease, lease.epoch)
          case Command.Recover(lease, _, _, _) => (lease, lease.epoch)
          case Command.AcquireGuarded(lease, _, _, _, _) => (lease, lease.epoch)
          case Command.Release(owner, _)      => (owner.lease, owner.acquisition)
        }
        if (id.store != lease.store || id.value <= previous) invalid
        else {
          val next = Request(Commit(command, id))
          if (next.call.releasing) run(next) else Step(Prepared(next), Action.Run(next))
        }
      case (Admit(_: Command.Release), Admitted(Left(Rejection.Capacity))) => later()
      case (Admit(_: Acquire), Admitted(Left(reason))) if reason != null => refuse(reason)
      case (Admit(_: Acquire), Refused) => refuse(Rejection.Capacity)
      // Only unguarded recovery binds a revision at admission. A guarded
      // retry carries the original source observed before authorization.
      case (Admit(_: Command.Claim | _: Command.AcquireGuarded), Failed(true)) if !work.retried => retry
      case (Admit(_: Acquire), Failed(_)) => Step(Closed, Action.Fail)
      case (Verify(claim, policy), Failed(transient)) =>
        if (transient && !work.retried) retry
        else {
          val cleanup = Request(Admit(Command.Release(claim.owner, policy)))
          Step(Waiting(cleanup), Action.FailAndRelease(cleanup))
        }
      case (_, Refused) if work.cleanup => later(schedule = Schedule.CleanupWorker)
      case (_, Refused) => later()
      case (_, Failed(transient)) =>
        if (!work.retried && (transient || work.call.isInstanceOf[Commit])) retry else later()
      case (_: Commit | _: Cancel, Answered(Result.Unknown | Result.Pending)) => later()
      case (Commit(command: Acquire, id), Answered(result)) => acquired(command, id, result, cancelled = false)
      case (Cancel(command, id), Answered(result)) => acquired(command, id, result, cancelled = true)
      case (Verify(claim, _), Checked(ReadResult.Unchanged(revision))) if revision == claim.revision =>
        Step(Ready(claim), Action.Offer(claim))
      case (Verify(claim, _), Checked(ReadResult.Snapshot(revision, nodes)))
          if revision == claim.revision && nodes != null => Step(Ready(claim), Action.Offer(claim))
      case (Verify(_, _), Checked(ReadResult.Lost)) => refuse(Rejection.Lost)
      case (Commit(_: Command.Release, _), Answered(Result.Released | Result.Rejected(Rejection.Lost))) =>
        Step(Closed, Action.Settled)
      case (Commit(command: Command.Release, _),
            Answered(Result.Rejected(Rejection.Expired | Rejection.Cancelled | Rejection.Capacity))) =>
        // The store proved this command did not apply. The owner still needs release.
        later(Admit(command))
      case _ => invalid
    }
  }
}
