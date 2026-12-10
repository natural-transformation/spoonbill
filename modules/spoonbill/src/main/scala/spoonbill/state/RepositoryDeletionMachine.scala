package spoonbill.state

/**
 * Which deletions of a repository run, and which calls wait for them. A key is
 * in the state only while a deletion of it runs. Starting a deletion and
 * resuming a call belong to the interpreter, [[RepositoryDeletions]].
 */
private[state] object RepositoryDeletionMachine {

  /** One deletion. It tells two of one key apart, so each ends once. */
  final class Deletion

  /**
   * What goes on for one key.
   *
   * @param deletions
   *   the deletions that run; at least one
   * @param waiting
   *   the calls that wait for all of them, the newest first
   */
  final case class Running[W](deletions: Set[Deletion], waiting: List[W])

  final case class State[W](keys: Map[String, Running[W]] = Map.empty[String, Running[W]])

  enum Event[+W] {
    case Started(key: String, deletion: Deletion)
    case Ended(key: String, deletion: Deletion)
    case Arrived(key: String, call: W)
  }

  /**
   * The next state, and the calls that go on, the oldest first. A call that
   * arrives while no deletion of its key runs goes on at once.
   */
  def step[W](state: State[W], event: Event[W]): (State[W], List[W]) = event match {
    case Event.Started(key, deletion) =>
      val running = state.keys.getOrElse(key, Running[W](Set.empty, Nil))
      (updated(state, key, running.copy(deletions = running.deletions + deletion)), Nil)
    case Event.Ended(key, deletion) =>
      state.keys.get(key) match {
        case Some(Running(deletions, waiting)) if deletions == Set(deletion) =>
          (State(state.keys - key), waiting.reverse)
        case Some(running) =>
          (updated(state, key, running.copy(deletions = running.deletions - deletion)), Nil)
        case None => (state, Nil)
      }
    case Event.Arrived(key, call) =>
      state.keys.get(key) match {
        case Some(running) => (updated(state, key, running.copy(waiting = call :: running.waiting)), Nil)
        case None          => (state, List(call))
      }
  }

  private def updated[W](state: State[W], key: String, running: Running[W]): State[W] =
    State(state.keys.updated(key, running))
}
