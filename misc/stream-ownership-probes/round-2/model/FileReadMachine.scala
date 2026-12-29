package spoonbill.effect.proposal

/** One file handle. A queued worker sends Begin with a fresh ticket
  * immediately before the blocking call. Once admitted it must
  * send Exited from the read's finally block, even on EOF or failure.
  * The cursor decides what to publish. Only the scope requests release.
  */
object FileReadMachine {
  final class Ticket

  enum State {
    case Idle, Interrupted, Closing, Closed
    case Reading(ticket: Ticket)
    case InterruptRequested(ticket: Ticket)
    case ReleaseRequested(ticket: Ticket)
  }
  enum Event {
    case Begin(ticket: Ticket)
    case Exited(ticket: Ticket)
    case Interrupt, Release
    case CloseSettled(error: Option[ScopeMachine.Cause])
  }
  enum Command {
    case Read, Reject, Fenced, Close, Ignore
    // The interpreter sends Released(id, error) to the owning scope.
    case Acknowledge(error: Option[ScopeMachine.Cause])
  }

  import State.*, Event.*, Command.*

  def step(state: State, event: Event): (State, Command) = (state, event) match {
    case (Idle, Begin(t))                                   => (Reading(t), Read)
    case (_, Begin(_))                                      => (state, Reject)
    case (Idle, Interrupt)                                  => (Interrupted, Fenced)
    case (Reading(t), Interrupt)                            => (InterruptRequested(t), Fenced)
    case (Idle | Interrupted, Release)                      => (Closing, Close)
    case (Reading(t), Release)                              => (ReleaseRequested(t), Ignore)
    case (InterruptRequested(t), Release)                   => (ReleaseRequested(t), Ignore)
    case (Reading(t), Exited(done)) if t eq done            => (Idle, Ignore)
    case (InterruptRequested(t), Exited(done)) if t eq done => (Interrupted, Ignore)
    case (ReleaseRequested(t), Exited(done)) if t eq done   => (Closing, Close)
    case (Closing, CloseSettled(error))                     => (Closed, Acknowledge(error))
    case _                                                  => (state, Ignore)
  }
}
