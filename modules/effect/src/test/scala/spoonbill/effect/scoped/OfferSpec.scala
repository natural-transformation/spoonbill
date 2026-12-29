package spoonbill.effect.scoped

import org.scalatest.flatspec.AnyFlatSpec

final class OfferSpec extends AnyFlatSpec {
  import ScopeMachine.*, Event.*, Command.*
  import OfferMachine.claim

  private def empty = initial(new Owner)
  private def reserve(): (State, Id) = {
    val (next, commands) = step(empty, Reserve)
    (next, commands.collectFirst { case Acquire(id) => id }.get)
  }
  private def offer(): (State, Id) = {
    val (opening, id) = reserve()
    (step(opening, Acquired(id))._1, id)
  }

  "An offer" should "move once, only between a dedicated issuer and a distinct fresh segment" in {
    val (issuer, id) = offer()
    val (other, _) = reserve()
    val (busy, _) = step(issuer, Enter(Set(id)))
    assert(claim(issuer, id, issuer).isEmpty)
    assert(claim(issuer, id, other).isEmpty)
    assert(claim(busy, id, empty).isEmpty)
    assert(claim(issuer, id, step(empty, Finish(Exit.Canceled))._1).isEmpty)
    val moved = claim(issuer, id, empty).get
    assert(!permits(moved.issuer, id) && permits(moved.segment, moved.id))
    assert(claim(moved.issuer, id, empty).isEmpty)
    assert(moved.link.role == Role.Revocation)
  }

  it should "keep a refused transfer with the issuer and fence claims on its stop" in {
    val (opening, input) = reserve()
    assert(claim(opening, input, empty).isEmpty)
    val (issuer, id) = offer()
    val (stopping, signals) = step(issuer, Finish(Exit.Canceled))
    assert(signals.contains(Interrupt(id)))
    assert(claim(stopping, id, empty).isEmpty)
    assert(step(stopping, Interrupted(id))._2 == Set(Release(id)))
  }

  it should "stop the segment and await its disposal without a second failure recipient" in {
    val (issuer, id) = offer()
    val moved = claim(issuer, id, empty).get
    val (waiting, commands) = step(moved.issuer, Finish(Exit.Canceled))
    assert(commands == Set(Stopped(Exit.Canceled), Cancel(moved.link)))
    assert(outcome(waiting).isEmpty)
    val (segment, _) = step(moved.segment, Finish(Exit.Canceled))
    val (closing, close) = step(segment, Interrupted(moved.id))
    assert(close == Set(Release(moved.id)))
    val (_, result) = step(closing, Released(moved.id, Some(new Cause)))
    val receipt = result.collectFirst { case Notify(value) => value }.get
    val (done, signal) = step(waiting, Exited(moved.link, receipt))
    assert(signal == Set(Notify(Outcome(Exit.Canceled))))
    assert(step(done, Exited(moved.link, receipt)) == (done, Set.empty))
  }

  it should "end the issuer as soon as its segment ends" in {
    val (issuer, id) = offer()
    val moved = claim(issuer, id, empty).get
    val (done, _) = step(moved.issuer, Exited(moved.link, Outcome(Exit.Completed)))
    assert(outcome(done).exists(_.succeeded))
    assert(step(done, Finish(Exit.Canceled))._2.isEmpty)
  }
}
