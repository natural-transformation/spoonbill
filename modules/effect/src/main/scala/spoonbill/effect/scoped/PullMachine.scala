package spoonbill.effect.scoped

/** State of one cursor. A demand survives any number of skipped inputs.
  * The scope decides admission and the winning exit. The cursor alone
  * decides which reader, if any, must receive a reply.
  */
private[spoonbill] object PullMachine {
  import ScopeMachine.{Command as ScopeCommand, Exit, Id}

  sealed class Demand
  // A fresh demand per fold/foreach step doubles as its cursor ticket.
  // The scope separately tracks the work and the resources it uses.
  final class StepDemand extends Demand
  final class Turn

  enum State {
    case Idle, Exhausted
    case Pending(demand: Demand, turn: Turn)
    case Stepping(ticket: StepDemand)
    case Ending(demand: Demand)
  }
  enum Event {
    case Begin(demand: Demand, first: Turn)
    case Skip(turn: Turn, next: Turn)
    case Value(turn: Turn)
    case StepExited(ticket: StepDemand)
    case Eof(turn: Turn)
    case Failed(turn: Turn, cause: ScopeMachine.Cause)
    case Interrupted(demand: Demand)
  }
  enum Command {
    case Read, Busy, Continue, Retire, Refuse, Ignore
    case Deliver(demand: Demand)
    case DeliverEnd(demand: Demand)
    case StopScope(exit: ScopeMachine.Abnormal)
    case Settle(demand: Demand, why: ScopeMachine.Abnormal)
  }

  import State.*, Event.*, Command.*
  type Decision = (State, Command)

  /** Commit delivery to a step together with the scope's Enter, before
    * invoking the consumer. On return apply Exited to the scope first.
    * Only Continue permits the loop to request its next value.
    */
  def step(scope: ScopeMachine.State, id: Id, state: State, event: Event): Decision =
    (state, event) match {
      case (Stepping(d), StepExited(k)) if d eq k =>
        (Idle, if (ScopeMachine.permits(scope, id)) Continue else Ignore)
      case (_, Begin(_, _)) if !ScopeMachine.accepting(scope) => (state, Refuse)
      case _ if !ScopeMachine.accepting(scope) => (state, Ignore)
      case (Exhausted, Begin(d, _))                 => (Exhausted, DeliverEnd(d))
      case (Ending(_), Begin(_, _))                 => (state, Busy)
      case (Ending(d), Interrupted(k)) if d eq k    => (state, StopScope(Exit.Canceled))
      case (_, Begin(_, _)) if !ScopeMachine.permits(scope, id) => (state, Refuse)
      case _ if !ScopeMachine.permits(scope, id) => (state, Ignore)
      case (Idle, Begin(d, t))                     => (Pending(d, t), Read)
      case (Pending(_, _) | Stepping(_), Begin(_, _)) => (state, Busy)
      case (Pending(d, t), Skip(k, next)) if t eq k => (Pending(d, next), Read)
      case (Pending(d: StepDemand, t), Value(k)) if t eq k => (Stepping(d), Deliver(d))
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
