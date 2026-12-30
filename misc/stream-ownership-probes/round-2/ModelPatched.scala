package spoonbill.effect.proposal
import ScopeMachine.{Event, Id, Outcome, Work}
/** The model with 1-model.diff. */
object Model {
  val patched = true
  def reserve(needs: Set[Id]): Event = Event.Reserve(needs)
  def needs(event: Event): Option[Set[Id]] = event match { case Event.Reserve(ids) => Some(ids); case _ => None }
  def childClosed(work: Work, result: Outcome): Event = Event.ChildClosed(work, result)
  def session[F[_], A](plan: Stream[F, A]): Option[(Resource[F, Any], Any => Stream[F, A])] = plan match { case u: Stream.Using[F, r, A] => Some((u.resource.asInstanceOf[Resource[F, Any]], u.plan.asInstanceOf[Any => Stream[F, A]])); case _ => None }
  def using[F[_], R, A](resource: Resource[F, R])(plan: R => Stream[F, A]): Option[Stream[F, A]] = Some(Stream.using(resource)(plan))
}
