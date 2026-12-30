package spoonbill.effect.proposal
import cats.effect.{ContextShift, IO}
import scala.concurrent.{ExecutionContext, Future, Promise}
object HostMain extends Host[IO] {
  private given ContextShift[IO] = IO.contextShift(ExecutionContext.global)
  val name = "Cats Effect 2"; val effect = spoonbill.cats.IOEffect
  def launch[A](f: IO[A]) = { val p = Promise[A](); val cancel = (IO.shift *> f).unsafeRunCancelable(r => { p.complete(r.toTry); () }); (p.future, Some(() => cancel.unsafeToFuture())) }
  def main(args: Array[String]): Unit = new NativeCheck[IO](this).main(args(0).toInt, _ => Nil)
}
