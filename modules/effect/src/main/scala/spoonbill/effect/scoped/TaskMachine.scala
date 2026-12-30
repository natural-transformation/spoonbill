package spoonbill.effect.scoped

/** One native worker and one answer, keyed by the interpreter's work ticket.
  * Install the exit observer before Enter. Only Run may start user code.
  * Rejected means the worker never entered. Exited means it has unwound,
  * including its finalizers. Requesting interruption proves neither.
  */
private[spoonbill] object TaskMachine {
  import ScopeMachine.{Abnormal, Exit}

  enum State { case Starting, Running, AwaitingExit, AwaitingAnswer, Done }
  enum Event {
    case Enter, Stop
    case Rejected(why: Abnormal)
    case Answer(result: Exit)
    case Exited(result: Exit)
  }
  enum Command {
    case Run, Interrupt
    case Settle(result: Exit)   // Resume the backend caller with the winning answer.
    case Finished(result: Exit) // Send Exited(work, Outcome(result)) to the scope.
  }

  import State.*, Event.*, Command.*
  type Decision = (State, Set[Command])

  def step(state: State, event: Event): Decision = (state, event) match {
    case (Starting, Enter)         => (Running, Set(Run))
    case (Starting, Rejected(why)) => (Done, Set(Settle(why), Finished(why)))
    case (_, Stop)                 => answer(state, Exit.Canceled)
    case (_, Answer(result))       => answer(state, result)

    // EOF can require retirement before the cursor can answer. Free the
    // work ticket now. An abnormal exit must itself unblock the caller.
    case (Running, Exited(Exit.Completed)) => (AwaitingAnswer, Set(Finished(Exit.Completed)))
    case (Running, Exited(why))            => (Done, Set(Settle(why), Finished(why)))

    // The requested interruption is expected. Forward any actual failure
    // to the scope, which alone decides whether it is primary or secondary.
    case (AwaitingExit, Exited(Exit.Canceled)) => (Done, Set(Finished(Exit.Completed)))
    case (AwaitingExit, Exited(result))        => (Done, Set(Finished(result)))
    case _                                   => (state, Set.empty)
  }

  // Caller stop also requests scope cancellation. Before entry, a winning
  // answer fences any queued worker. After entry, its exit is still owed.
  private def answer(state: State, result: Exit): Decision = state match {
    case Starting       => (Done, Set(Settle(result), Finished(Exit.Completed)))
    case Running        => (AwaitingExit, Set(Settle(result), Interrupt))
    case AwaitingAnswer => (Done, Set(Settle(result)))
    case _              => (state, Set.empty)
  }
}
