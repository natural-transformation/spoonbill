// expected: compiles. The same in the one form that is found, also with a context bound and for a composed instance.
package probe.p04
import scala.concurrent.Future
import spoonbill.effect.Effect
import spoonbill.effect.proposal.*
object Library { given derived[F[_], E <: Effect[F]](using instance: ValueOf[E]): StreamRuntime[F, E] = ??? }
import Library.given
def app(plan: Stream[Future, Int]): Future[Int] = plan.fold(0)(_ + _)
def bound[F[_]: Effect](plan: Stream[F, Int]): F[Int] = plan.fold(0)(_ + _)
final class Service[F[_]: Effect] { def count(plan: Stream[F, Int]): F[Int] = plan.fold(0)(_ + _) }
def make[F[_]: Effect]: Service[F] = new Service[F]
def composed(plan: Stream[Future, Int], mine: Effect[Future]): Future[Int] = { given Effect[Future] = mine; plan.fold(0)(_ + _) }
