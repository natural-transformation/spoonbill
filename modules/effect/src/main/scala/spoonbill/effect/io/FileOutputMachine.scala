package spoonbill.effect.io

/**
 * One file write and the handle it opens. Cleanup can come while the writer is
 * opening the file or writing a chunk, on Monix and Cats Effect 2 also from
 * another thread. Whoever is told to close owns the handle from then on and
 * closes it once. The interpreter changes the state and its handle in one
 * step. It opens, writes and closes outside that step.
 */
private[io] object FileOutputMachine {
  enum State   { case Unused, Opening, Fresh, Idle, Writing, Released }
  enum Event   { case Start, Opened, Write, Written, Release }
  enum Command { case Proceed, Begin, Close, Refuse, Ignore }

  def step(state: State, event: Event): (State, Command) = (state, event) match {
    case (State.Unused, Event.Start)    => (State.Opening, Command.Proceed)
    case (State.Opening, Event.Opened)  => (State.Fresh, Command.Proceed)
    // The first nonempty write or a successful empty EOF can truncate.
    case (State.Fresh, Event.Write)     => (State.Writing, Command.Begin)
    case (State.Idle, Event.Write)      => (State.Writing, Command.Proceed)
    case (State.Writing, Event.Written) => (State.Idle, Command.Proceed)
    case (State.Fresh | State.Idle, Event.Release) => (State.Released, Command.Close)
    // The writer still uses the handle. It learns of the release at its next step.
    case (_, Event.Release)                             => (State.Released, Command.Ignore)
    case (State.Released, Event.Opened | Event.Written) => (State.Released, Command.Close)
    case _                                              => (state, Command.Refuse)
  }
}
