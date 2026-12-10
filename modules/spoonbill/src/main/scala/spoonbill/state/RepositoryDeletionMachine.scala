package spoonbill.state

import scala.collection.immutable.SortedMap

/**
 * Which deletions of a repository run, which calls wait for them, and which
 * calls run that no deletion has overtaken. Starting a deletion and resuming a
 * call belong to the interpreter, [[RepositoryDeletions]].
 *
 *   - A call goes on only when no deletion of its key runs.
 *   - A deletion never waits. It overtakes the calls that run when it starts:
 *     what they load or store may be gone.
 *   - A call keeps its place from its first arrival. When too many calls wait,
 *     the oldest one is given up.
 */
private[state] object RepositoryDeletionMachine {

  /** How many calls can wait for one key. */
  val MaxWaiting = 16

  /** One deletion. It tells two of one key apart, so each ends once. */
  final class Deletion

  /**
   * One call.
   *
   * @param place
   *   when it first arrived: an older call has a lower place. No two calls of a
   *   key have the same.
   */
  final case class Turn(key: String, place: Long)

  /**
   * What goes on for one key.
   *
   * @param deletions
   *   the deletions that run
   * @param waiting
   *   the calls that wait for all of them, by their places; at most
   *   [[MaxWaiting]]
   * @param running
   *   the places of the calls that have gone on, and that no deletion has
   *   overtaken
   */
  final case class Now[W](
    deletions: Set[Deletion] = Set.empty[Deletion],
    waiting: SortedMap[Long, W] = SortedMap.empty[Long, W],
    running: Set[Long] = Set.empty[Long]
  )

  /** Only the keys for which something goes on. */
  final case class State[W](keys: Map[String, Now[W]] = Map.empty[String, Now[W]])

  enum Event[+W] {
    case Started(key: String, deletion: Deletion)
    case Ended(key: String, deletion: Deletion)
    case Arrived(turn: Turn, call: W)

    /** The call has ended, or nobody waits for it any more. */
    case Finished(turn: Turn)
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

  /** Whether a deletion has started since the call went on. Also true for a call that does not run. */
  def overtaken[W](state: State[W], turn: Turn): Boolean =
    !state.keys.get(turn.key).exists(_.running.contains(turn.place))

  def step[W](state: State[W], event: Event[W]): (State[W], Command[W]) = event match {
    case Event.Started(key, deletion) =>
      val now = of(state, key)
      (updated(state, key, now.copy(deletions = now.deletions + deletion, running = Set.empty)), Command.Nothing)
    case Event.Ended(key, deletion) =>
      val now = of(state, key)
      if (now.deletions == Set(deletion))
        (updated(state, key, Now[W]()), Command.ArriveAgain(now.waiting.values.toList))
      else (updated(state, key, now.copy(deletions = now.deletions - deletion)), Command.Nothing)
    case Event.Arrived(turn, call) =>
      val now = of(state, turn.key)
      if (now.deletions.isEmpty)
        (updated(state, turn.key, now.copy(running = now.running + turn.place)), Command.GoOn(call))
      else {
        val waiting = now.waiting.updated(turn.place, call)
        if (waiting.size <= MaxWaiting) (updated(state, turn.key, now.copy(waiting = waiting)), Command.Nothing)
        else (updated(state, turn.key, now.copy(waiting = waiting.tail)), Command.GiveUp(waiting.head._2))
      }
    case Event.Finished(turn) =>
      val now = of(state, turn.key)
      val rest = now.copy(waiting = now.waiting - turn.place, running = now.running - turn.place)
      (updated(state, turn.key, rest), Command.Nothing)
  }

  private def of[W](state: State[W], key: String): Now[W] = state.keys.getOrElse(key, Now[W]())

  private def updated[W](state: State[W], key: String, now: Now[W]): State[W] =
    State(if (now == Now[W]()) state.keys - key else state.keys.updated(key, now))
}
