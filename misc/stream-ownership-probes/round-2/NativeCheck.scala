package spoonbill.effect.proposal

import java.util.concurrent.{ConcurrentLinkedQueue, Executors, ScheduledExecutorService, TimeUnit}
import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger, AtomicReference}
import scala.concurrent.{Await, ExecutionContext, Future, Promise}
import scala.concurrent.duration.*
import scala.util.{Failure, Random, Success, Try}
import spoonbill.effect.Effect

/** How a backend starts a run from outside, and how it interrupts it. */
trait Host[F[_]] { def name: String; def effect: Effect[F]; def backend: Option[Native.Backend[F]] = None; def launch[A](f: F[A]): (Future[A], Option[() => Future[Unit]]) }

final class NativeCheck[F[_]](host: Host[F]) {
  private given F: Effect[F] = host.effect
  private val trial = new Native.Trial[F](host.backend.filter(_ => Model.patched))
  private val label = s"${host.name}, ${if (Model.patched) s"with my changes${if (host.backend.isEmpty) ", without an operation to interrupt" else ""}" else "as written"}"
  import trial.Run
  private val threads: ScheduledExecutorService = Executors.newScheduledThreadPool(6, r => { val t = new Thread(r); t.setDaemon(true); t })
  private val pool = ExecutionContext.fromExecutor(threads); private type Plan[A] = Stream[F, A]
  private def await[A](f: Future[A], ms: Int = 5000): Try[A] = Try(Await.result(f, ms.millis))
  private def async[A](value: => A): F[A] = F.promise(cb => pool.execute(() => cb(Try(value).toEither)))
  private def from[A](p: Promise[A]): F[A] = F.promise(cb => p.future.onComplete(t => cb(t.toEither))(using ExecutionContext.parasitic))
  private def later(ms: Long)(f: => Unit): Unit = { threads.schedule((() => f): Runnable, ms, TimeUnit.MILLISECONDS); () }

  private val duringRead = new AtomicInteger
  final class Ledger { val opened = new AtomicInteger; val closed = new AtomicInteger; val wrong = new AtomicReference[String](null); def bad(t: String): Unit = { wrong.compareAndSet(null, t); () } }
  final class Leaf(items: Vector[Int], random: Random, ledger: Ledger, failing: Boolean) {
    private val late = random.nextInt(3); private val breakAt = if (failing && random.nextInt(5) == 0) random.nextInt(items.size + 1) else -1
    private val noOpen = failing && random.nextInt(12) == 0; private val noClose = failing && random.nextInt(12) == 0; private val noInterrupt = failing && random.nextInt(12) == 0
    val users = new AtomicInteger; @volatile var closing = false
    private def answer[A](value: => A): F[A] = if (late == 0 || (late == 1 && ledger.opened.get % 2 == 0)) F.delay(value) else async(value)
    /** An effect or a step that uses the value. However it ends, it says so. */
    def used[A](f: => F[A]): F[A] = F.guarantee(F.delayAsync { users.incrementAndGet(); if (closing) ledger.bad("started after the close"); f })(F.delay { if (closing) ledger.bad("closed under a running effect"); users.decrementAndGet(); () })
    val plan: Plan[Int] = Stream.resource[F, Int] { o => o.acquire(answer {
      if (noOpen) throw new Exception("open"); ledger.opened.incrementAndGet(); val done = new AtomicInteger; val reading = new AtomicBoolean; val at = new AtomicInteger; val signals = new AtomicInteger
      new Input[F, Int] {
        def read() = F.uncancelable(F.delayAsync { // the physical read cannot be interrupted, so its effect says so
          if (done.get > 0) { if (Model.patched) ledger.bad("read after close") else { duringRead.incrementAndGet(); () } }; if (!reading.compareAndSet(false, true)) ledger.bad("two reads at once")
          answer { val k = at.getAndIncrement(); reading.set(false); if (k == breakAt) throw new Exception("read"); if (k > items.size) ledger.bad("read after the end"); items.lift(k) } })
        def interrupt() = answer { if (signals.incrementAndGet() > 1) ledger.bad("interrupted twice"); if (done.get > 0) ledger.bad("interrupted after close"); if (noInterrupt) throw new Exception("interrupt") }
        def close() = F.delayAsync { closing = true; if (reading.get) { if (Model.patched) ledger.bad("closed while it reads") else { duringRead.incrementAndGet(); () } }; if (users.get > 0) ledger.bad("closed under a running effect"); answer { if (done.incrementAndGet() > 1) ledger.bad("closed twice"); ledger.closed.incrementAndGet(); if (noClose) throw new Exception("close") } }
      } })(_ => F.unit) }
  }
  private def program(depth: Int, random: Random, ledger: Ledger, failing: Boolean): (Plan[Int], Vector[Int], Option[Leaf]) = {
    def items() = Vector.fill(random.nextInt(4))(random.nextInt(100))
    if (depth == 0) { val xs = items(); if (random.nextInt(4) == 0) (Stream.Values(xs), xs, None) else { val leaf = new Leaf(xs, random, ledger, failing); (leaf.plan, xs, Some(leaf)) } }
    else random.nextInt(6) match {
      case 0 => val (a, xs, _) = program(depth - 1, random, ledger, failing); val (b, ys, _) = program(depth - 1, random, ledger, failing); (a ++ b, xs ++ ys, None)
      case 1 => val (a, xs, l) = program(depth - 1, random, ledger, failing); (a.map(_ + 1), xs.map(_ + 1), l)
      case 2 | 3 => val (a, xs, l) = program(depth - 1, random, ledger, failing); val delayed = random.nextBoolean(); val broken = failing && random.nextInt(8) == 0
        def work(n: Int): F[Int] = if (broken) F.fail(new Exception("effect")) else if (delayed) async(n * 2) else F.delay(n * 2);
        (a.evalMap(n => l.fold(work(n))(_.used(work(n)))), xs.map(_ * 2), l)
      case _ => val width = 1 + random.nextInt(3); val children = Vector.fill(random.nextInt(5))(program(depth - 1, random, ledger, failing)); val xs = children.indices.toVector
        val outer: Plan[Int] = if (random.nextBoolean()) Stream.Values(xs) else new Leaf(xs, random, ledger, failing).plan;
        (outer.interleaveMap(Width.from(width).get)(k => children(k)._1), rotate(width, children.map(_._2)), None)
    }
  }
  private def rotate(width: Int, children: Vector[Vector[Int]]): Vector[Int] = {
    val slots = Array.fill[Option[Vector[Int]]](width)(None); var rest = children; var over = false; var turn = 0; val out = Vector.newBuilder[Int]
    while (!(over && slots.forall(_.isEmpty))) { val slot = turn % width; turn += 1; var fill = slots(slot).isEmpty
      if (!fill) slots(slot).get match { case head +: more => out += head; slots(slot) = Some(more); case _ => slots(slot) = None; fill = true }
      if (fill && !over) rest match { case child +: more => rest = more; child match { case head +: tail => out += head; slots(slot) = Some(tail); case _ => () }; case _ => over = true } }
    out.result()
  }

