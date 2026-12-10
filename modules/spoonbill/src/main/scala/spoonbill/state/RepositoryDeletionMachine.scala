package spoonbill.state

/**
 * Which deletions of a repository run, and which calls wait for them. A key is
 * in the state only while a deletion of it runs. Starting a deletion and
 * resuming a call belong to the interpreter, [[RepositoryDeletions]].
 */
private[state] object RepositoryDeletionMachine {

  /** How many calls can wait for one key. */
  val MaxWaiting = 16

  /** One deletion. It tells two of one key apart, so each ends once. */
  final class Deletion

  /**
   * What goes on for one key.
   *
   * @param deletions
   *   the deletions that run; at least one
   * @param waiting
   *   the calls that wait for all of them, the newest first; at most
   *   [[MaxWaiting]]
   */
  final case class Running[W](deletions: Set[Deletion], waiting: List[W])

  final case class State[W](keys: Map[String, Running[W]] = Map.empty[String, Running[W]])

  enum Event[+W] {
    case Started(key: String, deletion: Deletion)
    case Ended(key: String, deletion: Deletion)
    case Arrived(key: String, call: W)
  }

  enum Command[+W] {
    case Nothing

    /** No deletion of the key runs: the call goes on. */
    case GoOn(call: W)

    /**
     * The last deletion of the key has ended: the calls that waited, the oldest
     * first, arrive again. Another deletion can start before their turn comes.
     */
    case ArriveAgain(calls: List[W])

    /**
     * Too many calls wait: the oldest one fails. A page whose connection times
     * out while it waits connects again, and the call of its old connection
     * goes on waiting. So the newest calls are those that a page still needs.
     */
    case GiveUp(call: W)
  }

  def step[W](state: State[W], event: Event[W]): (State[W], Command[W]) = event match {
    case Event.Started(key, deletion) =>
      val running = state.keys.getOrElse(key, Running[W](Set.empty, Nil))
      (updated(state, key, running.copy(deletions = running.deletions + deletion)), Command.Nothing)
    case Event.Ended(key, deletion) =>
      state.keys.get(key) match {
        case Some(Running(deletions, waiting)) if deletions == Set(deletion) =>
          (State(state.keys - key), Command.ArriveAgain(waiting.reverse))
        case Some(running) =>
          (updated(state, key, running.copy(deletions = running.deletions - deletion)), Command.Nothing)
        case None => (state, Command.Nothing)
      }
    case Event.Arrived(key, call) =>
      state.keys.get(key) match {
        case None => (state, Command.GoOn(call))
        case Some(running) if running.waiting.size == MaxWaiting =>
          (updated(state, key, running.copy(waiting = call :: running.waiting.init)), Command.GiveUp(running.waiting.last))
        case Some(running) =>
          (updated(state, key, running.copy(waiting = call :: running.waiting)), Command.Nothing)
      }
  }

  private def updated[W](state: State[W], key: String, running: Running[W]): State[W] =
    State(state.keys.updated(key, running))
}
