package spoonbill.effect.scoped

/** One scope owns admission, its outstanding obligations and its exit.
  * Handles, callbacks and native cancellation tokens stay in the interpreter.
  */
private[spoonbill] object ScopeMachine {
  final class Owner // Fresh per scope, supplied at creation.
  class Cause // One occurrence, preserved when that failure propagates.
  final case class Id private[ScopeMachine] (owner: Owner, ordinal: BigInt)
  enum Role { case Operation, Child, Revocation }
  final case class Work private[ScopeMachine] (key: Id, uses: Set[Id], role: Role)

  enum Exit {
    case Completed, Canceled
    case Failed(cause: Cause)
  }

  /** A caller gets a recoverable result. An operator has no independent
    * recipient and hands a failure to its enclosing plan in the stop commit.
    * A bracket can be several levels below the worker that executes it.
    */
  enum Parent[+A, +R] {
    case Root
    case Caller(scope: A)
    case Enclosing(scope: A, worker: A)
    case Exchange(receipt: R)

    def recipient: Option[A] = this match {
      case Caller(scope) => Some(scope)
      case _             => None
    }
    def enclosing: Option[A] = this match {
      case Enclosing(scope, _) => Some(scope)
      case _                   => None
    }
    def forwards(exit: Exit): Option[A] = exit match {
      case Exit.Failed(_) => enclosing
      case _              => None
    }

    /** A host receipt takes responsibility for the whole outcome. The
      * parent retains only its obligation to stop and join the child.
      */
    def linkResult(result: Outcome): Outcome = this match {
      case Exchange(_) => Outcome(Exit.Completed)
      case _ => result
    }
  }

  type Abnormal = Exit.Canceled.type | Exit.Failed

  final case class Outcome(exit: Exit, cleanupError: Option[Cause] = None) {
    def succeeded: Boolean = exit == Exit.Completed && cleanupError.isEmpty
    def primary: Option[Cause] = exit match {
      case Exit.Failed(c) => Some(c)
      case _              => None
    }
    def causes: Set[Cause] = primary.toSet ++ cleanupError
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
    case Acquired(id: Id) // A completed opening or a bound offer.
    case RejectedHandle(id: Id, why: Abnormal) // Handoff succeeded but the factory failed.
    case Aborted(id: Id, why: Abnormal, rollbackError: Option[Cause] = None)
    case End(id: Id)
    case Transfer(id: Id)
    case Interrupted(id: Id, error: Option[Cause] = None)
    case Released(id: Id, error: Option[Cause])
    case Enter(uses: Set[Id])
    case LinkChild(uses: Set[Id])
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
    case ChildResult(work: Work, result: Outcome)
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

  def exit(state: State): Option[Exit] = state match {
    case Active(_, _, _, Stopping(why, _, _)) => Some(why)
    case Closed(result) => Some(result.exit)
    case _ => None
  }

  private[scoped] def childCount(state: State): Int = state match {
    case a: Active => a.work.keysIterator.count(_.role == Role.Child)
    case _ => 0
  }

  def accepting(state: State): Boolean = state match {
    case a: Active => a.phase == Open
    case _         => false
  }

  def canAcquire(state: State, id: Id): Boolean = state match {
    case a: Active => a.phase == Open && a.members.get(id).contains(Opening)
    case _         => false
  }

  def permits(state: State, id: Id): Boolean = state match {
    case a: Active => a.phase == Open && a.members.get(id).contains(Live)
    case _         => false
  }

  def fresh(state: State, except: Owner): Boolean = state match {
    case Active(next, _, _, Open) => next.ordinal == 0 && (next.owner ne except)
    case _ => false
  }

  /** A failed nested opening returns to the enclosing setup, which can
    * already have a different exit. Ambiguous cleanup is never retried.
    */
  def setupFailed(state: State, why: Abnormal): Decision = exit(state) match {
    case None => step(state, Finish(why))
    case Some(primary) if primary == why => (state, Set.empty)
    case _ => (state, reportFailure(why))
  }

  def step(state: State, event: Event): Decision = state match {
    case a: Active => event match {
      case Reserve if a.phase == Open =>
        (a.copy(next = successor(a), members = a.members.updated(a.next, Opening)), Set(Acquire(a.next)))
      case Acquired(id) if a.members.get(id).contains(Opening) =>
        if (a.phase == Open) (update(a, id, Live), Set(Admit(id)))
        else settle(update(a, id, Draining), touched = Set(id)) // The opening hook may still be running.
      case RejectedHandle(id, why) if a.members.get(id).contains(Opening) =>
        if (a.phase == Open) {
          // No reader has seen it. There is no live operation to interrupt.
          val (next, commands) = stop(update(a, id, Releasing), why)
          (next, commands + Release(id))
        } else settle(update(a, id, Draining), reportFailure(why), touched = Set(id))
      case Aborted(id, why, error) if a.members.get(id).contains(Opening) =>
        val remaining = a.copy(members = a.members - id)
        if (a.phase == Open) stop(remaining, why, error)
        else settle(remaining, reportFailure(why), error)
      case End(id) if permits(a, id) =>
        settle(update(a, id, Draining), touched = Set(id))
      case Transfer(id) if permits(a, id) && a.members.size == 1 && a.work.isEmpty =>
        // The issuer retains only the right to stop this segment.
        admit(a.copy(members = Map.empty), Set.empty, Role.Revocation, Linked)
      case Interrupted(id, error) => a.phase match {
        case Stopping(exit, first, signals) if signals(id) =>
          settle(a.copy(phase = Stopping(exit, first, signals - id)), cleanup = error, touched = Set(id))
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
        admit(a, uses, Role.Operation, Unlinked)
      case LinkChild(uses) if a.phase == Open && uses.forall(permits(a, _)) =>
        // The child's stop link is installed in this commit, before publication.
        admit(a, uses, Role.Child, Linked)
      case Attached(w) if a.work.get(w).contains(Unlinked) =>
        (a.copy(work = a.work.updated(w, Linked)), if (a.phase == Open) Set.empty else Set(Cancel(w)))
      case Exited(w, result) if a.work.contains(w) =>
        val remaining = a.copy(work = a.work - w)
        w.role match {
          case Role.Revocation =>
            // A transfer receipt carries no second copy of the result.
            if (a.phase == Open) stop(remaining, Exit.Completed) else settle(remaining)
          case Role.Child =>
            // Deliver to the caller. Only its unhandled failure can end this scope.
            val answer = Set[Command](ChildResult(w, result))
            if (a.phase == Open) {
              val secondary = result.exit match {
                case Exit.Completed => Set.empty[Command]
                case other          => result.cleanupError.map(Report.apply).toSet -- reportFailure(other)
              }
              settle(remaining, answer ++ secondary, touched = w.uses)
            } else {
              // A failure visible to the child's caller already has an owner.
              // Only otherwise hidden cleanup is inherited during shutdown.
              val hidden = result.exit match {
                case Exit.Completed => None
                case other => result.cleanupError.filterNot(c => other == Exit.Failed(c))
              }
              settle(remaining, answer, hidden, w.uses)
            }
          case Role.Operation if result.succeeded =>
            settle(remaining, touched = w.uses)
          case Role.Operation if a.phase == Open =>
            val reason = result.exit match {
              case Exit.Completed => result.cleanupError.fold[Exit](Exit.Completed)(Exit.Failed.apply)
              case other          => other
            }
            stop(remaining, reason, result.cleanupError)
          case Role.Operation =>
            val secondary = reportFailure(result.exit) -- result.cleanupError.map(Report.apply)
            settle(remaining, secondary, result.cleanupError, w.uses)
        }

      case Finish(exit) if a.phase == Open => stop(a, exit)
      case _ => ignored(a, event)
    }
    case _: Closed => ignored(state, event)
  }

  private def admit(a: Active, uses: Set[Id], role: Role, link: Link): Decision = {
    val work = Work(a.next, uses, role)
    (a.copy(next = successor(a), work = a.work.updated(work, link)), Set(Run(work)))
  }

  private def successor(a: Active): Id = Id(a.next.owner, a.next.ordinal + 1)
  private def update(a: Active, id: Id, phase: Member): Active = a.copy(members = a.members.updated(id, phase))
  private def ignored(state: State, event: Event): Decision = event match {
    case Reserve | Enter(_) | LinkChild(_) | Transfer(_) => (state, Set(Refuse))
    case _                                => (state, Set.empty)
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

  /** Only a member's own end, late handoff, interrupt or final user exit
    * can enable its release. The work tickets are the only record of uses.
    */
  private def settle(
    a: Active, commands: Set[Command] = Set.empty,
    cleanup: Option[Cause] = None, touched: Set[Id] = Set.empty
  ): Decision = {
    val (phase, all) = (a.phase, cleanup) match {
      case (Stopping(exit, None, pending), Some(_)) => (Stopping(exit, cleanup, pending), commands)
      case (Stopping(_, Some(_), _), Some(err))     => (a.phase, commands + Report(err))
      case _                                         => (a.phase, commands)
    }
    val notices = phase match {
      case Stopping(exit, first, _) => all -- reportFailure(exit) -- first.map(Report.apply)
      case Open                     => all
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
        val ready = touched.filter { id =>
          a.members.get(id).contains(Draining) && !signals(id) && !a.work.keysIterator.exists(_.uses(id))
        }
        val members = a.members ++ ready.iterator.map(_ -> Releasing)
        (a.copy(phase = phase, members = members), notices ++ ready.iterator.map(Release.apply))
    }
  }
}
