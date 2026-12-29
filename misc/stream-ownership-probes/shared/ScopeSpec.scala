package spoonbill.effect.proposal

import org.scalatest.flatspec.AnyFlatSpec
import spoonbill.effect.StreamMergeMachine

final class ScopeSpec extends AnyFlatSpec {
  import ScopeMachine.{initial as start, *}, Event.*, Command.*

  private def initial = start(new Owner)

  private def reserve(s: State): (State, Id) = {
    val (after, commands) = step(s, Reserve)
    commands.toList match {
      case List(Acquire(id)) => (after, id)
      case other             => fail(s"Expected one acquisition, got $other")
    }
  }

  "The public boundary" should "accept plans and reject cursors as flatMap results" in {
    assertCompiles("""
      import spoonbill.effect.proposal.*
      def ok[F[_]](s: Stream[F, Int]) = s.flatMap(_ => s)
    """)
    assertDoesNotCompile("""
      import spoonbill.effect.proposal.*
      def bad[F[_]](s: Stream[F, Int], c: Cursor[F, Int]) = s.flatMap(_ => c)
    """)
    assertDoesNotCompile("""
      import spoonbill.effect.proposal.*
      def bad[F[_]](s: Stream[F, Int]) = s.pull()
    """)
    assertDoesNotCompile("""
      import spoonbill.effect.proposal.*
      def bad[F[_]](c: Cursor[F, Int]) = c.close()
    """)
    assertDoesNotCompile("""
      import spoonbill.effect.proposal.*
      def bad[F[_]](s: Stream[F, Int], offer: OneShot[F, Int]) = s.flatMap(_ => offer)
    """)
    assert(Width.from(0).isEmpty && Width.from(-1).isEmpty)
    assert(Width.from(1).contains(Width.one))
  }

  it should "build an inert plan and give flatMap exactly one child slot" in {
    val input = Stream.Values[Option, Int](Vector(1, 2))
    val plan = input.flatMap[Int](_ => fail("opened while composing"))
    plan match {
      case Stream.Interleave(source, width, _) =>
        assert(source == input && width == Width.one)
      case _ => fail("flatMap must use the same interleaving rule")
    }
    val appended = plan ++ fail("evaluated the right plan too early")
    assert(appended.isInstanceOf[Stream.Append[?, ?]])
  }

  "A scope" should "release a late acquisition without ever publishing it" in {
    val (opening, id) = reserve(initial)
    val (stopping, stop) = step(opening, Finish(Exit.Canceled))
    assert(stop == Set(Stopped(Exit.Canceled), StopOpening(id)))
    assert(step(stopping, Reserve) == (stopping, Set(Refuse)))
    val (signaled, _) = step(stopping, Interrupted(id))
    val (draining, late) = step(signaled, Acquired(id))
    assert(late == Set(Release(id)) && !permits(draining, id))
    assert(step(draining, Finish(Exit.Completed)) == (draining, Set.empty))
    val result = Outcome(Exit.Canceled, None)
    val (closed, notice) = step(draining, Released(id, None))
    assert(outcome(closed).contains(result) && notice == Set(Notify(result)))
    assert(step(closed, Released(id, None)) == (closed, Set.empty))
    assert(step(closed, Reserve) == (closed, Set(Refuse)))
  }

  it should "wait for the opening stop action before disposing a late handle" in {
    val (opening, id) = reserve(initial)
    val (stopping, _) = step(opening, Finish(Exit.Canceled))
    val (arrived, withheld) = step(stopping, Acquired(id))
    assert(withheld.isEmpty && !permits(arrived, id))
    assert(step(arrived, Released(id, None)) == (arrived, Set.empty))
    val error = new Cause
    val (disposing, commands) = step(arrived, Interrupted(id, Some(error)))
    assert(commands == Set(Release(id)))
    assert(step(disposing, Interrupted(id)) == (disposing, Set.empty))
    val (closed, _) = step(disposing, Released(id, None))
    assert(outcome(closed).contains(Outcome(Exit.Canceled, Some(error))))
  }

  it should "keep a failed rollback visible if cancellation won during open" in {
    val (opening, id) = reserve(initial)
    val (closing, _) = step(opening, Finish(Exit.Canceled))
    val rollback = new Cause
    val result = Outcome(Exit.Canceled, Some(rollback))
    val original = new Cause
    val (waiting, error) = step(closing, Aborted(id, Exit.Failed(original), Some(rollback)))
    assert(outcome(waiting).isEmpty && error == Set(Report(original)))
    val (closed, notice) = step(waiting, Interrupted(id))
    assert(outcome(closed).contains(result) && notice == Set(Notify(result)))
  }

  it should "signal every opening of the same owner when stop wins" in {
    val (first, a) = reserve(initial)
    val (both, b) = reserve(first)
    val (stopping, signals) = step(both, Finish(Exit.Canceled))
    assert(signals == Set(Stopped(Exit.Canceled), StopOpening(a), StopOpening(b)))
    val (late, noRelease) = step(stopping, Acquired(b))
    assert(noRelease.isEmpty)
    val (draining, release) = step(late, Interrupted(b))
    assert(release == Set(Release(b)))
    val (waiting, _) = step(draining, Released(b, None))
    assert(outcome(waiting).isEmpty)
    val (aborting, _) = step(waiting, Interrupted(a))
    val (closed, _) = step(aborting, Aborted(a, Exit.Canceled))
    assert(outcome(closed).contains(Outcome(Exit.Canceled, None)))
  }

