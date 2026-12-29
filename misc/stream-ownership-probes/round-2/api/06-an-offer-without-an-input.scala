// expected: compiles. An offer, a queue and a hub that name no input. What would a runtime read?
package probe.p06
import scala.concurrent.Future
import spoonbill.effect.Effect
import spoonbill.effect.proposal.*
def body[F[_]]: Stream[F, String] = new OneShot[F, String] {}.stream
def queue[F[_]]: Stream[F, String] = new Queue[F, String] {}.stream
