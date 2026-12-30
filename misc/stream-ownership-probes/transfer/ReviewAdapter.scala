package spoonbill.effect.scoped

/** Bridge the separately supplied round 5 probes to the private API.
  * Only this fixture adapts their plain function resource into a sink.
  * No production opening capability has to be unsealed for the probes.
  */
object Way extends StreamInterpreter {
  private[scoped] def scoped[F[_], R](runtime: StreamRuntime[F])(consume: Scope[F] => F[R]): F[R] =
    throw new UnsupportedOperationException("The adapter only needs a reservation")

  def adapt[F[_]](page: Scope[F], sink: Resource[F, Int => F[Unit]], last: () => F[Unit]): Resource[F, Sink[F, Int]] = {
    final class Target(val put: Int => F[Unit]) extends Sink[F, Int] {
      def write(n: Int) = put(n)
      def finish() = last()
    }
    Resource[F, Sink[F, Int]](
      o => sink.open(new Reservation[F, Int => F[Unit]] {
        def onStop(signal: => F[Unit]) = o.onStop(signal)
        def acquire(create: => F[Int => F[Unit]])(rollback: (Int => F[Unit]) => F[Unit]) =
          o.acquire(page.effect.map(create)(new Target(_)))(s => rollback(s.asInstanceOf[Target].put))
      }),
      s => sink.interrupt(s.asInstanceOf[Target].put),
      s => sink.close(s.asInstanceOf[Target].put)
    )
  }

  def copy[F[_]](page: Scope[F], source: Stream[F, Int], sink: Resource[F, Int => F[Unit]], last: () => F[Unit]): F[Unit] =
    page.transfer(source, adapt(page, sink, last))
}

object Exchange {
  val name = "a receipt of the exchange"
  // The host fixture already installs this reporter on the page runtime.
  def open[F[_]](report: Throwable => Unit): Exchange[F] = new Exchange[F]
}

final class Exchange[F[_]] {
  @volatile private var receipt = Option.empty[TransferReceipt[F]]
  @volatile private var primary = Option.empty[ScopeMachine.Cause]

  def copy(page: Scope[F], source: Stream[F, Int], sink: Resource[F, Int => F[Unit]]): F[Unit] = {
    val f = page.effect
    val current = page.newReceipt()
    receipt = Some(current)
    f.flatMap(current.transfer(source, Way.adapt(page, sink, () => f.unit))) { result =>
      primary = result.primary
      result.primary.fold(f.unit)(c => f.fail(StreamControl.error(c)))
    }
  }
  def handled(): Unit = receipt.foreach(r => primary.foreach(r.handled))
  def end(): Unit = receipt.foreach(_.end())
}
