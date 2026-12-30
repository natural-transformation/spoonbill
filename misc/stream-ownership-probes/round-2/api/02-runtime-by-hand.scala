// expected: compiles. Both parameters by hand, in every signature.
package probe.p02
import scala.concurrent.Future
import spoonbill.effect.Effect
import spoonbill.effect.proposal.*
def count[F[_]](plan: Stream[F, Int])(using effect: Effect[F])(using run: StreamRuntime[F, effect.type]): F[Int] = plan.fold(0)(_ + _)
final class Service[F[_]](using val effect: Effect[F])(using run: StreamRuntime[F, effect.type]) { def count(plan: Stream[F, Int]): F[Int] = plan.fold(0)(_ + _) }
