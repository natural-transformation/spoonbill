package spoonbill.effect.proposal

import org.scalatest.flatspec.AnyFlatSpec

final class PullSpec extends AnyFlatSpec {
  import ScopeMachine.{Command as SC, Event as SE, *}
  import PullMachine.{Command as PC, Event as PE, State as Reader, Demand, Turn, onScope, step as pull}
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
    for (old <- List(PE.Value(a), PE.Eof(a), PE.Failed(a, new Cause)))
      assert(pull(live, id, retry, old) == (retry, PC.Ignore))
    assert(pull(live, id, retry, PE.Value(b)) == (Idle, PC.Deliver(first)))
    val current = pull(live, id, Idle, PE.Begin(second, c))._1
    assert(pull(live, id, current, PE.Interrupted(first)) == (current, PC.Ignore))
  }

  it should "publish EOF only on matching retirement and replay it on later demand" in {
    val (live, id) = open()
    val d = new Demand
    val t = new Turn
    val (ending, command) = pull(live, id, Pending(d, t), PE.Eof(t))
    assert(command == PC.Retire)
    val (releasing, _) = step(live, SE.End(id))
    assert(pull(releasing, id, ending, PE.Begin(new Demand, new Turn)) == (ending, PC.Busy))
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
