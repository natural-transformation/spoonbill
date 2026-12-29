package spoonbill.effect.proposal

import org.scalatest.flatspec.AnyFlatSpec

final class ReadSpec extends AnyFlatSpec {
  import ReadMachine.*, Result.*
  import ScopeMachine as S
  import PullMachine as P
  import S.{Command as SC, Event as SE, Exit, Outcome}
  import P.{Command as PC, State as Reader, Demand, Turn}

  private def open(offer: Boolean = false): (S.State, S.Id) = {
    val owner = S.initial(new S.Owner)
    val (opening, id) = if (offer) {
      val (_, reservation, member) = OfferMachine.claim(OfferMachine.State.Available, owner)
      (reservation, member.get)
    } else {
      val (reservation, commands) = S.step(owner, SE.Reserve)
      (reservation, commands.collectFirst { case SC.Acquire(id) => id }.get)
    }
    (S.step(opening, SE.Acquired(id))._1, id)
  }

  private def start(live: S.State, id: S.Id, d: Demand = new Demand): Start =
    begin(live, id, Reader.Idle, d, new Turn).toOption.get

  "A physical read" should "hold a file or a claimed input until both the worker and the interrupt finish" in {
    for {
      offered <- List(false, true)
      first <- List(false, true)
      result <- List(Value, End, Canceled)
    } {
      val (live, id) = open(offered)
      val Start(busy, pending, ticket) = start(live, id)
      assert(begin(busy, id, pending, new Demand, new Turn) == Left(PC.Busy))
      val (stopping, signals) = S.step(busy, SE.Finish(Exit.Canceled))
      assert(signals == Set(SC.Stopped(Exit.Canceled), SC.Interrupt(id)))
      val (idle, reply) = P.onScope(id, pending, SC.Stopped(Exit.Canceled))
      assert(reply == PC.Settle(ticket.demand, Exit.Canceled))
      assert(begin(stopping, id, idle, new Demand, new Turn) == Left(PC.Refuse))
      val (before, held) = if (first) S.step(stopping, SE.Interrupted(id)) else (stopping, Set.empty[SC])
      assert(held.isEmpty && S.outcome(before).isEmpty)
      val left = finish(before, idle, ticket, result)
      assert(left.reply == PC.Ignore)
      val (closing, close) = if (first) (left.scope, left.actions) else {
        assert(left.actions.isEmpty)
        S.step(left.scope, SE.Interrupted(id))
      }
      assert(close == Set(SC.Release(id)) && S.outcome(closing).isEmpty)
      val error = new S.Cause
      val (closed, _) = S.step(closing, SE.Released(id, Some(error)))
      assert(S.outcome(closed).contains(Outcome(Exit.Canceled, Some(error))))
      assert(S.step(closed, SE.Released(id, None)) == (closed, Set.empty))
    }
  }

  it should "transfer protection directly from a read to a step and fence stale callbacks" in {
    val (live, id) = open()
    val first = start(live, id)
    val item = finish(first.scope, first.cursor, first.ticket, Value)
    assert(item.reply == PC.Deliver(first.ticket.demand) && item.cursor == Reader.Idle)
    val demand = new P.StepDemand
    val next = start(item.scope, id, demand)
    assert(finish(next.scope, next.cursor, first.ticket, End) == Finish(next.scope, next.cursor, Set.empty, PC.Ignore))
    val callback = finish(next.scope, next.cursor, next.ticket, Value)
    val step = callback.actions.collectFirst { case SC.Run(w) => w }.get
    assert(callback.cursor == Reader.Stepping(demand) && step != next.ticket.work)
    val (stopping, _) = S.step(callback.scope, SE.Finish(Exit.Canceled))
    val (held, nothing) = S.step(stopping, SE.Interrupted(id))
    assert(nothing.isEmpty)
    assert(S.step(held, SE.Exited(step, Outcome(Exit.Completed)))._2 == Set(SC.Release(id)))
  }

  it should "free its own ticket before waiting for the retirement answer" in {
    val (live, id) = open()
    val reading = start(live, id)
    val eof = finish(reading.scope, reading.cursor, reading.ticket, End)
    assert(eof.actions == Set(SC.Release(id)) && eof.reply == PC.Ignore)
    val (_, actions) = S.step(eof.scope, SE.Released(id, None))
    assert(actions == Set(SC.Retired(id)))
    assert(P.onScope(id, eof.cursor, SC.Retired(id))._2 == PC.DeliverEnd(reading.ticket.demand))
  }

  it should "answer a failed reader once and preserve a separate failure that follows stop" in {
    val (live, id) = open()
    val reading = start(live, id)
    val cause = new S.Cause
    val failure = finish(reading.scope, reading.cursor, reading.ticket, Failed(cause))
    assert(failure.reply == PC.Settle(reading.ticket.demand, Exit.Failed(cause)))
    assert(failure.actions == Set(SC.Stopped(Exit.Failed(cause)), SC.Interrupt(id)))
    val (stopping, _) = S.step(reading.scope, SE.Finish(Exit.Canceled))
    val late = finish(stopping, Reader.Idle, reading.ticket, Failed(cause))
    assert(late.reply == PC.Ignore && late.actions == Set(SC.Report(cause)))
  }
}
