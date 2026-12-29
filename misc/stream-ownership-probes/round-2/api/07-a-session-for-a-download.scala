// expected: does not compile. The application hands over a plan and does not run it, so it cannot put a scope around it.
package probe.p07
import scala.concurrent.Future
import spoonbill.effect.Effect
import spoonbill.effect.proposal.*
trait Session; trait Row
def report[F[_]](open: Resource[F, Session], rows: Session => Stream[F, Row], details: (Session, Row) => Stream[F, String]): Stream[F, String] =
  Stream.using(open)(session => rows(session).flatMap(details(session, _)))
