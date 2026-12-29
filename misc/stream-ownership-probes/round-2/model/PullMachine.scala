package spoonbill.effect.proposal

/** State of one cursor. A demand survives any number of skipped inputs.
  * The scope decides admission and the winning exit. The cursor alone
  * decides which reader, if any, must receive a reply.
  */
object PullMachine {
  import ScopeMachine.{Command as ScopeCommand, Exit, Id}

  final class Demand
  final class Turn

  enum State {
    case Idle, Exhausted
    case Pending(demand: Demand, turn: Turn)
    case Ending(demand: Demand)
  }
  enum Event {
    case Begin(demand: Demand, first: Turn)
    case Skip(turn: Turn, next: Turn)
    case Value(turn: Turn)
    case Eof(turn: Turn)
    case Failed(turn: Turn, cause: ScopeMachine.Cause)
    case Interrupted(demand: Demand)
  }
  enum Command {
    case Read, Busy, Retire, Refuse, Ignore
    case Deliver(demand: Demand)
    case DeliverEnd(demand: Demand)
    case StopScope(exit: ScopeMachine.Abnormal)
    case Settle(demand: Demand, why: ScopeMachine.Abnormal)
  }

  import State.*, Event.*, Command.*
  type Decision = (State, Command)

  def step(scope: ScopeMachine.State, id: Id, state: State, event: Event): Decision =
    if (!ScopeMachine.accepting(scope)) event match {
      case Begin(_, _) => (state, Refuse)
      case _           => (state, Ignore)
    }
    else (state, event) match {
      case (Exhausted, Begin(d, _))                 => (Exhausted, DeliverEnd(d))
      case (Ending(_), Begin(_, _))                 => (state, Busy)
      case (Ending(d), Interrupted(k)) if d eq k    => (state, StopScope(Exit.Canceled))
      case (_, Begin(_, _)) if !ScopeMachine.permits(scope, id) => (state, Refuse)
      case _ if !ScopeMachine.permits(scope, id) => (state, Ignore)
      case (Idle, Begin(d, t))                     => (Pending(d, t), Read)
      case (Pending(_, _), Begin(_, _))            => (state, Busy)
      case (Pending(d, t), Skip(k, next)) if t eq k => (Pending(d, next), Read)
      case (Pending(d, t), Value(k)) if t eq k      => (Idle, Deliver(d))
      case (Pending(d, t), Eof(k)) if t eq k        => (Ending(d), Retire)
      // Keep the initiating demand until the same commit applies Stopped.
      case (Pending(_, t), Failed(k, e)) if t eq k  => (state, StopScope(Exit.Failed(e)))
      case (Pending(d, _), Interrupted(k)) if d eq k => (state, StopScope(Exit.Canceled))
      case _ => (state, Ignore)
    }

  /** Route the scope's decision in the same commit, before any callbacks.
    * A successful early return still cancels any abandoned demand.
    */
  def onScope(id: Id, state: State, command: ScopeCommand): Decision = (state, command) match {
    case (Ending(d), ScopeCommand.Retired(k)) if k == id => (Exhausted, DeliverEnd(d))
    case (Pending(d, _), ScopeCommand.Stopped(exit))     => stop(d, exit)
    case (Ending(d), ScopeCommand.Stopped(exit))         => stop(d, exit)
    case _                                              => (state, Ignore)
  }

  private def stop(d: Demand, exit: Exit): Decision = exit match {
    case failure: Exit.Failed => (Idle, Settle(d, failure))
    case _                    => (Idle, Settle(d, Exit.Canceled))
  }
}
