package spoonbill.effect.scoped

import java.util.concurrent.{Executors, ScheduledExecutorService, TimeUnit}
import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger, AtomicReference}
import scala.collection.mutable
import scala.concurrent.{Await, ExecutionContext, Future, Promise}
import scala.concurrent.duration.*
import scala.util.{Random, Try}
import scala.util.control.NoStackTrace
import spoonbill.effect.Effect

/** The round 3 program generator adapted for the current Future interpreter.
  * Compute the expected values while building each description. A delivered
  * value carries its actual dependencies, including through joins and merges.
  */
object ScopedPrograms {
  private given ExecutionContext = ExecutionContext.parasitic
  private final class Fault(where: String) extends Exception(where) with NoStackTrace
  private final case class Counts(handles: Int, faults: Int, stopped: Boolean)

  def main(args: Array[String]): Unit = {
    val count = args.headOption.fold(10000)(_.toInt)
    val first = args.lift(1).fold(0L)(_.toLong)
    require(count > 0 && args.length <= 2, "Usage: ScopedPrograms [count] [first-seed]")
    val pool = Executors.newScheduledThreadPool(6)
    val problem = new AtomicReference[String]()
    def check(): Unit = Option(problem.get()).foreach(msg => throw new AssertionError(msg))
    var handles, faults, stops = 0L
    try {
      for (i <- 0 until count) {
        val seed = first + i
        val stats = try new Program(seed, pool, problem).run()
        catch { case e: Exception => throw new AssertionError(s"seed=$seed", e) }
        check()
        handles += stats.handles
        faults += stats.faults
        if (stats.stopped) stops += 1
      }
    } finally {
      pool.shutdown()
      if (!pool.awaitTermination(5, TimeUnit.SECONDS)) pool.shutdownNow()
    }
    check()
    println(s"firstSeed=$first programs=$count handles=$handles injectedErrors=$faults stopped=$stops")
  }

  private final class Program(seed: Long, pool: ScheduledExecutorService, problem: AtomicReference[String]) {
    private val random = new Random(seed)
    private val failing = random.nextInt(3) == 0
    private val async = ExecutionContext.fromExecutor(pool)
    private val opened, closed = new AtomicInteger
    private val failures = mutable.Map.empty[Throwable, String]
    private val page = Promise[Scope[Future]]()
    private val seen = mutable.ArrayBuffer.empty[Int]
    private def bad(message: String): Unit = { problem.compareAndSet(null, s"seed=$seed $message"); () }
    private def chance(n: Int): Boolean = failing && random.nextInt(n) == 0
    private def answer[A](body: => A): Future[A] =
      if (random.nextInt(3) == 0) Future.fromTry(Try(body)) else Future(body)(async)

    // Each injection creates a fresh Throwable. A replay of the retained
    // cleanup error can account for that error only, never for another one.
    private def fail(where: String): Nothing = {
      val e = new Fault(where)
      synchronized { failures(e) = "pending" }
      throw e
    }

    private def observe(e: Throwable, channel: String): Unit = synchronized {
      failures.get(e) match {
        case Some("pending") => failures(e) = channel
        case Some(previous)  => bad(s"duplicate $e via $previous and $channel")
        case None            => bad(s"unexpected $channel error $e")
      }
    }

    private final class Handle(owners: List[Handle]) {
      private val users = new AtomicInteger
      private val stopped, closing = new AtomicBoolean
      private val brokenClose = chance(12)
      private val brokenStop = chance(12)
      opened.incrementAndGet()
      owners.foreach(_.enter())

      def enter(): Unit = {
        users.incrementAndGet()
        if (closing.get()) bad("use after close")
      }
      def leave(): Unit = { users.decrementAndGet(); () }
      def interrupt(): Future[Unit] = answer {
        if (stopped.getAndSet(true) || closing.get()) bad("late or duplicate interrupt")
        if (brokenStop) fail("interrupt")
      }
      def close(): Future[Unit] = {
        if (closing.getAndSet(true)) bad("duplicate close")
        if (users.get() != 0) bad("closed during a read or a step, or before a dependent resource")
        answer[Unit](if (brokenClose) fail("close")).transform { result =>
          owners.foreach(_.leave())
          closed.incrementAndGet()
          result
        }
      }
    }

