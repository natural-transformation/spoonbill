package spoonbill.state

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import RepositoryDeletionMachine.*

class RepositoryDeletionMachineSpec extends AnyFlatSpec with Matchers {

  private val (first, second) = (new Deletion, new Deletion)

  /** Takes the events in turn. Returns the state, and the commands. */
  private def run(events: Event[Int]*): (State[Int], List[Command[Int]]) =
    events.foldLeft((State[Int](), List.empty[Command[Int]])) { case ((state, commands), event) =>
      val (next, command) = step(state, event)
      (next, commands :+ command)
    }

  "A call" should "go on at once when no deletion of its key runs" in {
    run(Event.Arrived("a", 1)) shouldBe (State(), List(Command.GoOn(1)))
    run(Event.Started("b", first), Event.Arrived("a", 1))._2 shouldBe List(Command.Nothing, Command.GoOn(1))
  }

  it should "wait for the deletion of its key, behind the calls that came before it" in {
    run(
      Event.Started("a", first),
      Event.Arrived("a", 1),
      Event.Arrived("a", 2),
      Event.Ended("a", first)
    ) shouldBe (State(), List(Command.Nothing, Command.Nothing, Command.Nothing, Command.ArriveAgain(List(1, 2))))
  }

  it should "wait for a deletion that starts while it waits" in {
    run(
      Event.Started("a", first),
      Event.Arrived("a", 1),
      Event.Started("a", second),
      Event.Ended("a", first),
      Event.Ended("a", second)
    ) shouldBe (State(), List.fill(4)(Command.Nothing) :+ Command.ArriveAgain(List(1)))
  }

  it should "be given up when it is the oldest of those that wait and too many do" in {
    val (full, _) = run(Event.Started("a", first) +: (1 to MaxWaiting).map(Event.Arrived("a", _))*)
    full.keys("a").waiting should have size 16
    val (next, command) = step(full, Event.Arrived("a", 17))
    command shouldBe Command.GiveUp(1)
    step(next, Event.Arrived("b", 18))._2 shouldBe Command.GoOn(18)
    step(next, Event.Ended("a", first)) shouldBe (State(), Command.ArriveAgain((2 to 17).toList))
  }

  "A deletion" should "end once" in {
    // The second end of the first deletion does not count for the second deletion.
    run(
      Event.Started("a", first),
      Event.Started("a", second),
      Event.Arrived("a", 1),
      Event.Ended("a", first),
      Event.Ended("a", first)
    )._2 shouldBe List.fill(5)(Command.Nothing)
    run(Event.Started("a", first), Event.Ended("a", first), Event.Ended("a", first)) shouldBe
      (State(), List(Command.Nothing, Command.ArriveAgain(Nil), Command.Nothing))
  }

  "Every history of five events" should "let go of each call once, when no deletion of its key runs" in {
    // Each event at each place. A call is known by its place in the history.
    val kinds: Vector[Int => Event[Int]] = Vector("a", "b").flatMap { key =>
      Vector[Int => Event[Int]](
        _ => Event.Started(key, first),
        _ => Event.Started(key, second),
        _ => Event.Ended(key, first),
        _ => Event.Ended(key, second),
        place => Event.Arrived(key, place)
      )
    }
    // What runs after a history, told from the history alone.
    def runs(history: List[Event[Int]], key: String): Set[Deletion] = history.foldLeft(Set.empty[Deletion]) {
      case (running, Event.Started(`key`, deletion)) => running + deletion
      case (running, Event.Ended(`key`, deletion))   => running - deletion
      case (running, _)                              => running
    }
    // The calls that wait no more after a history: their key has been free since they came.
    def gone(history: List[Event[Int]]): Set[Int] = history.zipWithIndex.collect {
      case (Event.Arrived(key, call), place)
          if (place + 1 to history.size).exists(end => runs(history.take(end), key).isEmpty) =>
        call
    }.toSet

    def check(history: List[Event[Int]], state: State[Int], before: Set[Int], left: Int): Int =
      if (left == 0) 1
      else
        kinds.map { kind =>
          val event           = kind(history.size)
          val events          = history :+ event
          val (next, command) = step(state, event)
          val calls = command match {
            case Command.Nothing            => Nil
            case Command.GoOn(call)         => List(call)
            case Command.ArriveAgain(calls) => calls
            case Command.GiveUp(call)       => fail(s"$events: $call is given up")
          }
          val after = gone(events)
          if (calls != (after -- before).toList.sorted) fail(s"$events: $calls wait no more")
          val busy = Set("a", "b").filter(runs(events, _).nonEmpty)
          if (next.keys.keySet != busy) fail(s"$events: the state has ${next.keys.keySet}, and $busy run")
          check(events, next, after, left - 1)
        }.sum
    check(Nil, State(), Set.empty, 5) shouldBe 100000
  }
}
