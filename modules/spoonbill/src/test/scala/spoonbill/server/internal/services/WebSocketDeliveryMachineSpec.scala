package spoonbill.server.internal.services

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/** Histories of one view, without streams, executors or callbacks. */
class WebSocketDeliveryMachineSpec extends AnyFlatSpec with Matchers {
  import PollDeliveryMachine.Kind
  import WebSocketDeliveryMachine.*
  import WebSocketDeliveryMachine.Event.*
  import WebSocketDeliveryMachine.Result.*

  private def trace(from: State)(rows: (Event, Result)*): State =
    rows.foldLeft(from) { case (before, (event, expected)) =>
      val (after, result) = step(before, event)
      withClue(s"$event in $before: ") {
        result shouldBe expected
        if (result == Rejected || result == ConcurrentPull || result == DuplicateOwner) after shouldBe before
      }
      after
    }

  private def fresh(limits: Limits = Limits()): State = trace(State(limits))(
    Owned -> Accepted,
    Attach(1, 0) -> Accepted,
    Event.Demand(1) -> Echo(1, 0),
    Deliver(1, 0) -> Accepted
  )

  "A socket" should "wait for ownership, reserve the echo and allow only one pull" in {
    val waiting = trace(State())(
      Attach(1, 0) -> Accepted,
      Event.Demand(1) -> Echo(1, 0),
      Event.Demand(1) -> ConcurrentPull,
      Deliver(1, 1) -> Rejected,
      Deliver(1, 0) -> Accepted,
      Event.Demand(1) -> Accepted,
      Pulled(Kind.Dom, 10) -> Rejected,
      Owned -> Pull,
      Owned -> DuplicateOwner,
      Event.Demand(1) -> ConcurrentPull,
      Ack(1, 0) -> Accepted
    )
    waiting.source shouldBe Source.Pulling
  }

  it should "keep the suffix and its original DOM revisions across a lost acknowledgement" in {
    val replay = trace(fresh())(
      Event.Demand(1) -> Pull,
      Pulled(Kind.Dom, 5) -> Send(1, 1, 0, Frame(1, Kind.Dom, 5)),
      Deliver(1, 1) -> Accepted,
      Event.Demand(1) -> Pull,
      Pulled(Kind.Command, 3) -> Send(1, 2, 1, Frame(1, Kind.Command, 3)),
      Deliver(1, 2) -> Accepted,
      Event.Demand(1) -> Pull,
      Pulled(Kind.Dom, 6) -> Send(1, 3, 2, Frame(2, Kind.Dom, 6)),
      Deliver(1, 3) -> Accepted,
      Attach(2, 1) -> Accepted,
      Event.Demand(2) -> Echo(2, 1),
      Deliver(2, 1) -> Accepted,
      Ack(1, 2) -> Rejected,
      Ack(2, 2) -> Rejected,
      Event.Demand(2) -> Send(2, 2, 0, Frame(1, Kind.Command, 3)),
      Deliver(2, 2) -> Accepted,
      Ack(2, 3) -> Rejected
    )
    replay.characters shouldBe 9L
    replay.confirmed shouldBe 1L
    replay.handed shouldBe 3L
    val confirmed = trace(replay)(
      Ack(2, 2) -> Accepted,
      Ack(2, 2) -> Accepted,
      Ack(2, 1) -> Rejected,
      Event.Demand(2) -> Send(2, 3, 0, Frame(2, Kind.Dom, 6)),
      Deliver(2, 3) -> Accepted,
      Ack(2, 3) -> Accepted
    )
    confirmed.characters shouldBe 0L
    confirmed.kept shouldBe empty
    confirmed.dom shouldBe 2L
  }

  it should "reject old attempts and out-of-range cursors without disturbing the current socket" in {
    val current = fresh()
    for (attempt <- Seq(-1L, 0L, 1L, MaxSafeNumber + 1L))
      step(current, Attach(attempt, 0)) shouldBe (current, Rejected)
    trace(current)(
      Attach(2, -1) -> Rejected,
      Attach(2, 1) -> Rejected,
      Attach(MaxSafeNumber, 0) -> Accepted,
      Detach(1) -> Rejected,
      Event.Demand(1) -> Rejected,
      Ack(1, 0) -> Rejected,
      Detach(MaxSafeNumber) -> Accepted,
      Attach(MaxSafeNumber, 0) -> Rejected
    )
  }