  it should "complete an early return only after the remaining live input releases" in {
    val (opening, id) = reserve(initial)
    val (open, _) = step(opening, Acquired(id))
    val (closing, commands) = step(open, Finish(Exit.Completed))
    assert(commands == Set(Stopped(Exit.Completed), Interrupt(id)) && outcome(closing).isEmpty)
    assert(step(closing, Finish(Exit.Canceled)) == (closing, Set.empty))
    assert(step(closing, Released(id, None)) == (closing, Set.empty))
    val (releasing, release) = step(closing, Interrupted(id))
    assert(release == Set(Release(id)))
    val (closed, notice) = step(releasing, Released(id, None))
    assert(outcome(closed).exists(_.succeeded))
    assert(notice == Set(Notify(Outcome(Exit.Completed, None))))
  }

  it should "ignore old completions when a width-one slot is reused" in {
    val slot = StreamMergeMachine.Slots(1)
    val (a, first) = reserve(initial)
    val (live, _) = step(a, Acquired(first))
    val occupied = slot.opened(0)
    assert(permits(live, first))
    val (retiring, commands) = step(live, End(first))
    assert(commands == Set(Release(first)) && !permits(retiring, first))
    val (available, _) = step(retiring, Released(first, None))
    val (vacant, _) = occupied.retired(0, StreamMergeMachine.Child.Existing)
    assert(vacant == slot)
    val (b, second) = reserve(available)
    val (now, _) = step(b, Acquired(second))
    assert(first != second && permits(now, second) && !permits(now, first))
    for (old <- List(End(first), Released(first, None), Acquired(first)))
      assert(step(now, old) == (now, Set.empty))
  }

  it should "use the first failure and wait for every release, even if one fails" in {
    val (first, x) = reserve(initial)
    val (second, y) = reserve(step(first, Acquired(x))._1)
    val live = step(second, Acquired(y))._1
    val error = new Cause
    val closeError = new Cause
    val (stopping, actions) = step(live, Finish(Exit.Failed(error)))
    assert(actions == Set(Stopped(Exit.Failed(error)), Interrupt(x), Interrupt(y)))
    val (firstRelease, _) = step(stopping, Interrupted(x))
    val (both, _) = step(firstRelease, Interrupted(y))
    val (waiting, effects) = step(both, Released(y, Some(closeError)))
    assert(effects.isEmpty && !permits(waiting, x))
    assert(step(waiting, Finish(Exit.Canceled)) == (waiting, Set.empty))
    val result = Outcome(Exit.Failed(error), Some(closeError))
    val secondary = new Cause
    val (closed, notice) = step(waiting, Released(x, Some(secondary)))
    assert(outcome(closed).contains(result) && notice == Set(Notify(result), Report(secondary)))
  }

  it should "conserve acquisitions under all interleavings of stop and two independent inputs" in {
    val (first, x) = reserve(initial)
    val (both, y) = reserve(first)
    // Independent oracle. For each reservation the factory either succeeds
    // or rolls back. The two can finish, end and release in either order.
    def histories(id: Id): List[List[Event]] =
      List(List(Acquired(id), End(id), Interrupted(id), Released(id, None)), List(Aborted(id, Exit.Canceled), Interrupted(id)))
    def interleave(a: List[Event], b: List[Event]): List[List[Event]] = (a, b) match {
      case (Nil, _) => List(b)
      case (_, Nil) => List(a)
      case (h :: t, k :: u) => interleave(t, b).map(h :: _) ++ interleave(a, u).map(k :: _)
    }
    val cases = for {
      a <- histories(x)
      b <- histories(y)
      events <- interleave(a, b)
      trace <- interleave(events, List(Finish(Exit.Canceled)))
    } yield trace
    assert(cases.size == 870)
    cases.foreach { trace =>
      val (state, log) = trace.zipWithIndex.foldLeft((both, List.empty[Command])) {
        case ((before, seen), (event, i)) =>
          val (after, emitted) = step(before, event)
          val prefix = trace.take(i + 1)
          def stops(e: Event) = e match {
            case Finish(_) | Aborted(_, _, _) => true
            case _ => false
          }
          val settled = prefix.collect {
            case Released(id, _)  => id
            case Aborted(id, _, _) => id
          }
          val firstStop = prefix.indexWhere(stops)
          val signaled = Set(x, y).filter { id =>
            firstStop >= 0 && !prefix.take(firstStop + 1).exists {
              case End(k)           => id == k
              case Aborted(k, _, _) => id == k
              case _                => false
            }
          }
          val complete = firstStop >= 0 && settled.toSet == Set(x, y) &&
            signaled.forall(id => prefix.contains(Interrupted(id)))
          if (firstStop >= 0 && firstStop < i) assert(!emitted.exists(_.isInstanceOf[Admit]))
          assert(outcome(after).isDefined == complete)
          (after, seen ++ emitted)
      }
      assert(outcome(state).contains(Outcome(Exit.Canceled, None)))
      assert(log.count(_.isInstanceOf[Stopped]) == 1)
      assert(log.count(_.isInstanceOf[Notify]) == 1)
      for (id <- List(x, y)) {
        val owned = trace.contains(Acquired(id))
        assert(log.count(_ == Release(id)) == (if (owned) 1 else 0))
      }
    }
  }
}