    private def using[A](handles: List[Handle])(body: => Future[A]): Future[A] = {
      handles.foreach(_.enter())
      Try(body).fold(Future.failed, identity).transform { result =>
        handles.foreach(_.leave())
        result
      }
    }

    private type Owners = List[Handle]
    private case class Value(n: Int, owners: Owners)
    private case class Plan(expected: Vector[Int], build: Owners => Stream[Future, Value])

    private def source(xs: Vector[Int], owners: Owners): Resource[Future, Input[Future, Value]] = {
      val breakAt = if (chance(5)) random.nextInt(xs.size + 1) else -1
      val after = chance(14)
      def create = answer[Input[Future, Value]] {
        if (chance(12)) fail("open")
        val handle = new Handle(owners)
        new Input[Future, Value] {
          private val reading = new AtomicBoolean
          private val index = new AtomicInteger
          def read() = using(handle :: owners) {
            if (reading.getAndSet(true)) bad("concurrent read")
            answer {
              val i = index.getAndIncrement()
              if (i > xs.size) bad("read past EOF")
              if (i == breakAt) fail("read")
              xs.lift(i).map(Value(_, handle :: owners))
            }.transform { result => reading.set(false); result }
          }
          def interrupt() = handle.interrupt()
          def close() = handle.close()
        }
      }
      Resource[Future, Input[Future, Value]](
        o => o.acquire(create)(_.close()).map(_ => if (after) fail("after handoff")),
        _.interrupt(), _.close()
      )
    }

    private def leaf(xs: Vector[Int]): Plan =
      if (random.nextInt(4) == 0) Plan(xs, owners => Stream.Values(xs.map(Value(_, owners))))
      else Plan(xs, owners => Stream.Source(source(xs, owners)))

    private def generate(depth: Int): Plan = {
      def child() = generate(depth - 1)
      if (depth == 0) leaf(Vector.fill(random.nextInt(4))(random.nextInt(100)))
      else random.nextInt(9) match {
        case 0 =>
          val a = child()
          val b = child()
          Plan(a.expected ++ b.expected, owners => a.build(owners) ++ b.build(owners))
        case 1 =>
          val a = child()
          Plan(a.expected.map(_ + 1), owners => a.build(owners).map(v => v.copy(n = v.n + 1)))
        case 2 | 3 =>
          val a = child()
          Plan(a.expected.map(_ * 2), owners => a.build(owners).evalMap { v =>
            using(v.owners)(answer { if (chance(8)) fail("evalMap"); v.copy(n = v.n * 2) })
          })
        case 4 =>
          val a = child()
          Plan(a.expected, owners => {
            val session = Resource[Future, Handle](
              _.acquire(answer { if (chance(12)) fail("session"); new Handle(owners) })(_.close()),
              _.interrupt(), _.close()
            )
            Stream.using(session)(s => a.build(s :: owners))
          })
        case 5 =>
          val a = child()
          val ys = Vector.fill(random.nextInt(3))(random.nextInt(9))
          Plan(a.expected.map(_ + ys.sum), owners => a.build(owners).evalMapScoped { (scope, v) =>
            using(v.owners) {
              scope.use(Stream.Source(source(ys, owners)))(_.fold(v) { (acc, y) =>
                if (chance(8)) fail("scoped effect")
                acc.copy(n = acc.n + y.n)
              })
            }
          })
        case _ =>
          val width = 1 + random.nextInt(3)
          val children = Vector.fill(random.nextInt(5))(child())
          val outer = leaf(children.indices.toVector)
          Plan(rotate(width, children.map(_.expected)), owners =>
            outer.build(owners).interleaveMap(Width.from(width).get)(v => children(v.n).build(owners)))
      }
    }

