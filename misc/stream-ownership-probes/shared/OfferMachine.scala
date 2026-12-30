package spoonbill.effect.proposal

/** One offer, with no reset. Its owner admits a claim only after any
  * authorization checks. A denied request makes no claim.
  *
  * Bind and Release are exclusive. Commit Bind together with a reservation
  * in the receiving scope and the move of the handle to that reservation.
  * If the reservation fails, commit neither decision. A successful binding
  * transfers cleanup responsibility even before the scope admits the handle
  * for publication. Only withdrawal of an available offer issues Release.
  */
object OfferMachine {
  enum State { case Available, Spent }
  enum Event { case Claim, Withdraw }
  enum Command { case Bind, Refuse, Release, Ignore }

  import State.*, Event.*, Command.*

  def step(state: State, event: Event): (State, Command) = (state, event) match {
    case (Available, Claim)    => (Spent, Bind)
    case (Available, Withdraw) => (Spent, Release)
    case (Spent, Claim)        => (Spent, Refuse)
    case (Spent, Withdraw)     => (Spent, Ignore)
  }

  /** Commit the returned states together. A claimed handle fills the
    * reservation directly, so the target must not also run a factory.
    */
  def claim(offer: State, scope: ScopeMachine.State): (State, ScopeMachine.State, Option[ScopeMachine.Id]) =
    step(offer, Claim) match {
      case (spent, Bind) =>
        val (reserved, commands) = ScopeMachine.step(scope, ScopeMachine.Event.Reserve)
        commands.collectFirst { case ScopeMachine.Command.Acquire(id) => id } match {
          case Some(id) => (spent, reserved, Some(id))
          case None     => (offer, scope, None)
        }
      case _ => (offer, scope, None)
    }
}
