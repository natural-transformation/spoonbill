package spoonbill.effect.scoped

/** One failure result has a single recipient. A disappearing recipient
  * transfers responsibility to the reporter, even if publication is late.
  */
private[spoonbill] object DeliveryMachine {
  enum State { case Pending, Available, Withdrawn, Accepted, Reported }
  enum Event { case Publish, Accept, Withdraw }
  enum Command { case Report, Ignore }

  import State.*, Event.*, Command.*
  def step(state: State, event: Event): (State, Command) = (state, event) match {
    case (Pending, Publish)    => (Available, Ignore)
    case (Pending, Withdraw)   => (Withdrawn, Ignore)
    case (Available, Accept)   => (Accepted, Ignore)
    case (Available, Withdraw) | (Withdrawn, Publish) => (Reported, Report)
    case _ => (state, Ignore)
  }
}
