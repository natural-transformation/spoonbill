// expected: does not compile. A runtime that the library derives from the instance, in the obvious form.
package probe.p03
import scala.concurrent.Future
import spoonbill.effect.Effect
import spoonbill.effect.proposal.*
object Library { given derived[F[_]](using effect: Effect[F]): StreamRuntime[F, effect.type] = ??? }
import Library.given
def app(plan: Stream[Future, Int]): Future[Int] = plan.fold(0)(_ + _)
