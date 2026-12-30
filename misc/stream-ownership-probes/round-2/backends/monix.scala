package spoonbill.effect.proposal
import monix.eval.Task
import monix.execution.Scheduler.Implicits.global
import scala.concurrent.Future
object HostMain extends Host[Task] {
  val name = "Monix"; val effect = new spoonbill.monix.MonixTaskEffect
  def launch[A](f: Task[A]) = { val run = f.executeAsync.runToFuture; (run, Some(() => { run.cancel(); Future.unit })) }
  def main(args: Array[String]): Unit = new NativeCheck[Task](this).main(args(0).toInt, _ => Nil)
}
