package spoonbill.effect.scoped

import ScopeMachine.{Cause, Exit, Outcome}

/** One host transfer, from registration through the last failure disposition.
  * The stop target is opaque to this decision. It is forgotten on completion.
  * A receipt can never be reused, even if admission was refused.
  */
private[spoonbill] object ReceiptMachine {
  enum Disposition { case Unhandled, Handled, Reported }

  enum State[+Target] {
    case Ready
    case Running(target: Target, withdrawn: Boolean)
    case Stored(result: Outcome, causes: Map[Cause, Disposition])
  }
  enum Event[+Target] {
    case Start(target: Target)
    case Stop
    case Complete(result: Outcome)
    case Handle(cause: Cause)
    case End
  }
  final case class Decision[+Target](
    state: State[Target],
    notifyWaiters: Option[Outcome] = None,
    report: Set[Cause] = Set.empty,
    stop: Option[Target] = None,
    acknowledged: Boolean = false
  )

  import State.*, Event.*, Disposition.*

  def step[T](state: State[T], event: Event[T]): Decision[T] = (state, event) match {
    case (Ready, Start(target)) => Decision(Running(target, withdrawn = false))
    // Includes refusal by a closed page and withdrawal before launch.
    case (Ready, Stop | End) =>
      val result = Outcome(Exit.Canceled)
      Decision(Stored(result, Map.empty), Some(result))
    case (Running(target, _), Stop) => Decision(state, stop = Some(target))
    case (Running(target, _), End)   => Decision(Running(target, withdrawn = true))
    case (Running(_, withdrawn), Complete(result)) =>
      val initial = if (withdrawn) Reported else Unhandled
      val causes = result.causes.iterator.map(_ -> initial).toMap
      Decision(Stored(result, causes), Some(result), if (withdrawn) result.causes else Set.empty)
    case (Stored(result, causes), Handle(cause)) if causes.get(cause).contains(Unhandled) =>
      Decision(Stored(result, causes.updated(cause, Handled)), acknowledged = true)
    case (Stored(result, causes), End) =>
      val open = causes.collect { case (cause, Unhandled) => cause }.toSet
      Decision(Stored(result, causes ++ open.iterator.map(_ -> Reported)), report = open)
    case _ => Decision(state)
  }
}
