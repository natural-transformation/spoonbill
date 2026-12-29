package spoonbill.effect.proposal
import scala.concurrent.{Future, Promise}
import zio.{Cause, Exit, FiberRef, Runtime, Task, Unsafe, ZIO, durationInt}
object HostMain extends Host[Task] {
  val rt = Runtime.default; val name = "ZIO 2"; val effect = spoonbill.zio.taskEffectInstance(rt)
  private def how(e: Exit[Throwable, Any]): TaskExit = e match { case Exit.Success(_) => TaskExit.Completed; case Exit.Failure(c) if c.isInterruptedOnly => TaskExit.Canceled; case Exit.Failure(c) => TaskExit.Failed(c.squash) }
  def backend(protect: Protect) = new StreamBackend[Task](effect) with Inline[Task] {
    // The worker inherits the caller's FiberRefs. After an answer it gives its changes back.
    def run[A](task: => Task[Unit], answer: => Task[A])(exited: TaskExit => Unit): Task[A] = ZIO.uninterruptibleMask { restore => @volatile var gone = false
      restore(ZIO.suspend(task)).exit.flatMap(e => ZIO.succeed { gone = true; exited(how(e)) }).forkDaemon.flatMap { fiber =>
        restore(ZIO.suspend(answer)).onExit(e => ZIO.unless(gone)(fiber.interruptFork) *> ZIO.when(e.isSuccess)(fiber.inheritAll)) } }
    def inline[A](task: => Task[Unit], answer: => Task[A])(exited: TaskExit => Unit): Task[A] = ZIO.uninterruptibleMask(restore => restore(ZIO.suspend(task)).exit.flatMap(e => ZIO.succeed(exited(how(e)))) *> restore(ZIO.suspend(answer)))
    // "Protect only the bounded transfer": the value cannot be lost between create and commit. What create itself does can be interrupted.
    def handoff[A](create: => Task[A])(commit: A => Unit, rollback: A => Task[Unit]): Task[Unit] = ZIO.uninterruptibleMask(restore => (protect match { case Protect.Value => restore(ZIO.suspend(create)); case Protect.Create => ZIO.suspend(create); case Protect.Apart => restore(ZIO.suspend(create)).forkDaemon.flatMap(_.join) }) /* An interruption reaches the children of a fiber, even while that fiber cannot be interrupted. A daemon is no child. */.flatMap(a => ZIO.succeed(commit(a)))) }
  def launch[A](f: => Task[A]) = Unsafe.unsafe { implicit u => val fiber = rt.unsafe.fork(ZIO.suspend(f)); val p = Promise[A]()
    fiber.unsafe.addObserver { case Exit.Success(a) => p.success(a); case Exit.Failure(c) => p.failure(c.squash) }; (p.future, Some(() => Unsafe.unsafe { implicit u => rt.unsafe.runToFuture(fiber.interrupt.unit) })) }
  private val ref = Unsafe.unsafe { implicit u => FiberRef.unsafe.make("none") }
  override val local = Some((ref.get, (s: String) => ref.set(s)))
  override def timeout[A](f: Task[A], ms: Int) = Some(f.timeout(ms.millis)); override val cancelSelf = Some(ZIO.interrupt)
  override def bracket[A](create: Task[A])(close: A => Task[Unit]) = Some(ZIO.scoped(ZIO.acquireRelease(create)(a => close(a).orDie) *> ZIO.never))
  def main(args: Array[String]): Unit = new Check(this).main(args)
}
