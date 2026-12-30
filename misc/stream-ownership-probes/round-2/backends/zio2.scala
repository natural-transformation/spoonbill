package spoonbill.effect.proposal
import scala.concurrent.{Future, Promise}
import zio.{Exit, FiberRef, Runtime, Task, Unsafe, ZIO}
object HostMain extends Host[Task] {
  val rt = Runtime.default; val name = "ZIO 2"; val effect = spoonbill.zio.taskEffectInstance(rt)
  def launch[A](f: Task[A]) = Unsafe.unsafe { implicit u => val fiber = rt.unsafe.fork(f); val p = Promise[A]()
    fiber.unsafe.addObserver { case Exit.Success(a) => p.success(a); case Exit.Failure(c) => p.failure(c.squash) }
    (p.future, Some(() => Unsafe.unsafe { implicit u => rt.unsafe.runToFuture(fiber.interrupt.unit) })) }
  override val backend = Some(new Native.Backend[Task] { // the child inherits the caller's FiberRefs, and gives its changes back
    def raced[A](task: Task[Unit], answer: Future[A]): Task[A] = ZIO.uninterruptibleMask { restore => restore(task).forkDaemon.flatMap { fiber =>
      restore(effect.promise[A](cb => answer.onComplete(t => cb(t.toEither))(using scala.concurrent.ExecutionContext.parasitic))).onExit { case Exit.Success(_) => fiber.interrupt *> fiber.inheritAll; case _ => fiber.interruptFork } } } })
  def context(trial: Native.Trial[Task]): List[String] = List(scala.concurrent.Await.result(launch(ZIO.scoped(for {
    ref <- FiberRef.make("none"); _ <- ref.set("request 7"); seen <- zio.Ref.make(""); step <- zio.Ref.make("")
    _ <- trial.root(_ => ())(_.use(Stream.Values[Task, Int](Vector(1)).evalMap(n => ref.get.flatMap(seen.set) *> ref.set("changed").as(n)))(_.foreach(_ => ref.get.flatMap(step.set))))
    a <- seen.get; b <- step.get; c <- ref.get } yield s"the caller's FiberRef says 'request 7': an evalMap effect sees '$a', a foreach step sees '$b', afterwards the caller sees '$c'"))._1, scala.concurrent.duration.Duration(5, "s")))
  def main(args: Array[String]): Unit = new NativeCheck[Task](this).main(args(0).toInt, context)
}
