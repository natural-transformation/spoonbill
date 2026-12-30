package spoonbill.effect.scoped

/** A one-shot offer is a live input in a dedicated issuer scope. Move it
  * to a fresh segment. Commit the two states, handle and stop link together.
  * The segment owns disposal and the result. The issuer only observes exit.
  */
private[spoonbill] object OfferMachine {
  import ScopeMachine as S
  final case class Claimed(issuer: S.State, segment: S.State, id: S.Id, link: S.Work)

  def claim(issuer: S.State, input: S.Id, segment: S.State): Option[Claimed] =
    Option.when(S.fresh(segment, input.owner)) {
      val (left, moved) = S.step(issuer, S.Event.Transfer(input))
      val (reserved, actions) = S.step(segment, S.Event.Reserve)
      for {
        link <- moved.collectFirst { case S.Command.Run(w) => w }
        id <- actions.collectFirst { case S.Command.Acquire(id) => id }
      } yield Claimed(left, S.step(reserved, S.Event.Acquired(id))._1, id, link)
    }.flatten
}
