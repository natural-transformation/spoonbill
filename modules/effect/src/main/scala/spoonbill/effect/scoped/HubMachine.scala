package spoonbill.effect
package scoped

import StreamRoutingMachine.{Lane, Mode, Phase, Pull}

/** Routing owns the queues and lane membership. A delivery can still be in
  * flight after it leaves a queue, even after its lane has detached. Only
  * the physical exit of that read can accept a shared failure.
  */
private[scoped] object HubMachine {
  // Cancellation ends routing immediately. The producer may still owe its
  // one exit, even with no subscribers and no result to deliver to them.
  enum Publication {
    case Awaiting, Settled
    case Unclaimed(error: Throwable, recipients: Set[Pull])
  }
  import Publication.*

  final case class State[A](
    routing: StreamRoutingMachine.State[A],
    inFlight: Map[Lane, Pull] = Map.empty,
    publication: Publication = Awaiting
  ) {
    def terminal: Boolean = routing.phase match {
      case Phase.Ended | Phase.Failed(_) => true
      case _ => false
    }

    // At terminal publication the producer has already exited. An idle lane
    // can keep its own right to the terminal answer after the producer retires.
    def drained: Boolean = terminal && inFlight.isEmpty &&
      routing.lanes.valuesIterator.forall(_.values.isEmpty)
  }

  def initial[A](capacity: Capacity): State[A] = State(StreamRoutingMachine.State[A](Mode.Fanout, capacity.value))

  /** A parked producer either receives one credit, stops or stays parked. */
  def credit[A](state: State[A]): (State[A], Option[Boolean]) =
    if (StreamRoutingMachine.canRead(state.routing))
      (state.copy(routing = StreamRoutingMachine.beginRead(state.routing)), Some(true))
    else (state, Option.when(state.routing.phase != Phase.Open)(false))

  enum Event[+A] {
    case Attach(lane: Lane)
    case Read(lane: Lane, pull: Pull)
    case Exited(lane: Lane, pull: Pull, failure: Option[Throwable])
    case Detach(lane: Lane)
    case Value(value: A)
    case End
    case Fail(error: Throwable)
    case Stop
  }

  /** The scope holds one ticket until publication and drainage, or until
    * both owner withdrawal and producer exit, whichever happens first.
    */
  enum Release { case Wait, Retire, Withdraw }

  final case class Decision[A](
    state: State[A],
    deliveries: Vector[StreamRoutingMachine.Delivery[A]] = Vector.empty,
    cancel: Vector[Pull] = Vector.empty,
    report: Option[Throwable] = None,
    release: Release = Release.Wait
  )

  def step[A](state: State[A], event: Event[A]): Decision[A] = {
    import Event.*
    val route = state.routing
    def routeStep(s: StreamRoutingMachine.Step[A], from: State[A] = state): Decision[A] = {
      val publication = from.publication match {
        case Unclaimed(error, recipients) =>
          val offered = s.deliveries.collect {
            case StreamRoutingMachine.Delivery(pull, Left(e)) if e eq error => pull
          }
          Unclaimed(error, recipients ++ offered)
        case other => other
      }
      Decision(from.copy(routing = s.state, publication = publication), s.deliveries)
    }
    val next = event match {
      case Attach(lane) if route.phase == Phase.Open =>
        Decision(state.copy(routing = StreamRoutingMachine.add(route, lane)))
      case Read(lane, pull) if route.lanes.contains(lane) && !state.inFlight.contains(lane) =>
        routeStep(StreamRoutingMachine.pull(route, lane, pull), state.copy(inFlight = state.inFlight.updated(lane, pull)))
      case Read(_, pull) =>
        Decision(state, cancel = Vector(pull))
      case Exited(lane, pull, error) if state.inFlight.get(lane).contains(pull) =>
        val publication = state.publication match {
          case Unclaimed(e, recipients) if recipients(pull) && error.exists(_ eq e) => Settled
          case Unclaimed(e, recipients) => Unclaimed(e, recipients - pull)
          case other => other
        }
        Decision(state.copy(inFlight = state.inFlight - lane, publication = publication))
      case Detach(lane) => routeStep(StreamRoutingMachine.cancel(route, Some(lane)))
      case Value(value) => routeStep(StreamRoutingMachine.received(route, value, None))
      case End | Fail(_) if state.publication != Awaiting => return Decision(state)
      case End => routeStep(StreamRoutingMachine.ended(route), state.copy(publication = Settled))
      case Fail(error) =>
        val publication = if (error.isInstanceOf[StreamCanceled]) Settled else Unclaimed(error, Set.empty)
        routeStep(StreamRoutingMachine.failed(route, error), state.copy(publication = publication))
      case Stop =>
        val stopped = StreamRoutingMachine.cancel(route, None)
        Decision(state.copy(routing = stopped.state.copy(lanes = Map.empty)), cancel = stopped.deliveries.map(_.pull))
      case _ => Decision(state)
    }
    val after = next.state
    val release = event match {
      case Stop if state.terminal => Release.Withdraw
      case End | Fail(_) if route.phase == Phase.Canceled => Release.Withdraw
      case _ if after.drained => Release.Retire
      case _ => Release.Wait
    }
    after.publication match {
      case Unclaimed(error, _) if after.routing.lanes.isEmpty && after.inFlight.isEmpty =>
        next.copy(state = after.copy(publication = Settled), report = Some(error), release = release)
      case _ => next.copy(release = release)
    }
  }
}
