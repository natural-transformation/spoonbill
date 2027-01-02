package spoonbill.server.internal.services

import org.scalatest.funsuite.AnyFunSuite

final class ListenerMachineSpec extends AnyFunSuite {
  import ListenerMachine.*

  test("late work reaches no admission bound but a drain must await every receipt") {
    val pending = (1 to 1000).foldLeft(initial[Int]) { (state, id) =>
      val active = state.register(id, 1).get
      assert(active.register(id + 1, 1).isEmpty)
      active.disconnected(id, pending = true)
    }
    assert(pending.connected.isEmpty && pending.settling == 1000)
    assert(pending.next(1) == Permit.Accept)
    val stopped = pending.register(1001, 1).get.draining.unbound.disconnected(1001, pending = false)
    assert(stopped.noMoreSockets && !stopped.complete)
    val last = (1 to 999).foldLeft(stopped)((state, _) => state.settled)
    assert(!last.complete && last.settled.complete)
  }

  test("neither a late accept nor a late receipt can reopen a stopped listener") {
    val active = initial[Int].register(1, 2).get
    for (stopped <- List(active.unbound, active.draining, active.unbound.draining, active.draining.unbound)) {
      assert(stopped.register(2, 2).isEmpty)
      val first = stopped.disconnected(1, pending = true).settled
      val second = stopped.disconnected(1, pending = false)
      assert(first == second && first.complete)
      assert(first.next(2) == Permit.Stop)
    }
  }

  test("a positive read or write refreshes the deadline, a stale tick or EOF does not") {
    val recent = step(Activity.Live(0), Event.Moved(100, 1))
    assert(recent == Activity.Live(100))
    assert(step(recent, Event.Check(99, 5)) == recent)
    assert(step(recent, Event.Moved(99, 1)) == recent)
    assert(step(recent, Event.Moved(104, -1)) == recent)
    assert(step(recent, Event.Check(104, 5)) == recent)
    val expired = step(recent, Event.Check(105, 5))
    assert(expired == Activity.Closed)
    assert(step(expired, Event.Moved(106, 1)) == Activity.Closed)
  }
}
