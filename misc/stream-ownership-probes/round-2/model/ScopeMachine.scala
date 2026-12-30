package spoonbill.effect.proposal

/** One scope owns admission, its outstanding obligations and its exit.
  * Handles, callbacks and native cancellation tokens stay in the interpreter.
  */
object ScopeMachine {
  final class Owner // Fresh per scope, supplied at creation.
  final class Cause // Opaque identity of a failure.
  final case class Id private[ScopeMachine] (owner: Owner, ordinal: BigInt)
  final case class Work private[ScopeMachine] (key: Id, uses: Set[Id])

  enum Exit {
    case Completed, Canceled
    case Failed(cause: Cause)
  }

  type Abnormal = Exit.Canceled.type | Exit.Failed

  final case class Outcome(exit: Exit, cleanupError: Option[Cause] = None) {
    def succeeded: Boolean = exit == Exit.Completed && cleanupError.isEmpty
  }

  private enum Member { case Opening, Live, Draining, Releasing }
  private enum Link { case Unlinked, Linked }
  private enum Phase {
    case Open
    case Stopping(exit: Exit, cleanup: Option[Cause], pendingSignals: Set[Id])
  }
  sealed trait State
  private final case class Active(
    next: Id, members: Map[Id, Member], work: Map[Work, Link], phase: Phase
  ) extends State
  private final case class Closed(result: Outcome) extends State

  enum Event {
    case Reserve
    case Acquired(id: Id)
    case Aborted(id: Id, why: Abnormal, rollbackError: Option[Cause] = None)
    case End(id: Id)
    case Interrupted(id: Id, error: Option[Cause] = None)
    case Released(id: Id, error: Option[Cause])
    case Enter(uses: Set[Id])
    case Attached(work: Work)
    case Exited(work: Work, result: Outcome)
    case Finish(exit: Exit)
  }

  enum Command {
    case Acquire(id: Id)
    case Admit(id: Id)
    case StopOpening(id: Id)
    case Interrupt(id: Id)
    case Release(id: Id)
    case Retired(id: Id)
    case Run(work: Work)
    case Cancel(work: Work)
    case Stopped(exit: Exit)
    case Notify(outcome: Outcome)
    case Report(error: Cause)
    case Refuse
  }

  import Event.*, Command.*, Member.*, Phase.*, Link.*
  type Decision = (State, Set[Command])
  def initial(owner: Owner): State = Active(Id(owner, 0), Map.empty, Map.empty, Open)

  def outcome(state: State): Option[Outcome] = state match {
    case Closed(result) => Some(result)
    case _              => None
  }

  def accepting(state: State): Boolean = state match {
    case a: Active => a.phase == Open
    case _         => false
  }

  def permits(state: State, id: Id): Boolean = state match {
    case a: Active => a.phase == Open && a.members.get(id).contains(Live)
    case _         => false
  }

