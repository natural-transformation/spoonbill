package spoonbill.effect.scoped

import org.scalatest.flatspec.AnyFlatSpec

final class QueueReadSpec extends AnyFlatSpec {
  import QueueReadMachine.*, State.*
  import ScopeMachine as S
  import PullMachine as P

  private def open(): (S.State, S.Id) = {
    val (opening, commands) = S.step(S.initial(new S.Owner), S.Event.Reserve)
    val id = commands.collectFirst { case S.Command.Acquire(id) => id }.get
    (S.step(opening, S.Event.Acquired(id))._1, id)
  }

  "Admission" should "allow a replacement reader only while the owner lives" in {
    assert(permission(readerLive = true, ownerLive = true) == Permission.Both)
    assert(permission(readerLive = false, ownerLive = true) == Permission.OwnerOnly)
    for (reader <- List(false, true)) assert(permission(reader, ownerLive = false) == Permission.Neither)
  }

  "A queue" should "admit one reader and ignore a previous reader's withdrawal" in {
    val (original, old) = open()
    val (scope, id) = open()
    val d = new P.Demand
    val t = new P.Turn
    val pending = P.State.Pending(d, t)
    val first = attach(Free, original, old).get
    assert(attach(first, scope, id).isEmpty)
    val current = attach(detach(first, old), scope, id).get
    assert(register(current, scope, pending, new P.Turn).isEmpty)
    val waiting = register(current, scope, pending, t).get
    assert(attach(waiting, original, old).isEmpty && register(waiting, scope, pending, t).isEmpty)
    assert(detach(waiting, old) == waiting)
    assert(take(waiting, scope, P.State.Pending(d, new P.Turn)).isEmpty)
    assert(take(waiting, scope, P.State.Pending(d, t)).contains(Handoff(current, P.State.Idle, d)))
    assert(take(current, scope, P.State.Idle).isEmpty)
  }

  it should "keep an offered value when stop wins, even before the waiter is removed" in {
    val (scope, id) = open()
    val d = new P.Demand
    val t = new P.Turn
    val pending = P.State.Pending(d, t)
    val attached = attach(Free, scope, id).get
    val waiting = register(attached, scope, pending, t).get
    val (stopping, actions) = S.step(scope, S.Event.Finish(S.Exit.Canceled))
    assert(actions.contains(S.Command.Interrupt(id)))
    assert(attach(Free, stopping, id).isEmpty)
    assert(register(attached, stopping, pending, t).isEmpty)
    assert(take(waiting, stopping, pending).isEmpty)
    assert(detach(waiting, id) == Free)
    val (next, fresh) = open()
    val nextTurn = new P.Turn
    val nextDemand = P.State.Pending(new P.Demand, nextTurn)
    val ready = register(attach(Free, next, fresh).get, next, nextDemand, nextTurn).get
    assert(take(ready, stopping, nextDemand).isEmpty)
    assert(take(ready, next, nextDemand).nonEmpty)
  }
}
