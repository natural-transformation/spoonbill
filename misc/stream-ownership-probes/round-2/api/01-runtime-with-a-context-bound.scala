// expected: does not compile. A method with the context bound that 92 source files have.
package probe.p01
import scala.concurrent.Future
import spoonbill.effect.Effect
import spoonbill.effect.proposal.*
def count[F[_]: Effect](plan: Stream[F, Int])(using run: StreamRuntime[F, Effect[F]]): F[Int] = plan.fold(0)(_ + _)
