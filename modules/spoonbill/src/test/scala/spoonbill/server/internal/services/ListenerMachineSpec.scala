package spoonbill.server.internal.services

import org.scalatest.funsuite.AnyFunSuite

final class ListenerMachineSpec extends AnyFunSuite {
  import ListenerMachine.*

  test("socket capacity returns before a late route settles, with a bound on unpaid cleanup") {
    val one = initial[Int].register(1, 1).get
    assert(one.register(2, 1).isEmpty)
    val two = one.disconnected(1).register(2, 1).get
    val pending = two.disconnected(2)
    assert(pending.connected.isEmpty && pending.settling == Set(1, 2))
    assert(pending.next(1) == Permit.Wait && pending.register(3, 1).isEmpty)
    val three = pending.settled(2).register(3, 1).get
    assert(three.connected == Set(3) && three.settling == Set(1))
    val stopped = three.draining.unbound
    assert(!stopped.complete && !stopped.settled(3).complete)
    assert(stopped.settled(3).settled(1).complete)
  }

  test("neither a late accept nor out-of-order close notifications can reopen a drained listener") {
    val active = initial[Int].register(1, 2).get
    for (stopped <- List(active.unbound, active.draining, active.unbound.draining, active.draining.unbound)) {
      assert(stopped.register(2, 2).isEmpty)
      val first = stopped.settled(1).disconnected(1)
      val second = stopped.disconnected(1).settled(1)
      assert(first == second && first.complete)
      assert(first.next(2) == Permit.Stop)
    }
  }
}
