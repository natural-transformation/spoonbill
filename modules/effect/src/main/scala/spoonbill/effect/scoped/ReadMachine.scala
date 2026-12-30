package spoonbill.effect.scoped

/** A physical input uses the same protocol after acquisition or a claim.
  * This composition owns no lifecycle. Commit both owners' decisions before
  * invoking a worker, delivering a result or dispatching a close.
  */
private[spoonbill] object ReadMachine {
  import ScopeMachine as S
  import PullMachine as P
  import S.{Command as SC, Event as SE, Exit, Outcome}
  import P.{Command as PC, Event as PE}

  final case class Ticket private[ReadMachine] (id: S.Id, demand: P.Demand, turn: P.Turn, work: S.Work)
  final case class Start(scope: S.State, cursor: P.State, ticket: Ticket)

  def begin(scope: S.State, id: S.Id, cursor: P.State, demand: P.Demand, turn: P.Turn): Either[PC, Start] =
    P.step(scope, id, cursor, PE.Begin(demand, turn)) match {
      case (pending, PC.Read) =>
        val (entered, commands) = S.step(scope, SE.Enter(Set(id)))
        commands.collectFirst { case SC.Run(work) => Start(entered, pending, Ticket(id, demand, turn, work)) }
          .toRight(PC.Refuse)
      case (_, other) => Left(other)
    }

  enum Result {
    case Value, End, Canceled
    case Failed(cause: S.Cause)
  }
  final case class Finish(scope: S.State, cursor: P.State, actions: Set[SC], reply: PC)

  /** The worker has left the handle. Only its owning ticket may exit.
    * A failure is fed to the scope once. Stopped then answers the reader.
    * EOF requests retirement before dropping this read's last use.
    */
  def finish(scope: S.State, cursor: P.State, ticket: Ticket, result: Result): Finish = {
    val Ticket(id, demand, turn, work) = ticket
    val (event, exit) = result match {
      case Result.Value     => (PE.Value(turn), Exit.Completed)
      case Result.End       => (PE.Eof(turn), Exit.Completed)
      case Result.Failed(e) => (PE.Failed(turn, e), Exit.Failed(e))
      case Result.Canceled  => (PE.Interrupted(demand), Exit.Canceled)
    }
    val (next, answer) = P.step(scope, id, cursor, event)
    val (beforeExit, actions) = answer match {
      case PC.Retire => S.step(scope, SE.End(id))
      case PC.Deliver(_: P.StepDemand) => S.step(scope, SE.Enter(Set(id)))
      case _ => (scope, Set.empty[SC])
    }
    val (after, commands) = S.step(beforeExit, SE.Exited(work, Outcome(exit)))
    val all = actions ++ commands
    commands.collectFirst { case stop: SC.Stopped => stop } match {
      case Some(stop) =>
        val (settled, reply) = P.onScope(id, next, stop)
        Finish(after, settled, all, reply)
      case None => Finish(after, next, all, if (answer == PC.Retire) PC.Ignore else answer)
    }
  }
}
