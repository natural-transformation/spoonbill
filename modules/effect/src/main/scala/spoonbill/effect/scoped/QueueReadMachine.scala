package spoonbill.effect.scoped

/** One exclusive reader and its removable waiter. R and T are opaque to
  * the queue. The interpreter couples them to the read and its callback.
  */
private[spoonbill] object QueueReadMachine {
  import ScopeMachine.Id
  import PullMachine.{Demand, Turn}

  /** One operation's permission, never cached across queue operations.
    * A withdrawn reader can leave an offer for a successor. A withdrawn
    * owner fences both sides, including promotion of a waiting producer.
    */
  enum Permission { case Neither, OwnerOnly, Both }

  def permission(readerLive: Boolean, ownerLive: Boolean): Permission =
    if (!ownerLive) Permission.Neither
    else if (readerLive) Permission.Both
    else Permission.OwnerOnly

  enum State[+R, +T] {
    case Free
    case Attached(reader: R)
    case Waiting(reader: R, turn: T)
  }
  import State.*

  def attach[R, T](state: State[R, T], reader: R): Option[State[R, T]] = state match {
    case Free => Some(Attached(reader))
    case _    => None
  }

  def register[R, T](state: State[R, T], reader: R, turn: T): Option[State[R, T]] = state match {
    case Attached(id) if id == reader => Some(Waiting(id, turn))
    case _                            => None
  }

  def detach[R, T](state: State[R, T], reader: R): State[R, T] = state match {
    case Attached(id) if id == reader   => Free
    case Waiting(id, _) if id == reader => Free
    case _                              => state
  }

  /** A rejected take withdraws the reader without consuming a value. */
  def resolve[R, T](state: State[R, T], accepted: Boolean): State[R, T] = state match {
    case Waiting(id, _) => if (accepted) Attached(id) else Free
    case _              => state
  }

  // Composition with a scope and a cursor for checking handoff histories.
  type Registration = State[Id, Turn]
  def attach(state: Registration, scope: ScopeMachine.State, reader: Id): Option[Registration] =
    if (ScopeMachine.permits(scope, reader)) attach(state, reader) else None

  def register(state: Registration, scope: ScopeMachine.State, cursor: PullMachine.State, turn: Turn): Option[Registration] =
    (state, cursor) match {
      case (Attached(id), PullMachine.State.Pending(_, t)) if (t eq turn) && ScopeMachine.permits(scope, id) =>
        register(state, id, turn)
      case _ => None
    }

  final case class Handoff(queue: Registration, cursor: PullMachine.State, demand: Demand)

  def take(state: Registration, scope: ScopeMachine.State, cursor: PullMachine.State): Option[Handoff] = state match {
    case Waiting(id, turn) =>
      PullMachine.step(scope, id, cursor, PullMachine.Event.Value(turn)) match {
        case (next, PullMachine.Command.Deliver(d)) => Some(Handoff(resolve(state, accepted = true), next, d))
        case _                                     => None
      }
    case _ => None
  }
}
