package spoonbill.effect.proposal

/** One queue's exclusive reader and its removable waiter. The existing
  * queue model still decides producer admission, capacity and termination.
  */
object QueueReadMachine {
  import ScopeMachine.Id
  import PullMachine.{Demand, Turn}

  enum State {
    case Free
    case Attached(reader: Id)
    case Waiting(reader: Id, turn: Turn)
  }
  import State.*

  def attach(state: State, scope: ScopeMachine.State, reader: Id): Option[State] = state match {
    case Free if ScopeMachine.permits(scope, reader) => Some(Attached(reader))
    case _                                          => None
  }

  def register(state: State, scope: ScopeMachine.State, cursor: PullMachine.State, turn: Turn): Option[State] =
    (state, cursor) match {
      case (Attached(id), PullMachine.State.Pending(_, t)) if (t eq turn) && ScopeMachine.permits(scope, id) =>
        Some(Waiting(id, turn))
      case _ => None
    }

  def detach(state: State, reader: Id): State = state match {
    case Attached(id) if id == reader   => Free
    case Waiting(id, _) if id == reader => Free
    case _                              => state
  }

  final case class Handoff(queue: State, cursor: PullMachine.State, demand: Demand)

  /** The queue removes a value only in the commit that accepts this turn.
    * None leaves the item subject to the queue's ordinary buffering rules.
    */
  def take(state: State, scope: ScopeMachine.State, cursor: PullMachine.State): Option[Handoff] = state match {
    case Waiting(id, turn) =>
      PullMachine.step(scope, id, cursor, PullMachine.Event.Value(turn)) match {
        case (next, PullMachine.Command.Deliver(d)) => Some(Handoff(Attached(id), next, d))
        case _                                     => None
      }
    case _ => None
  }
}
