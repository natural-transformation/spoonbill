package spoonbill.effect.scoped

import java.util.concurrent.{ConcurrentLinkedQueue, LinkedBlockingQueue, TimeUnit}
import scala.concurrent.{ExecutionContext, Future}
import spoonbill.effect.Effect

/** The page and published-stream control used by both round 8 measurements. */
abstract class Page[F[_]](val name: String) {
  def backend: StreamBackend[F]
  protected lazy val f: Effect[F] = backend.effect

  protected def input(n: Int): Resource[F, Input[F, Int]] = {
    def create = f.delay(new Input[F, Int] {
      private var i = 0
      def read() = f.delay { i += 1; Option.when(i <= n)(i) }
      def interrupt() = f.unit
      def close() = f.unit
    })
    Resource(_.acquire(create)(_.close()), _.interrupt(), _.close())
  }

  protected def scoped(runtime: StreamRuntime[F], n: Int): F[Unit] =
    runtime.scoped(_.use(Stream.Source(input(n)))(_.foreach(_ => f.unit)))

  protected def published(): F[Unit] = {
    given Effect[F] = f
    val source = new spoonbill.effect.Stream[F, Int] {
      private var i = 0
      def pull() = f.delay { i += 1; Option.when(i <= 10)(i) }
      def cancel() = f.unit
    }
    source.foreach(_ => f.unit)
  }
}

/** Drive the executor one existing batch at a time. Work queued by that
  * batch waits for the next round. Subtract the startup cost of F[Unit].
  */
abstract class Turns[F[_]](name: String) extends Page[F](name) {
  private val queue = new LinkedBlockingQueue[Runnable]()
  protected val executor: ExecutionContext = ExecutionContext.fromExecutor(task => { queue.add(task); () })
  def start(program: => F[Unit]): Future[Unit]

  private def count(program: => F[Unit]): (Int, Int) = {
    val batch = new java.util.ArrayList[Runnable]
    val result = start(program)
    var tasks, rounds, idle = 0
    while (!result.isCompleted) {
      val first = queue.poll(50, TimeUnit.MILLISECONDS)
      if (first == null) {
        idle += 1
        require(idle < 20, s"$name failed to make progress")
      } else {
        idle = 0
        batch.clear()
        batch.add(first)
        queue.drainTo(batch)
        rounds += 1
        batch.forEach { task =>
          if (!result.isCompleted) tasks += 1
          task.run()
        }
      }
    }
    result.value.get.get
    // Let trailing callbacks finish outside this count and the next one.
    var extra = queue.poll(20, TimeUnit.MILLISECONDS)
    while (extra != null) { extra.run(); extra = queue.poll(20, TimeUnit.MILLISECONDS) }
    (tasks, rounds)
  }

  def main(args: Array[String]): Unit = {
    val reports = new ConcurrentLinkedQueue[Throwable]()
    val runtime = new StreamEngine(e => { reports.add(e); () }, executor).bind(backend)
    count(runtime.scoped(_.scoped(_ => f.unit)))
    val (baseTasks, baseRounds) = count(f.unit)
    def measure(label: String)(program: => F[Unit]): Int = {
      val (tasks, rounds) = count(program)
      require(tasks >= baseTasks && rounds >= baseRounds)
      println(s"$name | $label | ${tasks - baseTasks} tasks in ${rounds - baseRounds} rounds")
      rounds - baseRounds
    }

    // A faster traversal must still deliver every value in order. The
    // controlled executor runs each callback on this same driver thread.
    def traversal(label: String, n: Int): Int = {
      var seen = 0
      val rounds = measure(label)(runtime.scoped(_.use(Stream.Source(input(n)))(_.foreach { value =>
        seen += 1
        require(value == seen, s"$name delivered $value at position $seen")
        f.unit
      })))
      require(seen == n, s"$name delivered $seen of $n values")
      rounds
    }

    measure("empty page")(runtime.scoped(_ => f.unit))
    measure("nested scope")(runtime.scoped(_.scoped(_ => f.unit)))
    measure("one resource, no reads")(runtime.scoped(_.useResource(input(10))(_ => f.unit)))
    measure("one cursor, no pulls")(runtime.scoped(_.use(Stream.Source(input(10)))(_ => f.unit)))
    traversal("foreach, EOF only", 0)
    val ten = traversal("foreach, 10 values", 10)
    val hundred = traversal("foreach, 100 values", 100)
    measure("ten separate pulls")(runtime.scoped(_.use(Stream.Source(input(10))) { cursor =>
      def go(n: Int): F[Unit] = if (n == 0) f.unit else f.flatMap(cursor.pull())(_ => go(n - 1))
      go(10)
    }))
    measure("session, 10 rows")(runtime.scoped(
      _.use(Stream.using(input(0))(_ => Stream.Source(input(10))))(_.foreach(_ => f.unit))
    ))
    val sink = Resource[F, Sink[F, Int]](_.acquire(f.delay(new Sink[F, Int] {
      def write(n: Int) = f.unit
      def finish() = f.unit
    }))(_ => f.unit), _ => f.unit, _ => f.unit)
    measure("copy, 10 values")(runtime.scoped(_.transfer(Stream.Source(input(10)), sink)))
    measure("published, 10 values")(published())
    require(reports.isEmpty, reports.toString)
    if (ten > args(0).toInt || hundred > args(1).toInt) {
      System.err.println(s"$name exceeded the foreach round limits of ${args(0)} and ${args(1)}")
      sys.exit(1)
    }
  }
}