  def step(state: State, event: Event): Decision = state match {
    case a: Active => event match {
      case Reserve if a.phase == Open =>
        (a.copy(next = successor(a), members = a.members.updated(a.next, Opening)), Set(Acquire(a.next)))
      case Acquired(id) if a.members.get(id).contains(Opening) =>
        if (a.phase == Open) (update(a, id, Live), Set(Admit(id)))
        else settle(update(a, id, Draining)) // The opening hook may still be running.
      case Aborted(id, why, error) if a.members.get(id).contains(Opening) =>
        val remaining = a.copy(members = a.members - id)
        if (a.phase == Open) stop(remaining, why, error)
        else settle(remaining, reportFailure(why), error)
      case End(id) if permits(a, id) =>
        settle(update(a, id, Draining))
      case Interrupted(id, error) => a.phase match {
        case Stopping(exit, first, signals) if signals(id) =>
          settle(a.copy(phase = Stopping(exit, first, signals - id)), cleanup = error)
        case _ => (a, Set.empty)
      }
      case Released(id, error) if a.members.get(id).contains(Releasing) =>
        val remaining = a.copy(members = a.members - id)
        (a.phase, error) match {
          case (Open, None)    => (remaining, Set(Retired(id)))
          case (Open, Some(e)) => stop(remaining, Exit.Failed(e), Some(e))
          case _               => settle(remaining, cleanup = error)
        }

      // Register before invoking user code. The cancel token may arrive
      // later, even after stop. Some backends can never supply one.
      case Enter(uses) if a.phase == Open && uses.forall(permits(a, _)) =>
        val work = Work(a.next, uses)
        (a.copy(next = successor(a), work = a.work.updated(work, Unlinked)), Set(Run(work)))
      case Attached(w) if a.work.get(w).contains(Unlinked) =>
        (a.copy(work = a.work.updated(w, Linked)), if (a.phase == Open) Set.empty else Set(Cancel(w)))
      case Exited(w, result) if a.work.contains(w) =>
        val remaining = a.copy(work = a.work - w)
        if (result.succeeded) settle(remaining)
        else if (a.phase == Open) {
          val reason = result.exit match {
            case Exit.Completed => result.cleanupError.fold[Exit](Exit.Completed)(Exit.Failed.apply)
            case other          => other
          }
          stop(remaining, reason, result.cleanupError)
        } else {
          val secondary = reportFailure(result.exit) -- result.cleanupError.map(Report.apply)
          settle(remaining, secondary, result.cleanupError)
        }

      case Finish(exit) if a.phase == Open => stop(a, exit)
      case _ => ignored(a, event)
    }
    case _: Closed => ignored(state, event)
  }

  private def successor(a: Active): Id = Id(a.next.owner, a.next.ordinal + 1)
  private def update(a: Active, id: Id, phase: Member): Active = a.copy(members = a.members.updated(id, phase))
  private def ignored(state: State, event: Event): Decision = event match {
    case Reserve | Enter(_) => (state, Set(Refuse))
    case _                  => (state, Set.empty)
  }
  private def reportFailure(exit: Exit): Set[Command] = exit match {
    case Exit.Failed(e) => Set(Report(e))
    case _              => Set.empty
  }

  /** Send all stop signals together. No finalizer is entered in this step.
    * The Stopped decision settles every still-pending demand in this commit.
    */
  private def stop(a: Active, exit: Exit, cleanup: Option[Cause] = None): Decision = {
    val signals = a.members.iterator.collect {
      case (id, Opening)         => id -> StopOpening(id)
      case (id, Live | Draining) => id -> Interrupt(id)
    }.toMap
    val cancels = a.work.iterator.collect { case (w, Linked) => Cancel(w) }
    val members = a.members.map {
      case (id, Live) => id -> Draining
      case other      => other
    }
    val phase = Stopping(exit, cleanup, signals.keySet)
    val actions = Set[Command](Stopped(exit)) ++ signals.valuesIterator ++ cancels
    settle(a.copy(phase = phase, members = members), actions)
  }

  /** Each input waits only for work that uses it. No independent busy count.
    * Scanning here keeps the reference decision independent of any runtime index.
    */
  private def settle(a: Active, commands: Set[Command] = Set.empty, cleanup: Option[Cause] = None): Decision = {
    val (phase, notices) = (a.phase, cleanup) match {
      case (Stopping(exit, None, pending), Some(_)) => (Stopping(exit, cleanup, pending), commands)
      case (Stopping(_, Some(_), _), Some(err))     => (a.phase, commands + Report(err))
      case _                                         => (a.phase, commands)
    }
    phase match {
      case Stopping(exit, first, pending) if pending.isEmpty && a.members.isEmpty && a.work.isEmpty =>
        val result = Outcome(exit, first)
        (Closed(result), notices + Notify(result))
      case _ =>
        val signals = phase match {
          case Stopping(_, _, pending) => pending
          case Open                    => Set.empty[Id]
        }
        val ready = a.members.iterator.collect {
          case (id, Draining) if !signals(id) && !a.work.keysIterator.exists(_.uses(id)) => id
        }.toSet
        val members = a.members ++ ready.iterator.map(_ -> Releasing)
        (a.copy(phase = phase, members = members), notices ++ ready.iterator.map(Release.apply))
    }
  }
}
