package spoonbill.effect.proposal
import cats.effect.{IO, IOLocal}
import cats.effect.unsafe.implicits.global
object HostMain extends Host[IO] {
  val name = "Cats Effect 3"; val effect = spoonbill.cats.withDefaultRuntime
  def launch[A](f: IO[A]) = { val (result, cancel) = f.unsafeToFutureCancelable(); (result, Some(cancel)) }
  override val backend = Some(new Native.Backend[IO] { // the child inherits the caller's IOLocals; its changes are lost
    def raced[A](task: IO[Unit], answer: scala.concurrent.Future[A]): IO[A] = IO.uncancelable { poll => task.start.flatMap { fiber =>
      poll(effect.promise[A](cb => answer.onComplete(t => cb(t.toEither))(using scala.concurrent.ExecutionContext.parasitic))).guarantee(fiber.cancel.start.void) } } })
  def context(trial: Native.Trial[IO]): List[String] = List((for {
    ref <- IOLocal("none"); _ <- ref.set("request 7"); seen <- IO.ref(""); step <- IO.ref("")
    _ <- trial.root(_ => ())(_.use(Stream.Values[IO, Int](Vector(1)).evalMap(n => ref.get.flatMap(seen.set) *> ref.set("changed").as(n)))(_.foreach(_ => ref.get.flatMap(step.set))))
    a <- seen.get; b <- step.get; c <- ref.get } yield s"the caller's IOLocal says 'request 7': an evalMap effect sees '$a', a foreach step sees '$b', afterwards the caller sees '$c'").unsafeRunSync())
  def main(args: Array[String]): Unit = new NativeCheck[IO](this).main(args(0).toInt, context)
}
