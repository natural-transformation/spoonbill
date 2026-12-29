// expected: compiles. No runtime type at all: the interpreter needs only the instance, here with one more operation on it.
package probe.p05
import scala.concurrent.Future
import spoonbill.effect.Effect
import spoonbill.effect.proposal.*
trait WithRaced[F[_]] extends Effect[F] { def raced[A](task: F[Unit], answer: Future[A]): F[A] }
extension [F[_], A](plan: Stream[F, A])(using effect: WithRaced[F]) def total[R](initial: R)(step: (R, A) => R): F[R] = ???
def bound[F[_]: WithRaced](plan: Stream[F, Int]): F[Int] = plan.total(0)(_ + _)
final class Service[F[_]: WithRaced] { def count(plan: Stream[F, Int]): F[Int] = plan.total(0)(_ + _) }
def composed(plan: Stream[Future, Int], mine: WithRaced[Future]): Future[Int] = { given WithRaced[Future] = mine; plan.total(0)(_ + _) }
