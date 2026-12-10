package spoonbill.state

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import RepositoryDeletionMachine.*

class RepositoryDeletionMachineSpec extends AnyFlatSpec with Matchers {

  private val (first, second) = (new Deletion, new Deletion)

  /** A call for the key "a", or for another one. Its name is its place. */
  private def arrived(place: Int, key: String = "a", writes: Boolean = false): Event[Int] =
    Event.Arrived(Turn(key, place, writes), place)

  private def read(place: Int): Turn  = Turn("a", place, writes = false)
  private def write(place: Int): Turn = Turn("a", place, writes = true)

  /** Takes the events in turn. Returns the state, and the commands. */
  private def run(events: Event[Int]*): (State[Int], List[Command[Int]]) =
    events.foldLeft((State[Int](), List.empty[Command[Int]])) { case ((state, commands), event) =>
      val (next, command) = step(state, event)
      (next, commands :+ command)
    }

  "A call" should "go on at once when no deletion of its key runs" in {
    run(arrived(1))._2 shouldBe List(Command.GoOn(1))
    run(Event.Started("b", first), arrived(1))._2 shouldBe List(Command.Nothing, Command.GoOn(1))
  }

  it should "wait for the deletion of its key, behind the calls that came before it" in {
    run(
      Event.Started("a", first),
      arrived(1),
      arrived(2),
      Event.Ended("a", first)
    ) shouldBe (State(), List(Command.Nothing, Command.Nothing, Command.Nothing, Command.ArriveAgain(List(1, 2))))
  }

  it should "wait for a deletion that starts while it waits" in {
    run(
      Event.Started("a", first),
      arrived(1),
      Event.Started("a", second),
      Event.Ended("a", first),
      Event.Ended("a", second)
    ) shouldBe (State(), List.fill(4)(Command.Nothing) :+ Command.ArriveAgain(List(1)))
  }

  it should "keep its place when it arrives again" in {
    // The calls 1 and 2 waited, and find another deletion. The call 3 has come meanwhile.
    run(Event.Started("a", first), arrived(3), arrived(2), arrived(1), Event.Ended("a", first))._2.last shouldBe
      Command.ArriveAgain(List(1, 2, 3))
  }

  it should "be given up when it is the oldest of those that wait and too many do" in {
    val (full, _) = run(Event.Started("a", first) +: (2 to MaxWaiting + 1).map(arrived(_))*)
    full.keys("a").waiting should have size 16
    val (next, command) = step(full, arrived(18))
    command shouldBe Command.GiveUp(2)
    step(next, arrived(19, "b"))._2 shouldBe Command.GoOn(19)
    step(next, Event.Ended("a", first))._2 shouldBe Command.ArriveAgain((3 to 18).toList)
    // An old call that arrives again, after newer ones have come.
    step(full, arrived(1)) shouldBe (full, Command.GiveUp(1))
  }

  it should "wait no more when it has finished" in {
    run(Event.Started("a", first), arrived(1), arrived(2), Event.Finished(read(1)), Event.Ended("a", first))._2.last shouldBe
      Command.ArriveAgain(List(2))
  }

  it should "be disturbed by a deletion of its key that starts while it runs" in {
    val (runs, _) = run(arrived(1), arrived(2, "b"))
    undisturbed(runs, read(1)) shouldBe true
    val (deleting, _) = step(runs, Event.Started("a", first))
    undisturbed(deleting, read(1)) shouldBe false
    undisturbed(deleting, Turn("b", 2, writes = false)) shouldBe true
    // Also when the deletion has ended before the call.
    undisturbed(step(deleting, Event.Ended("a", first))._1, read(1)) shouldBe false
  }

  it should "be disturbed while a disturbed call runs that writes" in {
    val (state, _) = run(arrived(1, writes = true), Event.Started("a", first), Event.Ended("a", first), arrived(2))
    undisturbed(state, read(2)) shouldBe false
    // Another write beside the first one does the same when the first one has ended.
    val (two, _) = run(
      List(arrived(1, writes = true), Event.Started("a", first), Event.Ended("a", first)) ++
        List(arrived(2, writes = true), Event.Finished(write(1)), arrived(3))*
    )
    List(write(2), read(3)).filter(undisturbed(two, _)) shouldBe Nil
    val (after, _) = step(step(two, Event.Finished(write(2)))._1, arrived(4))
    undisturbed(after, read(4)) shouldBe true
  }

