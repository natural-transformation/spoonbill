package spoonbill.effect

import scala.collection.immutable.TreeSet

/** Round-robin decisions for one consumer. The interpreter keeps the actual streams. */
private[effect] object StreamMergeMachine {
  enum Action { case Fill, Read }
  enum Child { case NewlyOpened, Existing }
  enum OnEnd { case Refill, Advance }

  // flatMapAsync and unchunk have a single slot. Reuse its two open
  // states and decisions across streams. Neither holds a child handle.
  private object Single {
    val vacant   = Slots(1)
    val occupied = Slots(1, active = TreeSet(0))
    val refill   = (vacant, OnEnd.Refill)
    val advance  = (vacant, OnEnd.Advance)
  }

  final case class Slots(
    width: Int,
    active: TreeSet[Int] = TreeSet.empty,
    outerEnded: Boolean = false
  ) {
    require(width > 0, "Stream merge concurrency must be positive")

    def finished: Boolean = outerEnded && active.isEmpty

    // After outer EOF only the remaining children take turns.
    def select(cursor: Int): Int =
      if (outerEnded) active.minAfter(cursor).getOrElse(active.head)
      else cursor
    def following(slot: Int): Int = if (slot + 1 == width) 0 else slot + 1
    def action(slot: Int): Action =
      if (active.size == width || active.contains(slot)) Action.Read else Action.Fill

    def opened(slot: Int): Slots =
      if (width == 1 && !outerEnded) Single.occupied else copy(active = active + slot)
    def exhausted: Slots = copy(outerEnded = true)

    // Replace a finished stream on its turn. If that replacement is itself
    // empty, let the other slots have their turns before trying this one again.
    def retired(slot: Int, child: Child): (Slots, OnEnd) = {
      val action = if (child == Child.Existing && !outerEnded) OnEnd.Refill else OnEnd.Advance
      if (width == 1 && !outerEnded) {
        if (action == OnEnd.Refill) Single.refill else Single.advance
      } else (copy(active = active - slot), action)
    }
  }
}
