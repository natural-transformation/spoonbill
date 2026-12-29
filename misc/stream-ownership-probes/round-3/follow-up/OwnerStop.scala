package spoonbill.effect.proposal

import scala.concurrent.{Await, Future, Promise}
import scala.concurrent.duration.*


object OwnerStop {
  def run[F[_]](host: Host[F], one: Boolean): Unit = {
    val F = host.effect
    val trial = new Trial(Rules.mine.copy(inline = one))
    val engine = trial.engine(trial.bind(host.backend(Protect.Apart)))
    val owner = Promise[Watch]()
    val offered = Promise[OneShot[F, Int]]()
    val started = Promise[Unit]()
    val gate = Promise[Unit]()
    val closed = Promise[Unit]()
    def await[A](a:Future[A]) = Await.result(a, 4.seconds)
    val in = new Input[F,Int] {
      def read() = F.pure(Some(1))
      def interrupt() = F.unit
      def close() = F.delay { closed.trySuccess(()); () }
    }
    val resource = Resource[F,Input[F,Int]](_.acquire(F.pure(in))(_.close()),_.interrupt(),_.close())
    val (sourceEnd, _) = host.launch(engine.root[Unit](s => {owner.trySuccess(s); ()}) { s =>
      F.flatMap(s.offer(resource))(o => F.flatMap(F.delay { offered.success(o); () })(_ => F.never[Unit]))
    })
    val o = await(offered.future)
    val stream = o.stream.evalMap(n => F.flatMap(F.delay {started.trySuccess(()); ()})(_ =>
      F.promise[Int](cb => gate.future.onComplete(_ => cb(Right(n)))(using scala.concurrent.ExecutionContext.parasitic))))
    val (reader, _) = host.launch(engine.root[String](_ => ()) { page =>
      F.flatMap(page.open(stream))(c => F.recover(F.map(c.pull())(_ => "value")) { case _ => "caught" })
    })
    await(started.future)
    await(owner.future).stop()
    Thread.sleep(700)
    println(s"${host.name}, inline=$one: after issuer stop with gated evalMap: reader settled=${reader.isCompleted}, input closed=${closed.isCompleted}, issuer settled=${sourceEnd.isCompleted}")
    gate.trySuccess(())
    val after = Await.ready(reader,3.seconds).value
    println(s"  after opening gate: reader=$after, issuer=${Await.ready(sourceEnd, 3.seconds).isCompleted}, closed=${closed.isCompleted}")
  }
  def main(args: Array[String]): Unit = {
    List(false,true).foreach(run(HostMain,_))
    sys.exit(0)
  }
}
