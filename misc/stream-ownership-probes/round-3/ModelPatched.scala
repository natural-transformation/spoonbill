package spoonbill.effect.proposal
import ScopeMachine.{Event, Id, State}
/** Where the trial meets the model: the version with 1-model.diff. */
object Model {
  val name = "with 1-model.diff"
  def moved(id: Id): Option[Event] = Some(Event.Moved(id))
  final class Offered { def withdraw(): Unit = () }
  final case class Claimed(owner: State, still: Option[Event], target: State, id: Id, link: Option[ScopeMachine.Work])
  def claim(offered: Offered, owner: State, input: Id, target: State): Option[Claimed] = OfferMachine.claim(owner, input, target).map(c => Claimed(c.owner, None, c.target, c.id, Some(c.link)))
}
