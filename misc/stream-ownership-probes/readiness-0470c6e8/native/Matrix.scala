package spoonbill.effect.scoped
import scala.concurrent.{Await, Future, Promise, ExecutionContext}
import scala.concurrent.duration.*
import scala.util.Try
import scala.jdk.CollectionConverters.*
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger

/**
 * Exercise terminal outcomes across six plan shapes and two consumption styles.
 */
final class Matrix[F[_]](raw: StreamBackend[F]) {
  val f                                   = raw.effect
  private def awaitGate[A](p: Promise[A]) =
    f.promise[A](cb => p.future.onComplete(t => cb(t.toEither))(ExecutionContext.parasitic))
  private def signal(p: Promise[Unit])                                                                 = f.delay { p.trySuccess(()); () }
  private def ended[A](g: Future[A]): Try[A]                                                           = Await.ready(g, 4.seconds).value.get
  private def one(shape: String, op: String, stop: Boolean, linked: Boolean, secondary: Boolean): Unit = {
    val reports = new ConcurrentLinkedQueue[Throwable]
    val failed  = new ConcurrentLinkedQueue[Throwable]
    val backend = new StreamBackend[F](f) {
      def observer(cb: TaskExit => Unit)(e: TaskExit): Unit = {
        e match { case TaskExit.Failed(t) => failed.add(t); case _ => () }; cb(e)
      }
      def run[A](task: => F[Unit], answer: => F[A])(cb: TaskExit => Unit)        = raw.run(task, answer)(observer(cb))
      def inline[A](task: => F[Unit], answer: => F[A])(cb: TaskExit => Unit)     = raw.inline(task, answer)(observer(cb))
      def handoff[A](create: => F[A])(commit: A => Unit, rollback: A => F[Unit]) = raw.handoff(create)(commit, rollback)
    }
    val runtime          = StreamRuntime.bind(backend, e => { reports.add(e); () })
    val owner            = Promise[Scope[F]](); val entered               = Promise[Unit](); val gate = Promise[Unit]()
    val count            = new AtomicInteger
    val error            = new Exception("primary:" + op); val closeError = new Exception("cleanup")
    def blocked: F[Unit] = f.uncancelable(f.flatMap(signal(entered))(_ => awaitGate(gate)))
    val source           = new Input[F, Int] {
      def read(): F[Option[Int]] = op match {
        case "read"  => f.fail(error)
        case "late"  => f.uncancelable(f.flatMap(blocked)(_ => f.fail(error)))
        case "close" => f.none
        case _       => f.pure(Some(7))
      }
      def close(): F[Unit] = f.flatMap(f.delay(count.incrementAndGet()))(_ =>
        f.flatMap(if (op == "late") f.unit else blocked)(_ =>
          if (secondary) f.fail(closeError) else if (op == "close") f.fail(error) else f.unit
        )
      )
      def interrupt() = f.unit
    }
    val resource = Resource[F, Input[F, Int]](
      o => f.flatMap(o.acquire(f.pure(source))(_.close()))(_ => if (op == "after") f.fail(error) else f.unit),
      _.interrupt(),
      _.close()
    )
    val session = Resource[F, Unit](_.acquire(f.unit)(_ => f.unit), _ => f.unit, _ => f.unit)
    val outcome = f.toFuture(runtime.scoped { root =>
      owner.success(root)
      def execute(s: Stream[F, Int]): F[Option[Int]] = {
        val joined = shape match {
          case "using" | "usingOffer" => Stream.using(session)(_ => s)
          case "usingUsing"           => Stream.using(session)(_ => Stream.using(session)(_ => s))
          case "merge"                => Stream.Values[F, Int](Vector(1)).flatMap(_ => s)
          case _                      => s
        }
        val plan = if (op == "eval") joined.evalMap(n => f.fail[Int](error)) else joined
        if (linked) root.use(plan)(_.pull()) else f.flatMap(root.open(plan))(_.pull())
      }
      if (shape.endsWith("Offer")) f.flatMap(root.offer(resource))(o => execute(o.stream))
      else execute(Stream.Source(resource))
    })
    val page = Await.result(owner.future, 4.seconds)
    Await.result(entered.future, 4.seconds)
    if (stop) Await.result(f.toFuture(page.requestStop()), 4.seconds)
    gate.success(())
    val received = ended(outcome)
    val cleanup  = ended(f.toFuture(page.awaitReleased()))
    assert(count.get == 1, s"close count=$count")
    for (e <- if (secondary) List(error, closeError) else List(error)) {
      val receipts = reports.asScala.count(
        _ eq e
      ) + (if (received.failed.toOption.exists(_ eq e) || cleanup.failed.toOption.exists(_ eq e)) 1 else 0)
      require(
        receipts == 1,
        s"shape=$shape op=$op stop=$stop linked=$linked secondary=$secondary " +
          s"receipts=$receipts for ${e.getMessage} failed=${failed.contains(e)} result=$received cleanup=$cleanup reports=$reports"
      )
    }
  }
  def run(): Unit = {
    var count = 0
    for {
      shape     <- List("simple", "using", "usingUsing", "bareOffer", "usingOffer", "merge")
      op        <- List("after", "read", "eval", "close", "late")
      stop      <- List(true, false)
      linked    <- List(false, true)
      secondary <- List(true, false) if !secondary || op != "close"
    } {
      one(shape, op, stop, linked, secondary)
      count += 1
    }
    println(s"checked=$count")
  }
}
