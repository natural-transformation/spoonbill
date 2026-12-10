package spoonbill.state

import scala.collection.immutable.SortedMap

/**
 * Which deletions of a repository run, which calls wait for them, and which
 * calls run. Starting a deletion and resuming a call belong to the
 * interpreter, [[RepositoryDeletions]].
 *
 *   - A call goes on only when no deletion of its key runs.
 *   - A deletion never waits. It disturbs the calls that run when it starts:
 *     nobody but the repository knows which of them comes last, so what they
 *     load or store may be gone. Until each disturbed call that stores a state
 *     has ended, every call that goes on is disturbed too.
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
   * @param writes
   *   whether it stores a state
   */
  final case class Turn(key: String, place: Long, writes: Boolean)

  /**
   * What goes on for one key.
   *
   * @param deletions
   *   the deletions that run
   * @param waiting
   *   the calls that wait for all of them, by their places; at most
   *   [[MaxWaiting]]
   * @param undisturbed
   *   the calls that run, and that nothing has disturbed
   * @param disturbedWrites
   *   the calls that run and store a state, and that have been disturbed
   */
  final case class Now[W](
    deletions: Set[Deletion] = Set.empty[Deletion],
    waiting: SortedMap[Long, W] = SortedMap.empty[Long, W],
    undisturbed: Set[Turn] = Set.empty[Turn],
    disturbedWrites: Set[Turn] = Set.empty[Turn]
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

  /** Whether the call runs, and nothing has disturbed it. */
  def undisturbed[W](state: State[W], turn: Turn): Boolean =
    state.keys.get(turn.key).exists(_.undisturbed.contains(turn))

  def step[W](state: State[W], event: Event[W]): (State[W], Command[W]) = event match {
    case Event.Started(key, deletion) =>
      val now = of(state, key)
      val next = now.copy(
        deletions = now.deletions + deletion,
        undisturbed = Set.empty,
        disturbedWrites = now.disturbedWrites ++ now.undisturbed.filter(_.writes)
      )
      (updated(state, key, next), Command.Nothing)
    case Event.Ended(key, deletion) =>
      val now  = of(state, key)
      val rest = now.copy(deletions = now.deletions - deletion)
      if (now.deletions.nonEmpty && rest.deletions.isEmpty)
        (updated(state, key, rest.copy(waiting = SortedMap.empty)), Command.ArriveAgain(now.waiting.values.toList))
      else (updated(state, key, rest), Command.Nothing)
    case Event.Arrived(turn, call) =>
      val now = of(state, turn.key)
      if (now.deletions.isEmpty) (updated(state, turn.key, running(now, turn)), Command.GoOn(call))
      else {
        val waiting = now.waiting.updated(turn.place, call)
        if (waiting.size <= MaxWaiting) (updated(state, turn.key, now.copy(waiting = waiting)), Command.Nothing)
        else (updated(state, turn.key, now.copy(waiting = waiting.tail)), Command.GiveUp(waiting.head._2))
      }
    case Event.Finished(turn) =>
      val now = of(state, turn.key)
      val rest = now.copy(
        waiting = now.waiting - turn.place,
        undisturbed = now.undisturbed - turn,
        disturbedWrites = now.disturbedWrites - turn
      )
      (updated(state, turn.key, rest), Command.Nothing)
  }

  /** A call goes on. */
  private def running[W](now: Now[W], turn: Turn): Now[W] =
    if (now.disturbedWrites.isEmpty) now.copy(undisturbed = now.undisturbed + turn)
    else if (turn.writes) now.copy(disturbedWrites = now.disturbedWrites + turn)
    else now

  private def of[W](state: State[W], key: String): Now[W] = state.keys.getOrElse(key, Now[W]())

  /** Always a new object, also when nothing changes: see `over` in [[RepositoryDeletions.afterwards]]. */
  private def updated[W](state: State[W], key: String, now: Now[W]): State[W] =
    State(if (now == Now[W]()) state.keys - key else state.keys.updated(key, now))
}