    // Round-robin oracle independent of StreamMergeMachine. An exhausted
    // slot may take another child, but a newly empty child ends that turn.
    private def rotate(width: Int, children: Vector[Vector[Int]]): Vector[Int] = {
      val slots = Array.fill[Iterator[Int]](width)(Iterator.empty)
      val rest = children.iterator
      val out = Vector.newBuilder[Int]
      while (rest.hasNext || slots.exists(_.hasNext)) {
        for (i <- slots.indices) {
          if (!slots(i).hasNext && rest.hasNext) slots(i) = rest.next().iterator
          if (slots(i).hasNext) out += slots(i).next()
        }
      }
      out.result()
    }

    def run(): Counts = {
      given StreamRuntime[Future] = StreamRuntime.future(Effect.futureEffect, observe(_, "report"))
      val plan = generate(1 + random.nextInt(4))
      val offered = random.nextInt(5) == 0
      val prefix = if (offered) Vector.fill(random.nextInt(3))(random.nextInt(100)) else Vector.empty
      val expected = prefix ++ plan.expected
      val limit = random.nextInt(expected.size + 2)
      val mode = random.nextInt(8)
      val bracket = random.nextBoolean()

      def consume(cursor: Cursor[Future, Value]): Future[String] = {
        def pull(): Future[String] =
          if (mode == 1 && seen.size == limit) Future.successful("early")
          else if (mode == 2 && seen.size == limit) answer(fail("consumer"))
          else cursor.pull().flatMap {
            case Some(v) => seen += v.n; pull()
            case None    => Future.successful("end")
          }
        def step(v: Value): Future[Unit] = using(v.owners)(answer {
          seen += v.n
          if (mode == 6 && seen.size > limit) fail("step")
        })
        val result = if (mode >= 4 && mode <= 6) cursor.foreach(step).map(_ => "end") else pull()
        if (mode < 6) result else result.recover { case e: Fault => observe(e, "handler"); "handled" }
      }

      val run = Scope.scoped[Future, String] { scope =>
        page.success(scope)
        def traverse(stream: Stream[Future, Value]) =
          if (bracket) scope.use(stream)(consume) else scope.open(stream).flatMap(consume)
        if (offered) scope.offer(source(prefix, Nil)).flatMap(o => traverse(o.stream ++ plan.build(Nil)))
        else traverse(plan.build(Nil))
      }
      val root = Await.result(page.future, 5.seconds)
      if (mode == 3 || mode == 5) pool.schedule(
        (() => { root.requestStop(); () }): Runnable, random.nextInt(300).toLong, TimeUnit.MICROSECONDS
      )
      val result = Await.ready(run, 5.seconds).value.get
      val cleanup = Await.ready(root.awaitReleased(), 5.seconds).value.get.failed.toOption
      val stopped = result.failed.toOption.exists(_.isInstanceOf[StreamCanceled])
      if (stopped && mode != 3 && mode != 5) bad("unexpected cancellation")
      if (!stopped) result.failed.foreach(observe(_, "result"))
      if (root.activeChildren != 0 || opened.get != closed.get)
        bad(s"after completion children=${root.activeChildren} opened=${opened.get} closed=${closed.get}")
      if (!expected.startsWith(seen) || (result.toOption.contains("end") && seen != expected))
        bad(s"expected=$expected got=$seen result=$result")

      // A report and the completion promise may run on different workers.
      def missing = synchronized {
        failures.collect { case (e, "pending") if !cleanup.exists(_ eq e) => e }.toList
      }
      val until = 1.second.fromNow
      while (missing.nonEmpty && until.hasTimeLeft()) Thread.sleep(1)
      if (missing.nonEmpty) bad(s"missing $missing, result=$result cleanup=$cleanup")
      Counts(opened.get, synchronized(failures.size), stopped)
    }
  }
}
