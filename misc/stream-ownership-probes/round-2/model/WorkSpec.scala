package spoonbill.effect.proposal

import org.scalatest.flatspec.AnyFlatSpec

final class WorkSpec extends AnyFlatSpec {
  import ScopeMachine.*, Event.*, Command.*
  private val done = Outcome(Exit.Completed)
  private def empty = initial(new Owner)

  private def open(s: State = empty): (State, Id) = {
    val (opening, commands) = step(s, Reserve)
    val id = commands.collectFirst { case Acquire(id) => id }.get
    (step(opening, Acquired(id))._1, id)
  }

  private def enter(s: State, uses: Id*): (State, Work) = {
    val (running, commands) = step(s, Enter(uses.toSet))
    (running, commands.collectFirst { case Run(w) => w }.get)
  }

  "A running callback" should "protect its input even before the callback returns an effect" in {
    val (live, file) = open()
    val (inside, use) = enter(live, file) // Enter commits before calling f(a).
    val (stopping, stop) = step(inside, Finish(Exit.Canceled))
    assert(stop == Set(Stopped(Exit.Canceled), Interrupt(file)))
    val (waiting, effects) = step(stopping, Interrupted(file))
    assert(effects.isEmpty && outcome(waiting).isEmpty)
    assert(step(waiting, Enter(Set(file))) == (waiting, Set(Refuse)))
    assert(step(waiting, Released(file, None)) == (waiting, Set.empty))

    // No cancel token ever arrives for a plain Future.
    val (releasing, close) = step(waiting, Exited(use, done))
    assert(close == Set(Release(file)))
    assert(step(releasing, Exited(use, done)) == (releasing, Set.empty))
    val (closed, _) = step(releasing, Released(file, None))
    assert(outcome(closed).contains(Outcome(Exit.Canceled)))
  }

  it should "cancel exactly once whether the native token arrives before or after stop" in {
    val (running, work) = enter(empty)
    for (events <- List[Event](Attached(work), Finish(Exit.Canceled), Exited(work, done)).permutations) {
      val (_, seen) = events.zipWithIndex.foldLeft((running, List.empty[Command])) {
        case ((before, seen), (event, i)) =>
          val (after, issued) = step(before, event)
          val prefix = events.take(i + 1)
          val finished = prefix.contains(Finish(Exit.Canceled)) && prefix.contains(Exited(work, done))
          assert(outcome(after).isDefined == finished)
          assert(step(after, event) == (after, Set.empty))
          (after, seen ++ issued)
      }
      val leftLast = events.last == Exited(work, done)
      assert(seen.count(_ == Cancel(work)) == (if (leftLast) 1 else 0))
      assert(seen.count(_.isInstanceOf[Notify]) == 1)
    }
  }

  it should "authorize only live dependencies and release independent members promptly" in {
    val (first, source) = open()
    val (second, sink) = open(first)
    val (all, peer) = open(second)
    val (busy, writing) = enter(all, source, sink)
    val (both, mapping) = enter(busy, source)
    assert(step(both, Enter(Set(open()._2))) == (both, Set(Refuse)))
    val (draining, none) = step(both, End(source))
    assert(none.isEmpty && !permits(draining, source))
    assert(step(draining, Enter(Set(source))) == (draining, Set(Refuse)))
    val (stopping, signals) = step(draining, Finish(Exit.Canceled))
    assert(signals == Set(Stopped(Exit.Canceled), Interrupt(source), Interrupt(sink), Interrupt(peer)))
    val (one, _) = step(stopping, Interrupted(source))
    val (two, _) = step(one, Interrupted(sink))
    val (three, immediate) = step(two, Interrupted(peer))
    assert(immediate == Set(Release(peer)))
    val (last, releaseSink) = step(three, Exited(writing, done))
    assert(releaseSink == Set(Release(sink)))
    assert(step(last, Exited(mapping, done))._2 == Set(Release(source)))
  }

  it should "discard stale work exits and preserve the original error on a synchronous throw" in {
    val (live, source) = open()
    val (a, old) = enter(live, source)
    val (ready, _) = step(a, Exited(old, done))
    val (b, next) = enter(ready, source)
    assert(old != next)
    val error = new Cause
    val failed = Outcome(Exit.Failed(error))
    assert(step(b, Exited(old, failed)) == (b, Set.empty))
    val (stopping, signals) = step(b, Exited(next, failed))
    assert(signals == Set(Stopped(failed.exit), Interrupt(source)))
    val interruptError = new Cause
    val closeError = new Cause
    val (releasing, _) = step(stopping, Interrupted(source, Some(interruptError)))
    val (closed, reports) = step(releasing, Released(source, Some(closeError)))
    assert(outcome(closed).contains(Outcome(Exit.Failed(error), Some(interruptError))))
    assert(reports.contains(Report(closeError)))
  }

  "A successful sink bracket" should "release its destination while the surrounding scope stays open" in {
    val (sourceOnly, source) = open()
    val (both, sink) = open(sourceOnly)
    val (usingSink, write) = enter(both, sink)
    // The consumer returned. Declare the end of the bracket and its last use
    // in the same commit, then complete useResource only on Retired(sink).
    val (ending, held) = step(usingSink, End(sink))
    assert(held.isEmpty)
    val (closing, close) = step(ending, Exited(write, done))
    assert(close == Set(Release(sink)))
    val (remaining, ack) = step(closing, Released(sink, None))
    assert(ack == Set(Retired(sink)))
    assert(permits(remaining, source) && !permits(remaining, sink))
  }

  "A nested traversal" should "interrupt the outer immediately and close it only after the child exits" in {
    val (live, outer) = open()
    val (running, child) = enter(live, outer)
    val (linked, _) = step(running, Attached(child))
    val (nested, inner) = open()
    val (stopping, signals) = step(linked, Finish(Exit.Canceled))
    assert(signals == Set(Stopped(Exit.Canceled), Interrupt(outer), Cancel(child)))
    val (waiting, withheld) = step(stopping, Interrupted(outer))
    assert(withheld.isEmpty && outcome(waiting).isEmpty)
    val (signaled, _) = step(nested, Finish(Exit.Canceled))
    val (closing, actions) = step(signaled, Interrupted(inner))
    assert(actions == Set(Release(inner)))
    assert(step(waiting, Released(inner, None)) == (waiting, Set.empty))

    val failedClose = new Cause
    val (_, result) = step(closing, Released(inner, Some(failedClose)))
    val receipt = result.collectFirst { case Notify(value) => value }.get
    val (finalizing, close) = step(waiting, Exited(child, receipt))
    assert(close == Set(Release(outer)))
    assert(outcome(step(finalizing, Released(outer, None))._1).contains(Outcome(Exit.Canceled, Some(failedClose))))
  }
}
