package spoonbill.effect.scoped

import org.scalatest.flatspec.AnyFlatSpec

final class PullSpec extends AnyFlatSpec {
  import ScopeMachine.{Command as SC, Event as SE, *}
  import PullMachine.{Command as PC, Event as PE, State as Reader, Demand, StepDemand, Turn, onScope, step as pull}
  import Reader.*

  private def open(scope: State = initial(new Owner)): (State, Id) = {
    val (opening, actions) = step(scope, SE.Reserve)
    val id = actions.collectFirst { case SC.Acquire(id) => id }.get
    (step(opening, SE.Acquired(id))._1, id)
  }

  private def notify(id: Id, cursor: Reader, commands: Set[SC]): PullMachine.Decision = {
    // At most one decision in this commit can address a given reader.
    val changes = commands.iterator.map(onScope(id, cursor, _)).filter(_._2 != PC.Ignore).toList
    assert(changes.size == 1)
    changes.head
  }

  "A cursor" should "hold demand through skips, reject concurrent reads and ignore stale answers" in {
    val (live, id) = open()
    val first = new Demand
    val second = new Demand
    val a = new Turn
    val b = new Turn
    val c = new Turn
    val pending = pull(live, id, Idle, PE.Begin(first, a))._1
    val (retry, command) = pull(live, id, pending, PE.Skip(a, b))
    assert(command == PC.Read)
    assert(pull(live, id, retry, PE.Begin(second, c)) == (retry, PC.Busy))
    for (old <- List(PE.Value(a), PE.Eof(a), PE.Failed(a, new Cause), PE.Skip(a, c)))
      assert(pull(live, id, retry, old) == (retry, PC.Ignore))
    val (idle, delivered) = pull(live, id, retry, PE.Value(b))
    assert(idle == Idle && delivered == PC.Deliver(first))
    val current = pull(live, id, idle, PE.Begin(second, c))._1
    assert(current == Pending(second, c))
    assert(pull(live, id, current, PE.Interrupted(first)) == (current, PC.Ignore))
  }

  it should "keep a consumer step exclusive from delivery until its own return" in {
    val (first, id) = open()
    val (live, other) = open(first)
    val d = new StepDemand
    val t = new Turn
    val next = new StepDemand
    val nextTurn = new Turn
    val begin = PE.Begin(next, nextTurn)
    val (pending, _) = pull(live, id, Idle, PE.Begin(d, t))
    assert(pull(live, id, pending, PE.Value(new Turn)) == (pending, PC.Ignore))
    val (busy, delivered) = pull(live, id, pending, PE.Value(t))
    val (running, actions) = step(live, SE.Enter(Set(id, other)))
    val work = actions.collectFirst { case SC.Run(w) => w }.get
    assert(busy == Stepping(d) && delivered == PC.Deliver(d))
    assert(pull(running, id, busy, PE.Begin(new Demand, new Turn)) == (busy, PC.Busy))
    assert(pull(running, id, busy, begin) == (busy, PC.Busy))
    // Sharing a resource dependency does not make another cursor busy.
    assert(pull(running, other, Idle, PE.Begin(new Demand, new Turn))._2 == PC.Read)
    for (late <- List(PE.Eof(t), PE.Value(t), PE.Interrupted(d), PE.StepExited(next)))
      assert(pull(running, id, busy, late) == (busy, PC.Ignore))

    val (done, _) = step(running, SE.Exited(work, Outcome(Exit.Completed)))
    val (idle, resume) = pull(done, id, busy, PE.StepExited(d))
    assert(idle == Idle && resume == PC.Continue)
    assert(pull(done, id, idle, PE.StepExited(d)) == (idle, PC.Ignore))
    val (waiting, read) = pull(done, id, idle, begin)
    assert(read == PC.Read)
    val second = pull(done, id, waiting, PE.Value(nextTurn))._1
    assert(second == Stepping(next))
    assert(pull(done, id, second, PE.StepExited(d)) == (second, PC.Ignore))
  }

  it should "never resume a stopped loop or settle its delivered value twice" in {
    val (live, id) = open()
    val d = new StepDemand
    val t = new Turn
    val (busy, _) = pull(live, id, Pending(d, t), PE.Value(t))
    val (running, actions) = step(live, SE.Enter(Set(id)))
    val work = actions.collectFirst { case SC.Run(w) => w }.get
    val (stopping, stop) = step(running, SE.Finish(Exit.Canceled))
    assert(stop.contains(SC.Stopped(Exit.Canceled)))
    assert(onScope(id, busy, SC.Stopped(Exit.Canceled)) == (busy, PC.Ignore))
    assert(pull(stopping, id, busy, PE.Begin(new Demand, new Turn)) == (busy, PC.Refuse))
    assert(pull(stopping, id, busy, PE.Eof(t)) == (busy, PC.Ignore))
    val (done, _) = step(stopping, SE.Exited(work, Outcome(Exit.Completed)))
    assert(pull(done, id, busy, PE.StepExited(d)) == (Idle, PC.Ignore))

    // A failure in the step itself stops the scope before deciding whether to continue.
    val failure = Exit.Failed(new Cause)
    val (failed, notices) = step(running, SE.Exited(work, Outcome(failure)))
    assert(notices.contains(SC.Stopped(failure)))
    assert(pull(failed, id, busy, PE.StepExited(d)) == (Idle, PC.Ignore))
  }