  it should "settle waiting demand on replacement or detach but keep the one outstanding pull" in {
    val detached = trace(fresh())(
      Event.Demand(1) -> Pull,
      Attach(2, 0) -> Settle,
      Event.Demand(2) -> Echo(2, 0),
      Deliver(2, 0) -> Accepted,
      Event.Demand(2) -> Accepted,
      Detach(2) -> Settle,
      Pulled(Kind.Dom, 7) -> Accepted
    )
    detached.handed shouldBe 0L
    detached.issued shouldBe 1L
    trace(detached)(
      Attach(3, 1) -> Rejected,
      Attach(3, 0) -> Accepted,
      Event.Demand(3) -> Echo(3, 0),
      Deliver(3, 0) -> Accepted,
      Event.Demand(3) -> Send(3, 1, 0, Frame(1, Kind.Dom, 7))
    )
  }

  it should "leave a selected answer to its action and fence it before handoff" in {
    val selected = trace(fresh())(
      Event.Demand(1) -> Pull,
      Pulled(Kind.Command, 8) -> Send(1, 1, 0, Frame(0, Kind.Command, 8)),
      Event.Demand(1) -> ConcurrentPull,
      Ack(1, 1) -> Rejected,
      Attach(2, 1) -> Rejected
    )
    trace(selected)(
      Attach(2, 0) -> Accepted,
      Event.Demand(2) -> Echo(2, 0),
      Deliver(1, 1) -> Rejected,
      Deliver(2, 0) -> Accepted,
      Event.Demand(2) -> Send(2, 1, 0, Frame(0, Kind.Command, 8)),
      Detach(2) -> Accepted,
      Deliver(2, 1) -> Rejected
    )
    trace(selected)(Ended -> Retire, Deliver(1, 1) -> Rejected)
  }

  "The window" should "stop at either limit, replay while full and resume only when space opens" in {
    for (limits <- Seq(Limits(maxFrames = 1), Limits(maxCharacters = 5), Limits(maxCharacters = 4))) {
      val full = trace(fresh(limits))(
        Event.Demand(1) -> Pull,
        Pulled(Kind.Other, 5) -> Send(1, 1, 0, Frame(0, Kind.Other, 5)),
        Deliver(1, 1) -> Accepted,
        Event.Demand(1) -> Accepted,
        Ack(1, 0) -> Accepted,
        Attach(2, 0) -> Settle,
        Event.Demand(2) -> Echo(2, 0),
        Deliver(2, 0) -> Accepted,
        Event.Demand(2) -> Send(2, 1, 0, Frame(0, Kind.Other, 5)),
        Deliver(2, 1) -> Accepted,
        Event.Demand(2) -> Accepted
      )
      full.characters shouldBe 5L
      trace(full)(Ack(2, 1) -> Pull, Ack(2, 1) -> Accepted).characters shouldBe 0L
    }
  }

  it should "retire before pulling an unrepresentable frame" in {
    val ended = trace(fresh(Limits(maxNumber = 1)))(
      Event.Demand(1) -> Pull,
      Pulled(Kind.Other, 1) -> Send(1, 1, 0, Frame(0, Kind.Other, 1)),
      Deliver(1, 1) -> Accepted,
      Event.Demand(1) -> Retire
    )
    ended.closed shouldBe true
    ended.kept shouldBe empty
  }

  "Retirement" should "release late ownership once and ignore late pulls or handshakes" in {
    trace(State())(Ended -> Retire, Owned -> Retire, Owned -> DuplicateOwner, Ended -> Rejected)
    val ended = trace(fresh())(
      Event.Demand(1) -> Pull,
      Ended -> Retire,
      Pulled(Kind.Dom, 2) -> Rejected,
      Ended -> Rejected,
      Attach(2, 0) -> Rejected,
      Event.Demand(1) -> Rejected
    )
    ended.current(1) shouldBe false
    ended.kept shouldBe empty
  }
}
