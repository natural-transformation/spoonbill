package spoonbill.effect.scoped
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import scala.concurrent.{Await, Future, Promise, ExecutionContext}
import scala.concurrent.duration.*
import scala.util.{Try, Failure}
import spoonbill.effect.Effect

/** Pause on either side of the runtime acceptance boundary. */
final class NativeGate[F[_]](native: StreamBackend[F]) {
  def run(): Unit = for {
    phase <- List("lift", "propagate")
    path  <- List("open", "read", "offer", "after")
    stop  <- List(false, true)
  } {
    val reports                   = new ConcurrentLinkedQueue[Throwable]
    val failed                    = new IllegalStateException("opening failed")
    val paused                    = Promise[Unit]()
    val gate                      = Promise[Unit]()
    val scope                     = Promise[Scope[F]]()
    val base                      = native.effect
    def await[A](f: Future[A]): A = Await.result(f, 4.seconds)
    val forwarded                 = new AtomicBoolean
    val selected                  = new Effect[F] {
      export base.{
        pure,
        delay,
        uncancelable,
        unit,
        never,
        promise,
        promiseF,
        flatMap,
        map,
        recover,
        recoverF,
        start,
        blocking,
        fork,
        sequence,
        runAsync,
        run,
        toFuture
      }
      override def guarantee[A](task: F[A])(fin: => F[Unit]) = base.guarantee(task)(fin)
      def pause[A](body: => F[A]): F[A]                      = base.flatMap(base.promise[Unit] { cb =>
        gate.future.onComplete(t => cb(t.toEither))(ExecutionContext.parasitic)
        paused.trySuccess(())
        ()
      })(_ => body)
      def fail[A](error: Throwable): F[A] = if (error ne failed) base.fail(error)
      else if (phase == "lift") pause(base.fail(error))
      else { forwarded.set(true); base.fail(error) }
      def fromTry[A](v: => Try[A]): F[A] = {
        val x = v
        if ((x == Failure(failed)) && forwarded.get) pause(base.fromTry(x)) else base.fromTry(x)
      }
    }
    val observed = new StreamBackend[F](selected) {
      def run[A](t: => F[Unit], a: => F[A])(cb: TaskExit => Unit)           = native.run(t, a)(cb)
      def inline[A](t: => F[Unit], a: => F[A])(cb: TaskExit => Unit)        = native.inline(t, a)(cb)
      def handoff[A](c: => F[A])(commit: A => Unit, rollback: A => F[Unit]) = native.handoff(c)(commit, rollback)
    }
    val runtime = StreamRuntime.bind(observed, e => { reports.add(e); () })
    val input   = new Input[F, Int] {
      def read() = base.fail[Option[Int]](failed); def interrupt() = base.unit; def close() = base.unit
    }
    val res = Resource[F, Input[F, Int]](
      o =>
        path match {
          case "open" | "offer" => base.fail(failed)
          case "after"          => base.flatMap(o.acquire(base.pure(input))(_.close()))(_ => base.fail(failed))
          case _                => o.acquire(base.pure(input))(_.close())
        },
      _.interrupt(),
      _.close()
    )
    val run = base.toFuture(runtime.scoped[Unit] { owner =>
      scope.success(owner)
      if (path == "offer") base.map(owner.offer(res))(_ => ())
      else base.flatMap(owner.open(Stream.Source(res)))(cursor => base.map(cursor.pull())(_ => ()))
    })
    val owner = await(scope.future)
    await(paused.future)
    if (stop) await(base.toFuture(owner.requestStop())) else gate.success(())
    val result = Try(await(run))
    gate.trySuccess(())
    val logged = reports.toArray.toList
    val wanted = if (stop && phase == "lift") List(failed) else Nil
    println(s"phase=$phase path=$path stop=$stop result=$result reports=$logged")
    assert(if (stop) result.failed.get.isInstanceOf[StreamCanceled] else result == Failure(failed))
    assert(logged == wanted)
  }
}