  it should "not be disturbed by a call that only reads, or by a write without a deletion" in {
    val (reads, _) = run(arrived(1), Event.Started("a", first), Event.Ended("a", first), arrived(2))
    undisturbed(reads, read(2)) shouldBe true
    val (writes, _) = run(arrived(1, writes = true), arrived(2), arrived(3, writes = true))
    List(write(1), read(2), write(3)).forall(undisturbed(writes, _)) shouldBe true
  }

  it should "leave nothing behind when it has finished" in {
    run(arrived(1), Event.Finished(read(1)))._1 shouldBe State()
    run(Event.Finished(read(1)))._1 shouldBe State()
  }

  "A deletion" should "end once" in {
    // The second end of the first deletion does not count for the second deletion.
    run(
      Event.Started("a", first),
      Event.Started("a", second),
      arrived(1),
      Event.Ended("a", first),
      Event.Ended("a", first)
    )._2 shouldBe List.fill(5)(Command.Nothing)
    run(Event.Started("a", first), Event.Ended("a", first), Event.Ended("a", first)) shouldBe
      (State(), List(Command.Nothing, Command.ArriveAgain(Nil), Command.Nothing))
  }

  "Every history of five events" should "let go of each call once, and know which calls are disturbed" in {
    type History = List[Event[Int]]
    // A call is known by its place in the history. One that finishes is the last of its key.
    def lastCall(history: History, key: String): Turn =
      history.collect { case Event.Arrived(turn @ Turn(`key`, _, _), _) => turn }.lastOption.getOrElse(Turn(key, -1, writes = false))
    val kinds: Vector[History => Event[Int]] = Vector("a", "b").flatMap { key =>
      Vector[History => Event[Int]](
        _ => Event.Started(key, first),
        _ => Event.Started(key, second),
        _ => Event.Ended(key, first),
        _ => Event.Ended(key, second),
        history => arrived(history.size, key),
        history => arrived(history.size, key, writes = true),
        history => Event.Finished(lastCall(history, key))
      )
    }
    // What a history says by itself. First: the deletions of a key that run after it.
    def runs(history: History, key: String): Set[Deletion] = history.foldLeft(Set.empty[Deletion]) {
      case (running, Event.Started(`key`, deletion)) => running + deletion
      case (running, Event.Ended(`key`, deletion))   => running - deletion
      case (running, _)                              => running
    }
    // The calls that wait no more: the key was free when they came or since, and they had not finished before.
    def gone(history: History): Set[Int] = history.zipWithIndex.collect {
      case (Event.Arrived(turn, call), place)
          if (place + 1 to history.size).find(end => runs(history.take(end), turn.key).isEmpty).exists { end =>
            !history.slice(place + 1, end).contains(Event.Finished(turn))
          } =>
        call
    }.toSet
    // The calls that run: the key was free when they came, and they have not finished.
    def running(history: History): Set[Turn] = history.zipWithIndex.collect {
      case (Event.Arrived(turn, _), place)
          if runs(history.take(place), turn.key).isEmpty && !history.drop(place).contains(Event.Finished(turn)) =>
        turn
    }.toSet
    // A call is disturbed if a deletion starts while it runs, or if a disturbed call that writes ran when it came.
    def disturbed(history: History, turn: Turn): Boolean = {
      val before = history.take(turn.place.toInt)
      history.drop(turn.place.toInt).exists { case Event.Started(key, _) => key == turn.key; case _ => false } ||
      running(before).exists(other => other.key == turn.key && other.writes && disturbed(before, other))
    }
    def quiet(history: History): Set[Turn] = running(history).filterNot(disturbed(history, _))

    def check(history: History, state: State[Int], before: Set[Int], left: Int): Int =
      if (left == 0) 1
      else
        kinds.map { kind =>
          val event           = kind(history)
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
          val turns = events.collect { case Event.Arrived(turn, _) => turn }
          if (turns.filter(undisturbed(next, _)).toSet != quiet(events)) fail(s"$events: $next")
          val busy = Set("a", "b").filter { key =>
            runs(events, key).nonEmpty || quiet(events).exists(_.key == key) || running(events).exists(turn => turn.key == key && turn.writes)
          }
          if (next.keys.keySet != busy) fail(s"$events: the state has ${next.keys.keySet}, and $busy are busy")
          check(events, next, after, left - 1)
        }.sum
    check(Nil, State(), Set.empty, 5) shouldBe 537824
  }
}
