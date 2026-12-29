package spoonbill.effect.proposal
import scala.concurrent.Future
import spoonbill.effect.Effect
object HostMain extends Host[Future] {
  val name = "Future"; val effect = Effect.futureEffect
  def launch[A](f: Future[A]) = (f, None)
  def main(args: Array[String]): Unit = new NativeCheck[Future](this).main(args(0).toInt, _ => Nil)
}
