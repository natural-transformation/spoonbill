package spoonbill.effect.proposal
import scala.concurrent.{Future, Promise}
import zio.{Exit, FiberRef, Runtime, Task, UIO, ZIO}
import zio.duration.*
object HostMain extends Host[Task] {
  val rt = Runtime.default; val name = "ZIO 1"; val effect = spoonbill.zio.taskEffectInstance(rt)
  private def how(e: Exit[Throwable, Any]): TaskExit = e match { case Exit.Success(_) => TaskExit.Completed; case Exit.Failure(c) if c.interruptedOnly => TaskExit.Canceled; case Exit.Failure(c) => TaskExit.Failed(c.squash) }
  def backend(protect: Protect) = new StreamBackend[Task](effect) with Inline[Task] {
    def run[A](task: => Task[Unit], answer: => Task[A])(exited: TaskExit => Unit): Task[A] = ZIO.uninterruptibleMask { restore => @volatile var gone = false
      restore(ZIO.effectSuspend(task)).run.flatMap(e => UIO { gone = true; exited(how(e)) }).forkDaemon.flatMap { fiber =>
        restore(ZIO.effectSuspend(answer)).onExit(e => UIO.effectSuspendTotal(if (gone) UIO.unit else fiber.interruptFork) *> ZIO.when(e.succeeded)(fiber.inheritRefs)) } }
    def inline[A](task: => Task[Unit], answer: => Task[A])(exited: TaskExit => Unit): Task[A] = ZIO.uninterruptibleMask(restore => restore(ZIO.effectSuspend(task)).run.flatMap(e => UIO(exited(how(e)))) *> restore(ZIO.effectSuspend(answer)))
    def handoff[A](create: => Task[A])(commit: A => Unit, rollback: A => Task[Unit]): Task[Unit] = ZIO.uninterruptibleMask(restore => (protect match { case Protect.Value => restore(ZIO.effectSuspend(create)); case Protect.Create => ZIO.effectSuspend(create); case Protect.Apart => restore(ZIO.effectSuspend(create)).forkDaemon.flatMap(_.join) }).flatMap(a => UIO(commit(a)))) }
  def launch[A](f: => Task[A]) = { val p = Promise[A](); val fiber = rt.unsafeRun(ZIO.effectSuspend(f).forkDaemon)
    rt.unsafeRunAsync(fiber.await) { case Exit.Success(Exit.Success(a)) => p.success(a); case Exit.Success(Exit.Failure(c)) => p.failure(c.squash); case Exit.Failure(_) => p.failure(new Exception("await")) }
    (p.future, Some(() => rt.unsafeRunToFuture(fiber.interrupt.unit))) }
  private val ref = rt.unsafeRun(FiberRef.make("none"))
  override val local = Some((ref.get, (s: String) => ref.set(s)))
  override def timeout[A](f: Task[A], ms: Int) = Some(f.timeout(ms.millis).provideLayer(zio.clock.Clock.live)); override val cancelSelf = Some(ZIO.interrupt)
  override def bracket[A](create: Task[A])(close: A => Task[Unit]) = Some(create.toManaged(a => close(a).orDie).use(_ => ZIO.never))
  def main(args: Array[String]): Unit = new Check(this).main(args)
}
