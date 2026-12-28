package spoonbill.effect

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import spoonbill.effect.StreamMergeMachine.*

final class StreamMergeMachineSpec extends AnyFlatSpec with Matchers {
  "A merge" should "replace a finished child once and yield the turn if its replacement is empty" in {
    val first = State(2)
    first.next shouldBe Action.Fill(0)
    val second = first.advance(0).opened(0)
    second.next shouldBe Action.Fill(1)
    val both = second.advance(1).opened(1)
    both.next shouldBe Action.Read(0)
    val (vacant, replace) = both.advance(0).retired(0, Child.Existing)
    replace shouldBe OnEnd.Refill
    vacant.opened(0).retired(0, Child.NewlyOpened) shouldBe (vacant, OnEnd.Advance)
    vacant.next shouldBe Action.Read(1)
    vacant.advance(1).next shouldBe Action.Fill(0)
  }

  it should "wrap to the next active slot after outer EOF and end when the last one retires" in {
    val tail = State(5).opened(0).opened(3).advance(1).exhausted
    tail.next shouldBe Action.Read(3)
    tail.advance(2).next shouldBe Action.Read(3)
    val (last, replace) = tail.advance(3).retired(3, Child.Existing)
    replace shouldBe OnEnd.Advance
    last.next shouldBe Action.Read(0)
    last.advance(0).retired(0, Child.Existing) shouldBe (State(5).advance(0).exhausted, OnEnd.Advance)
    State(5).exhausted.next shouldBe Action.End
  }

  it should "drain every sparse set of remaining children in cursor order" in {
    // Enumerate all remaining slot sets and cursors for small widths.
    for (width <- 1 to 7; live <- (0 until width).toSet.subsets(); cursor <- 0 until width) {
      val ring = (cursor until width) ++ (0 until cursor)
      val start = live.foldLeft(State(width, cursor))((state, slot) => state.opened(slot))
      val end = ring.filter(live).foldLeft(start.exhausted) { (state, slot) =>
        state.next shouldBe Action.Read(slot)
        val (after, action) = state.advance(slot).retired(slot, Child.Existing)
        action shouldBe OnEnd.Advance
        after
      }
      end.next shouldBe Action.End
    }
  }
}
