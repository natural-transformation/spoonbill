package spoonbill.state.ownership

import StorageProtocol.Millis

/** Delay only replacement attempts. A live lease needs every renewal tick. */
private[ownership] object LeaseRetryMachine {
  final case class State private[LeaseRetryMachine] (interval: Long, remaining: Long)

  val ready: State = State(1, 0)

  /** The next attempt is due on the tick after the last skipped one. */
  def tick(state: State): Option[State] =
    Option.when(state.remaining > 0)(state.copy(remaining = state.remaining - 1))

  /** Count the next interval in whole periods, at most one lease lifetime. */
  def failed(state: State, period: Millis, lifetime: Millis): State = {
    require(period != null && lifetime != null && period.value < lifetime.value)
    State(math.min(state.interval * 2, lifetime.value / period.value), state.interval - 1)
  }
}
