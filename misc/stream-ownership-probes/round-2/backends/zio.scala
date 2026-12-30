package spoonbill.effect.proposal
import scala.concurrent.{Future, Promise}
import zio.{Exit, Runtime, Task}
object HostMain extends Host[Task] {
  val rt = Runtime.default; val name = "ZIO 1"; val effect = spoonbill.zio.taskEffectInstance(rt)
  def launch[A](f: Task[A]) = { val p = Promise[A](); val fiber = rt.unsafeRun(f.forkDaemon)
    rt.unsafeRunAsync(fiber.await) { case Exit.Success(Exit.Success(a)) => p.success(a); case Exit.Success(Exit.Failure(c)) => p.failure(c.squash); case Exit.Failure(_) => p.failure(new Exception("await")) }
    (p.future, Some(() => rt.unsafeRunToFuture(fiber.interrupt.unit))) }
  def main(args: Array[String]): Unit = new NativeCheck[Task](this).main(args(0).toInt, _ => Nil)
}
