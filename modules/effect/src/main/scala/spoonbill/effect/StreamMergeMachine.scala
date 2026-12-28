package spoonbill.effect

import scala.collection.immutable.TreeSet

/** Round-robin decisions for one consumer. The interpreter keeps the actual streams. */
private[effect] object StreamMergeMachine {
  enum Action {
    case Fill(slot: Int)
    case Read(slot: Int)
    case End
  }

  enum Child { case NewlyOpened, Existing }
  enum OnEnd { case Refill, Advance }

  final case class State(
    width: Int,
    cursor: Int = 0,
    active: TreeSet[Int] = TreeSet.empty,
    outerEnded: Boolean = false
  ) {
    require(width > 0, "Stream merge concurrency must be positive")

    def finished: Boolean = outerEnded && active.isEmpty

    // Once the outer stream ends, jump directly to the next live slot.
    def next: Action =
      if (finished) Action.End
      else if (outerEnded) Action.Read(active.minAfter(cursor).getOrElse(active.head))
      else if (active.contains(cursor)) Action.Read(cursor)
      else Action.Fill(cursor)

    def advance(slot: Int): State =
      if (width == 1) this else copy(cursor = if (slot + 1 == width) 0 else slot + 1)
    def opened(slot: Int): State  = copy(active = active + slot)
    def exhausted: State          = copy(outerEnded = true)

    // Replace a finished stream on its turn. If that replacement is itself
    // empty, let the other slots have their turns before trying this one again.
    def retired(slot: Int, child: Child): (State, OnEnd) = {
      val action = if (child == Child.Existing && !outerEnded) OnEnd.Refill else OnEnd.Advance
      (copy(active = active - slot), action)
    }
  }
}