  def programs(seconds: Int): String = {
    val seed = System.nanoTime(); val end = System.nanoTime() + seconds * 1000000000L; var n = 0; var handles = 0L; var early = 0; var cut = 0; val ends = scala.collection.mutable.Map.empty[String, Int].withDefaultValue(0)
    while (System.nanoTime() < end) {
      val random = new Random(seed + n); n += 1; val ledger = new Ledger; val failing = random.nextInt(3) == 0; val (plan, expected, leaf) = program(1 + random.nextInt(4), random, ledger, failing)
      val got = new ConcurrentLinkedQueue[Int]; val way = random.nextInt(6); val limit = random.nextInt(expected.size + 2); val linked = random.nextBoolean(); val scope = new AtomicReference[Run]
      def consume(cursor: Cursor[F, Int]): F[String] = { def go(k: Int): F[String] = if (way == 1 && k == limit) F.pure("early") else if (way == 2 && k == limit) F.fail(new Exception("consumer"))
        else F.flatMap(cursor.pull()) { case Some(v) => F.delayAsync { got.add(v); go(k + 1) }; case None => F.pure("end") }
        def step(v: Int): F[Unit] = if (random.nextBoolean()) F.delay { got.add(v); () } else async { got.add(v); () }
        if (way >= 4) F.map(cursor.foreach(v => leaf.fold(step(v))(_.used(step(v)))))(_ => "end") else go(0) }
      val (result, interrupt) = host.launch(trial.root(scope.set)(s => if (linked) s.use(plan)(consume) else F.flatMap(s.open(plan))(consume)))
      val wait = random.nextInt(300).toLong; var gone = Future.successful(()); val sent = Promise[Unit]()
      if (way == 3) { threads.schedule((() => { val s = scope.get; if (s != null) F.runAsync(s.requestStop())(_ => ()) }): Runnable, wait, TimeUnit.MICROSECONDS); () }
      if (way == 5) interrupt.foreach { cancel => gone = sent.future; threads.schedule((() => { cancel().onComplete { _ => // cancel has returned: is everything closed?
        if (ledger.opened.get != ledger.closed.get) early += 1; cut += 1; sent.success(()) }(using ExecutionContext.parasitic) }): Runnable, wait, TimeUnit.MICROSECONDS); () }
      await(gone); val ending = if (way == 5 && interrupt.isDefined && !result.isCompleted) { Option(scope.get).foreach(s => await(s.over)); "interrupted" } else await(result).fold(e => if (e.isInstanceOf[Native.Stopped]) "stopped" else s"failed: ${String.valueOf(e.getMessage).linesIterator.next()}", identity)
      Option(scope.get).foreach(s => if (await(s.over).isFailure) ledger.bad("the scope never ended"))
      val values = got.toArray(Array.empty[Integer]).toVector.map(_.intValue); ends(if (way == 5) "interrupted" else ending) += 1; handles += ledger.opened.get
      def bad(text: String) = throw new AssertionError(s"$text, seed ${seed + n - 1}, way $way, limit $limit, linked $linked, $ending\nexpected $expected\ngot $values")
      if (ledger.wrong.get != null) bad(ledger.wrong.get); if (ledger.opened.get != ledger.closed.get) bad(s"${ledger.opened.get} opened, ${ledger.closed.get} closed when the run was over")
      if (!expected.startsWith(values)) bad("wrong values"); if (ending == "end" && values != expected) bad("values are missing"); if (!failing && way != 3 && way != 5 && ending.startsWith("failed") && ending != "failed: consumer") bad("unexpected failure")
    }
    s"$n random programs with $handles handles are right, $cut of them interrupted from outside. Something was still open when the interruption returned: $early times. Read and close of a source met: ${duringRead.get} times. Ends: ${ends.toList.sortBy(-_._2).map((k, v) => s"$v $k").mkString(", ")}"
  }