  it should "keep a queue handoff to a consumer step busy without an idle gap" in {
    import QueueReadMachine as Q
    val (live, id) = open()
    val d = new StepDemand
    val t = new Turn
    val pending = Pending(d, t)
    val attached = Q.attach(Q.State.Free, live, id).get
    val waiting = Q.register(attached, live, pending, t).get
    val handoff = Q.take(waiting, live, pending).get
    assert(handoff == Q.Handoff(attached, Stepping(d), d))
    assert(pull(live, id, handoff.cursor, PE.Begin(new Demand, new Turn))._2 == PC.Busy)
    assert(Q.take(waiting, live, handoff.cursor).isEmpty)
  }

  it should "publish EOF only on matching retirement and replay it on later demand" in {
    val (live, id) = open()
    val d = new Demand
    val t = new Turn
    val (ending, command) = pull(live, id, Pending(d, t), PE.Eof(t))
    assert(command == PC.Retire)
    val (releasing, _) = step(live, SE.End(id))
    assert(pull(releasing, id, ending, PE.Begin(new Demand, new Turn)) == (ending, PC.Busy))
    assert(pull(releasing, id, Idle, PE.Begin(new Demand, new Turn)) == (Idle, PC.Refuse))
    assert(pull(releasing, id, Pending(d, t), PE.Value(t)) == (Pending(d, t), PC.Ignore))
    assert(onScope(id, ending, SC.Retired(open()._2)) == (ending, PC.Ignore))
    val (active, ack) = step(releasing, SE.Released(id, None))
    assert(notify(id, ending, ack) == (Exhausted, PC.DeliverEnd(d)))
    val next = new Demand
    assert(pull(active, id, Exhausted, PE.Begin(next, new Turn)) == (Exhausted, PC.DeliverEnd(next)))
  }

  it should "answer every pending or ending reader once when the host stops" in {
    val (first, x) = open()
    val (live, y) = open(first)
    val (releasing, _) = step(live, SE.End(y))
    val d = new Demand
    val t = new Turn
    val other = new Demand
    val cause = new Cause
    for (reason <- List(Exit.Canceled, Exit.Completed, Exit.Failed(cause))) {
      val (stopping, actions) = step(releasing, SE.Finish(reason))
      val expected: Abnormal = if (reason == Exit.Failed(cause)) Exit.Failed(cause) else Exit.Canceled
      val pending = Pending(d, t)
      assert(pull(stopping, x, pending, PE.Value(t)) == (pending, PC.Ignore))
      assert(pull(stopping, x, pending, PE.Begin(other, t)) == (pending, PC.Refuse))
      assert(notify(x, pending, actions) == (Idle, PC.Settle(d, expected)))
      assert(notify(y, Ending(other), actions) == (Idle, PC.Settle(other, expected)))
      assert(onScope(x, Idle, SC.Stopped(reason)) == (Idle, PC.Ignore))
      val (_, late) = step(stopping, SE.Released(y, None))
      assert(!late.contains(SC.Retired(y)))
    }
  }

  it should "settle the original reader too when a read fails or its caller interrupts" in {
    val (live, id) = open()
    val d = new Demand
    val t = new Turn
    val cause = new Cause
    def check(event: PE, why: Abnormal): Unit = {
      val (retained, ask) = pull(live, id, Pending(d, t), event)
      assert(ask == PC.StopScope(why))
      val (_, stop) = step(live, SE.Finish(why))
      assert(notify(id, retained, stop) == (Idle, PC.Settle(d, why)))
    }
    check(PE.Failed(t, cause), Exit.Failed(cause))
    check(PE.Interrupted(d), Exit.Canceled)
    val (retiring, _) = step(live, SE.End(id))
    val (retained, ask) = pull(retiring, id, Ending(d), PE.Interrupted(d))
    assert(ask == PC.StopScope(Exit.Canceled))
    val (_, stop) = step(retiring, SE.Finish(Exit.Canceled))
    assert(notify(id, retained, stop) == (Idle, PC.Settle(d, Exit.Canceled)))
  }

  it should "turn a failed close into a failed read and retain the release failure" in {
    val (live, id) = open()
    val d = new Demand
    val failure = new Cause
    val (retiring, _) = step(live, SE.End(id))
    val (closed, stop) = step(retiring, SE.Released(id, Some(failure)))
    assert(notify(id, Ending(d), stop) == (Idle, PC.Settle(d, Exit.Failed(failure))))
    assert(outcome(closed).contains(Outcome(Exit.Failed(failure), Some(failure))))
  }
}
