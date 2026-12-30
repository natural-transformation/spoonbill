package spoonbill.effect.proposal
import ScopeMachine.{Event, Id, State}
/** Where the trial meets the model: the version of the proposal. */
object Model {
  val name = "as written"
  /** An event that takes a live member away without closing it. */
  def moved(id: Id): Option[Event] = None
  final class Offered { var state: OfferMachine.State = OfferMachine.State.Available; def withdraw(): Unit = state = OfferMachine.step(state, OfferMachine.Event.Withdraw)._1 }
  /** What the claim leaves in the offering scope, what still has to happen there, the receiving scope, its new member, and the link if the model makes one. */
  final case class Claimed(owner: State, still: Option[Event], target: State, id: Id, link: Option[ScopeMachine.Work])
  /** CHOICE: OfferMachine asks only the receiving scope, so the trial asks the offering one. No event lets a member leave alive, so this one ends, and its release finds no handle. */
  def claim(offered: Offered, owner: State, input: Id, target: State): Option[Claimed] = OfferMachine.claim(offered.state, target) match {
    case (spent, reserved, Some(id)) if ScopeMachine.permits(owner, input) => offered.state = spent; Some(Claimed(owner, Some(Event.End(input)), reserved, id, None))
    case _ => None }
}
