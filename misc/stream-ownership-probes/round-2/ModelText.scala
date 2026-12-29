package spoonbill.effect.proposal
import ScopeMachine.{Event, Id, Outcome, Work}
/** The model as the proposal has it. */
object Model {
  val patched = false
  def reserve(needs: Set[Id]): Event = Event.Reserve
  def needs(event: Event): Option[Set[Id]] = event match { case Event.Reserve => Some(Set.empty); case _ => None }
  def childClosed(work: Work, result: Outcome): Event = Event.Exited(work, result)
  def session[F[_], A](plan: Stream[F, A]): Option[(Resource[F, Any], Any => Stream[F, A])] = None
  def using[F[_], R, A](resource: Resource[F, R])(plan: R => Stream[F, A]): Option[Stream[F, A]] = None
}
