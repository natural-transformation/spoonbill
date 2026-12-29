package spoonbill.effect.proposal
import scala.concurrent.{ExecutionContext, Future}
import scala.util.{Failure, Success}
object HostMain extends Host[Future] {
  val name = "Future"; val effect = new SafeFuture; private given ExecutionContext = ExecutionContext.parasitic
  def backend(protect: Protect) = new StreamBackend[Future](effect) {
    def run[A](task: => Future[Unit], answer: => Future[A])(exited: TaskExit => Unit) = {
      HostMain.effect.delayAsync(task).onComplete { case Success(_) => exited(TaskExit.Completed); case Failure(_: StreamCanceled) => exited(TaskExit.Canceled); case Failure(e) => exited(TaskExit.Failed(e)) }; answer }
    def handoff[A](create: => Future[A])(commit: A => Unit, rollback: A => Future[Unit]) = HostMain.effect.delayAsync(create).map(commit) }
  def launch[A](f: => Future[A]) = (effect.delayAsync(f), None)
  def main(args: Array[String]): Unit = new Check(this).main(args)
}