  /** An evalMap effect that takes 300 ms, and a caller that is interrupted after 50 ms. */
  def running(): String = host.launch(F.unit)._2.fold("no interruption on this backend") { _ =>
    val closed = new AtomicBoolean; val started = Promise[Unit](); val state = new AtomicReference("still running"); val scope = new AtomicReference[Run]
    val file = Stream.resource[F, Int](o => o.acquire(F.pure(new Input[F, Int] { def read() = F.pure(Some(1)); def interrupt() = F.unit; def close() = F.delay(closed.set(true)) }))(_.close()))
    val effect = (n: Int) => F.guarantee(F.flatMap(F.delay { started.trySuccess(()); () })(_ => F.promise[Int](cb => later(300) { state.set("ended by itself"); cb(Right(n)) })))(F.delay { state.compareAndSet("still running", "interrupted"); () })
    val (result, cancel) = host.launch(trial.root(scope.set)(_.use(file.evalMap(effect))(_.pull()))); await(started.future); Thread.sleep(50); val t = System.nanoTime(); await(cancel.get()); val took = (System.nanoTime() - t) / 1000000
    val then0 = s"the effect ${state.get}, the source closed ${closed.get}"; await(scope.get.over); s"interrupted while an evalMap effect runs: the interruption returned after $took ms, $then0. In the end the effect ${state.get}" }

  /** A source written in the obvious way: its read takes 100 ms and cannot be interrupted, interrupt does nothing, close closes. */
  def slowRead(): String = { val reading = new AtomicBoolean; val during = Promise[Boolean](); val started = Promise[Unit](); val scope = new AtomicReference[Run]
    val rows = Stream.resource[F, Int](o => o.acquire(F.pure(new Input[F, Int] {
      def read() = F.uncancelable(F.promise[Option[Int]] { cb => reading.set(true); started.trySuccess(()); later(100) { reading.set(false); cb(Right(Some(1))) } }); def interrupt() = F.unit; def close() = F.delay { during.trySuccess(reading.get); () } }))(_.close()))
    host.launch(trial.root(scope.set)(_.use(rows)(_.pull()))); await(started.future); Thread.sleep(10); F.runAsync(scope.get.requestStop())(_ => ()); s"a source written in the obvious way, stopped during a read: closed while it reads ${await(during.future).get}" }

  def main(seconds: Int, extra: (Native.Trial[F]) => List[String]): Unit = {
    def say(text: => String): Unit = println(s"$label | ${Try(text).fold(e => s"FAILED ${e.toString.take(700)}", identity)}")
    say(running()); say(slowRead()); Try(extra(trial)).fold(e => say(throw e), _.foreach(line => say(line))); say(programs(seconds)); sys.exit(0) }
}
