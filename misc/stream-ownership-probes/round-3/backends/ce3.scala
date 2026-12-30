package spoonbill.effect.proposal
import cats.effect.{IO, IOLocal, Outcome as End}
import cats.effect.unsafe.implicits.global
import scala.concurrent.duration.*
object HostMain extends Host[IO] {
  val name = "Cats Effect 3"; val effect = spoonbill.cats.withDefaultRuntime
  private def how(e: End[IO, Throwable, ?]): TaskExit = e match { case End.Succeeded(_) => TaskExit.Completed; case End.Canceled() => TaskExit.Canceled; case End.Errored(e) => TaskExit.Failed(e) }
  def backend(protect: Protect) = new StreamBackend[IO](effect) with Inline[IO] {
    // The worker inherits the caller's IOLocals. Its changes are lost, because Cats Effect has no public way to take them back.
    def run[A](task: => IO[Unit], answer: => IO[A])(exited: TaskExit => Unit): IO[A] = IO.uncancelable { poll => @volatile var gone = false
      IO.defer(task).guaranteeCase(e => IO { gone = true; exited(how(e)) }).attempt.start.flatMap(fiber => poll(IO.defer(answer)).guarantee(IO.defer(if (gone) IO.unit else fiber.cancel.start.void))) }
    def inline[A](task: => IO[Unit], answer: => IO[A])(exited: TaskExit => Unit): IO[A] = IO.defer(task).guaranteeCase(e => IO(exited(how(e)))).attempt.flatMap(_ => answer)
    def handoff[A](create: => IO[A])(commit: A => Unit, rollback: A => IO[Unit]): IO[Unit] = IO.uncancelable(poll => (protect match { case Protect.Value => poll(IO.defer(create)); case Protect.Create => IO.defer(create); case Protect.Apart => IO.defer(create).start.flatMap(_.joinWith(IO.raiseError(new StreamCanceled))) }).flatMap(a => IO(commit(a)))) }
  def launch[A](f: => IO[A]) = { val (result, cancel) = IO.defer(f).unsafeToFutureCancelable(); (result, Some(cancel)) }
  private val ref = IOLocal("none").unsafeRunSync()
  override val local = Some((ref.get, (s: String) => ref.set(s)))
  override def timeout[A](f: IO[A], ms: Int) = Some(f.map(Option(_)).timeoutTo(ms.millis, IO.pure(None))); override val cancelSelf = Some(IO.canceled)
  override def bracket[A](create: IO[A])(close: A => IO[Unit]) = Some(cats.effect.Resource.make(create)(close).use(_ => IO.never))
  def main(args: Array[String]): Unit = new Check(this).main(args)
}
