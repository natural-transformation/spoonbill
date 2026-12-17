package spoonbill.state.ownership

import StorageProtocol.*

/** One registration, followed by at most one renewal at a time. Every
  * call, including a retry, belongs to its original monotonic time sample.
  */
private[ownership] object RemoteLeaseMachine {
  final case class Grant(lease: Lease, since: Long, lastOperation: Long)
  final case class Request(
    command: Command.Register | Command.Renew, since: Long, id: Option[OperationId] = None, retried: Boolean = false
  )

  enum Event {
    case Start(instance: InstanceId)
    case Tick, Check, Close
    case Admitted(request: Request, answer: Either[Rejection, OperationId])
    case Answered(request: Request, result: Result)
    case Failed(request: Request, transient: Boolean)
  }

  enum Action {
    case Ignore, Renewed
    case Run(request: Request)
    case Registered(lease: Lease)
    case Stop(reason: Option[Rejection])
  }

  enum State {
    case Initial
    case Running(observed: Long, grant: Option[Grant], pending: Option[Request])
    case Stopped

    def current: Option[Lease] = this match {
      case Running(_, grant, _) => grant.map(_.lease)
      case _                    => None
    }

    def awaiting(request: Request): Boolean = this match {
      case Running(_, _, Some(work)) => work eq request
      case _                         => false
    }
  }

  import State.*
  import Event.*

  final case class Step(state: State, action: Action = Action.Ignore)
  private def refuse(reason: Rejection): Step = Step(Stopped, Action.Stop(Some(reason)))
  private val lost = refuse(Rejection.Lost)

  def step(state: State, event: Event, now: Long, budget: Long): Step = {
    def run(grant: Option[Grant], work: Request): Step =
      Step(Running(now, grant, Some(work)), Action.Run(work))

    // Subtract samples, never compare absolute deadlines across nanoTime wrap.
    def expired(since: Long): Boolean = now - since < 0 || now - since >= budget

    state match {
      case Stopped => Step(Stopped)
      case _ if event == Close => Step(Stopped, Action.Stop(None))
      case Initial => event match {
        case Start(instance) => run(None, Request(Command.Register(instance), now))
        case _               => Step(Initial)
      }
      case Running(previous, grant, pending) =>
        if (now - previous < 0 || grant.exists(g => expired(g.since)) || pending.exists(w => expired(w.since))) lost
        else {
          def idle(next: Grant): Step = Step(Running(now, Some(next), None))
          def rejected(reason: Rejection): Step = (grant, reason) match {
            // A known refusal can leave the old lease live. Try on the next tick.
            case (Some(old), Rejection.Capacity | Rejection.Expired) => idle(old)
            case _ if reason != null => refuse(reason)
            case _ => lost
          }

          event match {
            case Tick if pending.isEmpty =>
              run(grant, Request(Command.Renew(grant.get.lease), now))
            case Admitted(work, answer) if state.awaiting(work) && work.id.isEmpty =>
              answer match {
                case Right(id) if id != null && grant.forall(g =>
                    id.store == g.lease.store && id.value > g.lastOperation) =>
                  // Even if both replies are lost, replaying this receipt
                  // on a later tick must never earn a fresh time budget.
                  run(grant.map(_.copy(lastOperation = id.value)), work.copy(id = Some(id), retried = false))
                case Left(reason) => rejected(reason)
                case _            => lost
              }
            case Answered(work, result) if state.awaiting(work) && work.id.isDefined =>
              val id = work.id.get
              (work.command, result) match {
                case (Command.Register(instance), Result.Registered(lease))
                    if lease == Lease(id.store, instance, id.value) =>
                  val first = Grant(lease, work.since, id.value)
                  Step(Running(now, Some(first), None), Action.Registered(lease))
                case (Command.Renew(lease), Result.Renewed) =>
                  Step(Running(now, Some(Grant(lease, work.since, id.value)), None), Action.Renewed)
                case (_, Result.Rejected(reason)) => rejected(reason)
                case _ => lost
              }
            case Failed(work, transient) if state.awaiting(work) =>
              if (!work.retried && (work.id.isDefined || transient)) run(grant, work.copy(retried = true))
              else grant.fold(lost)(idle)
            case _ => Step(Running(now, grant, pending))
          }
        }
    }
  }
}
