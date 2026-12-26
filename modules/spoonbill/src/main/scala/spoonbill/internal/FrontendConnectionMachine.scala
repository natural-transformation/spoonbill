package spoonbill.internal

import avocet.Id

/**
 * Connection authority metadata only. Publication and the final admission
 * checks retain their existing interpreter monitor and effect boundaries.
 */
private[internal] object FrontendConnectionMachine {
  enum Status { case Live, Reloading, Replacing, Closed, ClosedReplacing }

  /**
   * What the page shows. `handlers` is the revision of the last render, which
   * brought the handlers in force. A direct property set adds a revision and
   * keeps them. `sets` has the revision of the last one on each element.
   */
  enum View {
    case Unpublished
    case Published(revision: Long, handlers: Long, sets: Map[Id, Long] = Map.empty)
  }
  enum Revision { case Current, Obsolete, Denied }

  /** What a message from the page is for. This decides which newer revisions make it obsolete. */
  enum Input {

    /** The handlers on an element. Only a render replaces them. */
    case DomEvent(target: Id)

    /** The function under a name. Another one can take the name at any time, and no revision tells when. */
    case Callback

    /** A history change. It is for no handler of the page. */
    case History
  }

  /**
   * @param retired
   *   an unguarded view whose route failed: it starts no callback, timer or
   *   other application work, while its output still carries the reload to
   *   its page
   */
  final case class State(
    status: Status,
    view: View,
    navigation: Long,
    departure: Long,
    handledDeparture: Long,
    retired: Boolean = false
  )
  val initial: State   = State(Status.Live, View.Unpublished, 0L, 0L, 0L)
  val maxCounter: Long = 9007199254740991L

  def closed(state: State): Boolean    = state.status == Status.Closed || state.status == Status.ClosedReplacing
  def replacing(state: State): Boolean = state.status == Status.Replacing || state.status == Status.ClosedReplacing
  def live(state: State): Boolean      = state.status == Status.Live
  def reloading(state: State): Boolean = state.status == Status.Reloading

  /** Whether the view starts application work: it is live and was not retired. */
  def admitsWork(state: State): Boolean = live(state) && !state.retired

  /** The code review of 2026-11-24: a retired view runs no callback or timer. */
  def retire(state: State): State = if (state.retired) state else state.copy(retired = true)

  /** Only the plain socket needs its output open for a reload after losing storage. */
  def storageFailed(state: State, guarded: Boolean, resumes: Boolean): State =
    if (guarded || resumes || !live(state)) retire(state)
    else state.copy(status = Status.Reloading, retired = true)

  def close(state: State): State = state.status match {
    case Status.Live | Status.Reloading => state.copy(status = Status.Closed)
    case Status.Replacing => state.copy(status = Status.ClosedReplacing)
    case _                => state
  }

  // The interpreter has already checked openness before this reservation. Keep
  // the independent replacement claim if closure wins between those two steps.
  def replace(state: State): Option[State] = state.status match {
    case Status.Live   => Some(state.copy(status = Status.Replacing))
    case Status.Closed => Some(state.copy(status = Status.ClosedReplacing))
    case _             => None
  }

  /** Before authorization we only need to know whether the view published this revision. */
  def inBounds(state: State, expected: Long): Boolean = state.view match {
    case View.Unpublished            => false
    case View.Published(value, _, _) => expected >= 0L && expected <= value
  }

  /**
   * Only a DOM event between the last render and the latest revision needs
   * to inspect property sets. A newer set on the target, an ancestor or a
   * descendant makes the event obsolete. Disabling a button therefore stops
   * older clicks only if the set is published before handler selection.
   */
  def revision(state: State, expected: Long, input: Input): Revision = state.view match {
    case View.Published(value, handlers, sets) if inBounds(state, expected) =>
      if (expected == value) Revision.Current
      else if (expected < handlers) Revision.Obsolete
      else
        input match {
          case Input.Callback => Revision.Obsolete
          case Input.History  => Revision.Current
          case Input.DomEvent(target) =>
            if (sets.exists((id, at) => at > expected && related(id, target))) Revision.Obsolete
            else Revision.Current
        }
    case _ => Revision.Denied
  }

  /** Whether one element is the other, or lies inside it. */
  private def related(a: Id, b: Id): Boolean = {
    val level = math.min(a.level, b.level)
    a.take(level) == b.take(level)
  }

  /**
   * Browser input (a DOM event or a custom callback) of a view that resumes
   * must name the revision that its page shows: input that names none could
   * run a handler of any display, so it runs nothing. Other input that names
   * no revision is not compared.
   */
  def unrevised(resumes: Boolean, browserInput: Boolean, expected: Option[Long]): Boolean =
    resumes && browserInput && expected.isEmpty

  /**
   * An unguarded view runs a user action directly, except a browser callback
   * of a view that resumes: that one is checked against the published
   * revision right before it runs, as a DOM event is. History and programmatic
   * transitions always run.
   */
  def checkedBeforeRun(resumes: Boolean, browserInput: Boolean): Boolean = resumes && browserInput

  /**
   * Whether a view closes when its input fails: a message that it cannot read,
   * or a reply that it cannot take. A guarded view closes. So does a view that
   * resumes: its polls would keep it alive while it handles nothing, and its
   * page would stay deaf; once it closes, its page is told to reload. An
   * unguarded WebSocket view keeps the failure in its input, as on `main`.
   */
  def closesOnFailedInput(guarded: Boolean, resumes: Boolean): Boolean = guarded || resumes

  /**
   * Validate before offering output; update publication only after acceptance.
   */
  def canPublish(state: State, reset: Boolean): Boolean =
    if (!live(state)) false
    else
      (state.view, reset) match {
        case (View.Unpublished, true)                => true
        case (View.Published(previous, _, _), false) => previous < maxCounter
        case _                                       => false
      }

  /**
   * The offer may resume a consumer inline. Apply the old post-offer update to
   * the latest state, preserving closure, fences and any reentrant revision.
   */
  def published(state: State, reset: Boolean): State = state.view match {
    case View.Unpublished                 => rendered(state, if (reset) 0L else 1L)
    case View.Published(_, _, _) if reset => state
    case View.Published(value, _, _)      => rendered(state, value + 1L)
  }

  private def rendered(state: State, revision: Long): State = state.copy(view = View.Published(revision, revision))

  /** As [[published]], for a direct property set: one more revision with the same handlers. */
  def propertySet(state: State, id: Id): State = state.view match {
    case View.Unpublished => state
    case View.Published(value, handlers, sets) =>
      state.copy(view = View.Published(value + 1L, handlers, sets.updated(id, value + 1L)))
  }

  def navigate(state: State): State = state.copy(navigation = state.navigation + 1L)
  def depart(state: State, counter: Long): State =
    if (counter <= state.departure) state else state.copy(departure = counter)
  def handleDeparture(state: State, counter: Long): Option[State] =
    Option.when(counter > state.handledDeparture)(state.copy(handledDeparture = counter))
}
