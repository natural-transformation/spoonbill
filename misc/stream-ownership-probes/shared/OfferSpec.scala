package spoonbill.effect.proposal

import org.scalatest.flatspec.AnyFlatSpec

final class OfferSpec extends AnyFlatSpec {
  import OfferMachine.*, State.*, Event.*, Command.*
  import ScopeMachine as Scope

  private def target = Scope.initial(new Scope.Owner)

  "A one-shot offer" should "transfer or release once in either order, even with repeated requests" in {
    for (events <- List(Claim, Claim, Withdraw, Withdraw).permutations) {
      val (state, commands) = events.foldLeft((Available: State, List.empty[Command])) {
        case ((before, seen), event) =>
          val (after, command) = step(before, event)
          (after, seen :+ command)
      }
      assert(state == Spent)
      assert(commands.head == (if (events.head == Claim) Bind else Release))
      assert(commands.tail == events.tail.map(event => if (event == Claim) Refuse else Ignore))
    }
  }

  it should "leave the original owner in charge if the target refuses the reservation" in {
    val stopped = Scope.step(target, Scope.Event.Finish(Scope.Exit.Canceled))._1
    val (available, unchanged, denied) = claim(Available, stopped)
    assert(available == Available && unchanged == stopped && denied.isEmpty)
    assert(step(available, Withdraw) == (Spent, Release))
    assert(claim(available, target)._3.isDefined)
  }

  it should "keep the offer spent after the receiving scope has released the input" in {
    val (spent, opening, reservation) = claim(Available, target)
    val id = reservation.getOrElse(fail("Missing transfer reservation"))
    val (live, admitted) = Scope.step(opening, Scope.Event.Acquired(id))
    assert(admitted == Set(Scope.Command.Admit(id)) && Scope.permits(live, id))
    val (ending, release) = Scope.step(live, Scope.Event.End(id))
    assert(release == Set(Scope.Command.Release(id)))
    val (retired, _) = Scope.step(ending, Scope.Event.Released(id, None))
    assert(!Scope.permits(retired, id))
    assert(claim(spent, retired) == (spent, retired, None))
    assert(step(spent, Withdraw) == (spent, Ignore))
  }

  it should "bind the target before publication so a racing stop cannot lose the transfer" in {
    val (spent, opening, reservation) = claim(Available, target)
    val id = reservation.getOrElse(fail("Missing transfer reservation"))
    assert(spent == Spent && !Scope.permits(opening, id))
    val other = target
    assert(claim(spent, other) == (spent, other, None))

    // The offering service stops the bound scope, even when the recipient
    // has not yet published a cursor. It cannot release the old handle too.
    assert(step(spent, Withdraw) == (spent, Ignore))
    val (closing, stop) = Scope.step(opening, Scope.Event.Finish(Scope.Exit.Canceled))
    assert(stop.contains(Scope.Command.StopOpening(id)))
    assert(Scope.outcome(closing).isEmpty)
    val (signaled, _) = Scope.step(closing, Scope.Event.Interrupted(id))
    val (releasing, late) = Scope.step(signaled, Scope.Event.Acquired(id))
    assert(late == Set(Scope.Command.Release(id)) && !Scope.permits(releasing, id))
    assert(Scope.step(releasing, Scope.Event.Acquired(id)) == (releasing, Set.empty))
    val (closed, _) = Scope.step(releasing, Scope.Event.Released(id, None))
    assert(Scope.outcome(closed).contains(Scope.Outcome(Scope.Exit.Canceled, None)))
    assert(step(spent, Claim) == (spent, Refuse))
  }
}
