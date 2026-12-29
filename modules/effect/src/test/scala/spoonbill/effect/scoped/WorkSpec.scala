package spoonbill.effect.scoped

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

  private def child(s: State, uses: Id*): (State, Work) = {
    val (linked, commands) = step(s, LinkChild(uses.toSet))
    (linked, commands.collectFirst { case Run(w) => w }.get)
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
    assert(step(draining, LinkChild(Set(source))) == (draining, Set(Refuse)))
    assert(step(draining, End(source)) == (draining, Set.empty))
    val (releasing, _) = step(all, End(peer))
    assert(step(releasing, End(peer)) == (releasing, Set.empty))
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
    val (linked, branch) = child(live, outer)
    val (nested, inner) = open()
    val (stopping, signals) = step(linked, Finish(Exit.Canceled))
    assert(signals == Set(Stopped(Exit.Canceled), Interrupt(outer), Cancel(branch)))
    val (waiting, withheld) = step(stopping, Interrupted(outer))
    assert(withheld.isEmpty && outcome(waiting).isEmpty)
    val (signaled, _) = step(nested, Finish(Exit.Canceled))
    val (closing, actions) = step(signaled, Interrupted(inner))
    assert(actions == Set(Release(inner)))
    assert(step(waiting, Released(inner, None)) == (waiting, Set.empty))

    val failedClose = new Cause
    val (_, result) = step(closing, Released(inner, Some(failedClose)))
    val receipt = result.collectFirst { case Notify(value) => value }.get
    val (finalizing, close) = step(waiting, Exited(branch, receipt))
    assert(close == Set(ChildResult(branch, receipt), Release(outer)))
    assert(outcome(step(finalizing, Released(outer, None))._1).contains(Outcome(Exit.Canceled, Some(failedClose))))
  }
  it should "keep a session until an aborted inner opening and its stop signal have both settled" in {
    val (live, session) = open()
    val (parent, branch) = child(live, session)
    val (opening, acquire) = step(empty, Reserve)
    val rows = acquire.collectFirst { case Acquire(id) => id }.get
    val (stopping, signals) = step(parent, Finish(Exit.Canceled))
    assert(signals.contains(Cancel(branch)))
    val (held, nothing) = step(stopping, Interrupted(session))
    assert(nothing.isEmpty)
    val (inner, requested) = step(opening, Finish(Exit.Canceled))
    assert(requested.contains(StopOpening(rows)))
    val (aborted, pending) = step(inner, Aborted(rows, Exit.Canceled))
    assert(pending.isEmpty && outcome(aborted).isEmpty)
    assert(step(held, Released(session, None)) == (held, Set.empty))
    val (_, completed) = step(aborted, Interrupted(rows))
    val receipt = completed.collectFirst { case Notify(value) => value }.get
    val (closing, actions) = step(held, Exited(branch, receipt))
    assert(actions == Set(ChildResult(branch, receipt), Release(session)))
    assert(step(closing, Exited(branch, receipt)) == (closing, Set.empty))
  }

  it should "retire a session once its rows have ended" in {
    val (live, session) = open()
    val (linked, rows) = child(live, session)
    val (ending, held) = step(linked, End(session))
    assert(held.isEmpty)
    val (closing, commands) = step(ending, Exited(rows, done))
    assert(commands == Set(ChildResult(rows, done), Release(session)))
    assert(step(closing, Released(session, None))._2 == Set(Retired(session)))
  }

  it should "return a child failure to its caller without stopping a sibling or refusing the next child" in {
    val (withCaller, caller) = enter(empty)
    val (one, good) = child(withCaller)
    val (two, bad) = child(one)
    val failure = Outcome(Exit.Failed(new Cause))
    for (result <- List(failure, Outcome(Exit.Canceled), Outcome(Exit.Completed, Some(new Cause)))) {
      val (handled, answer) = step(two, Exited(bad, result))
      assert(answer == Set(ChildResult(bad, result)))
      assert(accepting(handled))
      assert(step(handled, Exited(bad, result)) == (handled, Set.empty))
      val (remaining, ok) = step(handled, Exited(good, done))
      assert(ok == Set(ChildResult(good, done)))
      val (next, third) = child(remaining)
      assert(third != bad && accepting(next))
    }
    // A caller that propagates the same failure now owns the decision to stop.
    val (returned, _) = step(two, Exited(bad, failure))
    val (stopped, commands) = step(returned, Exited(caller, failure))
    assert(commands == Set(Stopped(failure.exit), Cancel(good)))
    assert(step(stopped, LinkChild(Set.empty)) == (stopped, Set(Refuse)))
  }

  it should "send a hidden child cleanup error to the reporter only when distinct from the caller's error" in {
    val (parent, branch) = child(empty)
    val failed = new Cause
    val cleanup = new Cause
    for (exit <- List(Exit.Failed(failed), Exit.Canceled)) {
      val result = Outcome(exit, Some(cleanup))
      assert(step(parent, Exited(branch, result))._2 == Set(ChildResult(branch, result), Report(cleanup)))
    }
    val same = Outcome(Exit.Failed(failed), Some(failed))
    assert(step(parent, Exited(branch, same))._2 == Set(ChildResult(branch, same)))
  }

  "A propagated failure" should "preserve one occurrence and still report unrelated late work" in {
    val (withConsumer, consumer) = enter(empty)
    val (both, late) = enter(withConsumer)
    val primary = Exit.Failed(new Cause)
    val (stopping, _) = step(both, Finish(primary))
    val (remaining, first) = step(stopping, Exited(consumer, Outcome(primary)))
    assert(first.isEmpty)
    val other = new Cause
    val (_, last) = step(remaining, Exited(late, Outcome(Exit.Failed(other))))
    assert(last == Set(Report(other), Notify(Outcome(primary))))
  }

  it should "keep the cleanup error of a failed operation, before and after a stop" in {
    val failed = new Cause
    val cleanup = new Cause
    val both = Outcome(Exit.Failed(failed), Some(cleanup))
    val (running, op) = enter(empty)
    val (first, _) = step(running, Exited(op, both))
    assert(outcome(first).contains(both))
    val (two, late) = enter(running)
    val (stopping, _) = step(two, Finish(Exit.Canceled))
    val (waiting, reports) = step(stopping, Exited(op, both))
    assert(reports == Set(Report(failed)))
    // The first cleanup error is retained. Its return with the caller is no news.
    val (closed, last) = step(waiting, Exited(late, Outcome(Exit.Failed(cleanup))))
    assert(last == Set(Notify(Outcome(Exit.Canceled, Some(cleanup)))) && outcome(closed).nonEmpty)
  }

  it should "fail a successful operation on cleanup error and suppress a repeated cleanup report" in {
    val (live, source) = open()
    val (running, op) = enter(live)
    val error = new Cause
    val (stopping, commands) = step(running, Exited(op, Outcome(Exit.Completed, Some(error))))
    assert(commands == Set(Stopped(Exit.Failed(error)), Interrupt(source)))
    val (closing, _) = step(stopping, Interrupted(source))
    val (_, result) = step(closing, Released(source, Some(error)))
    assert(result == Set(Notify(Outcome(Exit.Failed(error), Some(error)))))
  }
}
