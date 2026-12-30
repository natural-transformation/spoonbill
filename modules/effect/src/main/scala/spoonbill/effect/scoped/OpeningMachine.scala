package spoonbill.effect.scoped

/** A single reservation's factory. Delivery transfers custody into its
  * private handle slot. Publication still needs a successful factory exit
  * and permission from the enclosing scope.
  */
private[spoonbill] object OpeningMachine {
  import ScopeMachine.{Abnormal, Cause, Exit, Id, Event as ScopeEvent}

  enum State {
    case Ready, Creating, Held
    case RolledBack(why: Abnormal, cleanup: Option[Cause])
    case ReturnedEarly(why: Abnormal)
    // The failed worker can still return this secondary error to its caller.
    case Done(reported: Option[Cause])
  }
  enum Event {
    case Begin
    case Deposited
    case Failed(why: Abnormal, rollback: Option[Cause] = None)
    case Returned(exit: Exit)
  }
  enum Command {
    case Create, Refuse, Hold, Wait, Ignore
    case Stop(why: Abnormal)
    case Resolve(event: ScopeEvent, secondary: Option[Cause])
  }

  import State.*, Event.*, Command.*
  type Decision = (State, Command)

  /** Invalid is the failure identity for a factory that returned successfully
    * without completing a handoff. Supply it once per reservation.
    */
  def step(scope: ScopeMachine.State, id: Id, invalid: Cause, state: State, event: Event): Decision = {
    def failure(exit: Exit): Abnormal = exit match {
      case Exit.Completed if !ScopeMachine.canAcquire(scope, id) => Exit.Canceled
      case Exit.Completed   => Exit.Failed(invalid)
      case Exit.Canceled    => Exit.Canceled
      case why: Exit.Failed => why
    }
    def resolve(result: ScopeEvent, other: Option[Cause] = None): Decision =
      (Done(other), Resolve(result, other))

    // The creation and factory can fail independently. Preserve the first
    // cause and the rollback result without reporting a propagated error.
    def abort(first: Abnormal, cleanup: Option[Cause], last: Exit): Decision = {
      val other = last match {
        case Exit.Failed(c) if last != first && !cleanup.contains(c) => Some(c)
        case _ => None
      }
      resolve(ScopeEvent.Aborted(id, first, cleanup), other)
    }

    (state, event) match {
      case (Ready, Begin) if ScopeMachine.canAcquire(scope, id) => (Creating, Create)
      case (_, Begin) => (state, Refuse)
      case (Ready, Returned(exit)) => resolve(ScopeEvent.Aborted(id, failure(exit)))
      case (Creating, Deposited) => (Held, Hold)
      case (Creating, Failed(why, rollback)) => (RolledBack(why, rollback), Wait)
      case (RolledBack(why, cleanup), Returned(exit)) => abort(why, cleanup, exit)
      case (Held, Returned(Exit.Completed)) => resolve(ScopeEvent.Acquired(id))
      case (Held, Returned(exit)) => resolve(ScopeEvent.RejectedHandle(id, failure(exit)))

      // Stop with the factory's cause now so the setup hook can wake a
      // detached creator. Keep its reservation through deposit or rollback.
      case (Creating, Returned(exit)) =>
        val why = failure(exit)
        (ReturnedEarly(why), Stop(why))
      case (ReturnedEarly(why), Deposited) => resolve(ScopeEvent.RejectedHandle(id, why))
      case (ReturnedEarly(why), Failed(error, rollback)) => abort(why, rollback, error)
      case _ => (state, Ignore)
    }
  }
}
