package spoonbill.effect

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import spoonbill.effect.StreamMergeMachine.*

final class StreamMergeMachineSpec extends AnyFlatSpec with Matchers {
  "A merge" should "refill once and yield the turn if its replacement is empty" in {
    val first = Slots(2)
    first.action(0) shouldBe Action.Fill
    first.following(0) shouldBe 1
    val second = first.opened(0)
    second.action(1) shouldBe Action.Fill
    second.following(1) shouldBe 0
    val both = second.opened(1)
    both.action(0) shouldBe Action.Read
    val (vacant, replace) = both.retired(0, Child.Existing)
    replace shouldBe OnEnd.Refill
    vacant.opened(0).retired(0, Child.NewlyOpened) shouldBe (vacant, OnEnd.Advance)
    vacant.action(1) shouldBe Action.Read
    vacant.action(0) shouldBe Action.Fill
  }

  it should "drain every sparse set of remaining children in cursor order" in {
    for (width <- 1 to 7; live <- (0 until width).toSet.subsets(); start <- 0 until width) {
      val ring = (start until width) ++ (0 until start)
      val slots = live.foldLeft(Slots(width))((state, slot) => state.opened(slot))
      var cursor = start
      val end = ring.filter(live).foldLeft(slots.exhausted) { (state, slot) =>
        state.finished shouldBe false
        state.select(cursor) shouldBe slot
        state.action(slot) shouldBe Action.Read
        cursor = state.following(slot)
        val (after, action) = state.retired(slot, Child.Existing)
        action shouldBe OnEnd.Advance
        after
      }
      end.finished shouldBe true
    }
  }
}
