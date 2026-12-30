package spoonbill.effect.proposal

import java.util.concurrent.{ConcurrentLinkedQueue, Executors, ScheduledExecutorService, TimeUnit}
import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger, AtomicReference}
import scala.collection.mutable
import scala.concurrent.{Await, ExecutionContext, Future, Promise}
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*
import scala.util.{Failure, Random, Success, Try}

/** Random plans, sources, failures, consumers, stops and interruptions, against a list as the oracle. */
final class Programs[F[_]](host: Host[F], rules: Rules, trial: Trial, runtime: StreamRuntime[F]) {
  private val F = host.effect; private val engine = trial.engine(runtime); private type Plan = Stream[F, Int]
  private val threads: ScheduledExecutorService = Executors.newScheduledThreadPool(6, r => { val t = new Thread(r); t.setDaemon(true); t })
  private val pool = ExecutionContext.fromExecutor(threads)
  private def await[A](f: Future[A], ms: Int = 5000): Try[A] = Try(Await.result(f, ms.millis))
  private def async[A](value: => A): F[A] = F.promise(cb => pool.execute(() => cb(Try(value).toEither)))
  private def soon(us: Long)(f: => Unit): Unit = { threads.schedule((() => f): Runnable, us, TimeUnit.MICROSECONDS); () }
  final class Broken(what: String) extends Exception(what) { override def fillInStackTrace(): Throwable = this }

  final class Ledger(random: Random, val failing: Boolean) {
    val opened = new AtomicInteger; val closed = new AtomicInteger; val wrong = new AtomicReference[String](null); val thrown = new ConcurrentLinkedQueue[Throwable]; val underStep = new AtomicInteger
    def bad(t: String): Unit = { wrong.compareAndSet(null, t); () }
    def chance(n: Int): Boolean = failing && random.nextInt(n) == 0
    def fail(what: String): Nothing = { val e = new Broken(what); thrown.add(e); throw e }
    def answer[A](value: => A): F[A] = random.nextInt(3) match { case 0 => F.delay(value); case _ => async(value) } }

  /** Something that is opened and closed. `inside` are the things that need it. */
  final class Thing(ledger: Ledger, label: String, session: Boolean) {
    private val failClose = ledger.chance(12); private val failSignal = ledger.chance(12); private val signals = new AtomicInteger
    @volatile var state = 0; var inside = List.empty[Thing]; val users = new AtomicInteger; val reading = new AtomicBoolean
    def open(): Unit = { if (state != 0) ledger.bad("opened twice"); state = 1; ledger.opened.incrementAndGet(); () }
    def interrupt(): F[Unit] = ledger.answer { if (signals.incrementAndGet() > 1) ledger.bad("interrupted twice"); if (state == 2) ledger.bad("interrupted after the close"); if (failSignal) ledger.fail(s"interrupt $label") }
    def close(): F[Unit] = F.delayAsync { if (reading.get) ledger.bad(s"$label closed during a read"); if (users.get > 0) { if (rules.inner) ledger.bad(s"$label closed under a step") else ledger.underStep.incrementAndGet() }
      if (inside.exists(_.state == 1)) ledger.bad("a session closed before its rows"); if (state == 2) ledger.bad("closed twice"); state = 2; ledger.closed.incrementAndGet(); ledger.answer(if (failClose) ledger.fail(s"close $label")) }
    def used[A](f: => F[A]): F[A] = F.guarantee(F.delayAsync { users.incrementAndGet(); if (state == 2 && rules.inner) ledger.bad(s"$label used after its close"); f })(F.delay { users.decrementAndGet(); () }) }

  private def source(items: Vector[Int], random: Random, ledger: Ledger, things: mutable.ListBuffer[Thing]): (Resource[F, Input[F, Int]], () => Option[Thing]) = {
    val breakAt = if (ledger.chance(5)) random.nextInt(items.size + 1) else -1; val how = random.nextInt(4); val noOpen = ledger.chance(12); val failsLater = ledger.chance(14); val last = new AtomicReference[Thing](null)
    def handle(): F[Input[F, Int]] = F.uncancelable(ledger.answer { if (noOpen) ledger.fail("open"); val t = new Thing(ledger, "a source", false); t.open(); things.synchronized(things += t); last.set(t); val at = new AtomicInteger
      new Input[F, Int] {
        def read() = F.uncancelable(F.delayAsync { if (t.state == 2) ledger.bad("read after the close"); if (!t.reading.compareAndSet(false, true)) ledger.bad("two reads at once")
          ledger.answer { val k = at.getAndIncrement(); t.reading.set(false); if (k == breakAt) ledger.fail("read"); if (k > items.size) ledger.bad("read after the end"); items.lift(k) } })
        def interrupt() = t.interrupt(); def close() = t.close() } })
    val open = (o: Opening[F, Input[F, Int]]) => how match {
      case 0 => val gate = Promise[Unit](); F.flatMap(o.onStop(F.delay { gate.trySuccess(()); () }))(_ => F.flatMap(F.delay(soon(random.nextInt(60).toLong)(gate.trySuccess(()))))(_ => F.flatMap(F.promise[Unit](cb => gate.future.onComplete(t => cb(t.toEither))(using ExecutionContext.parasitic)))(_ => o.acquire(handle())(_.close()))))
      case _ => if (failsLater) F.flatMap(o.acquire(handle())(_.close()))(_ => F.delay(ledger.fail("after the handoff"))) else o.acquire(handle())(_.close()) };
    (Resource(open, _.interrupt(), _.close()), () => Option(last.get)) }

  /** A plan, its values, and what the latest value still uses. */
  private def program(depth: Int, random: Random, ledger: Ledger, things: mutable.ListBuffer[Thing]): (Plan, Vector[Int], () => List[Thing]) = {
    if (depth == 0) { val xs = Vector.fill(random.nextInt(4))(random.nextInt(100)); if (random.nextInt(4) == 0) (Stream.Values(xs), xs, () => Nil) else { val (r, last) = source(xs, random, ledger, things); (Stream.Source(r), xs, () => last().toList) } }
    else random.nextInt(9) match {
      case 0 => val (a, xs, _) = program(depth - 1, random, ledger, things); val (b, ys, _) = program(depth - 1, random, ledger, things); (a ++ b, xs ++ ys, () => Nil)
      case 1 => val (a, xs, l) = program(depth - 1, random, ledger, things); (a.map { n => if (l().exists(_.state == 2) && rules.inner) ledger.bad("map after the close"); n + 1 }, xs.map(_ + 1), l)
      case 2 | 3 => val (a, xs, l) = program(depth - 1, random, ledger, things); val broken = ledger.chance(8);
        (a.evalMap(n => l().foldRight(ledger.answer(if (broken) ledger.fail("effect") else n * 2))((t, f) => t.used(f))), xs.map(_ * 2), l)
      case 4 => val inner = mutable.ListBuffer.empty[Thing]; val (a, xs, l) = program(depth - 1, random, ledger, inner); val noOpen = ledger.chance(12)
        val session = Resource[F, Thing](o => o.acquire(F.uncancelable(ledger.answer { if (noOpen) ledger.fail("session"); val t = new Thing(ledger, "a session", true); t.open(); things.synchronized(things += t); t }))(_.close()), _.interrupt(), t => { t.inside = inner.synchronized(inner.toList); t.close() });
        (Stream.using(session) { t => if (t.state != 1) ledger.bad("a plan for a closed session"); a }, xs, l)
      case 5 => val (a, xs, l) = program(depth - 1, random, ledger, things); val ys = Vector.fill(random.nextInt(3))(random.nextInt(9)); val broken = ledger.chance(8);
        (a.evalMapScoped { (scope, n) => val (r, _) = source(ys, random, ledger, things); l().foldRight(scope.use(Stream.Source(r))(_.fold(n)((x, y) => if (broken) ledger.fail("scoped effect") else x + y)))((t, f) => t.used(f)) }, xs.map(_ + ys.sum), l)
      case _ => val width = 1 + random.nextInt(3); val children = Vector.fill(random.nextInt(5))(program(depth - 1, random, ledger, things)); val xs = children.indices.toVector
        val outer: Plan = if (random.nextBoolean()) Stream.Values(xs) else Stream.Source(source(xs, random, ledger, things)._1);
        (outer.interleaveMap(Width.from(width).get)(k => children(k)._1), rotate(width, children.map(_._2)), () => Nil) } }
  private def rotate(width: Int, children: Vector[Vector[Int]]): Vector[Int] = {
    val slots = Array.fill[Option[Vector[Int]]](width)(None); var rest = children; var over = false; var turn = 0; val out = Vector.newBuilder[Int]
    while (!(over && slots.forall(_.isEmpty))) { val slot = turn % width; turn += 1; var fill = slots(slot).isEmpty
      if (!fill) slots(slot).get match { case head +: more => out += head; slots(slot) = Some(more); case _ => slots(slot) = None; fill = true }
      if (fill && !over) rest match { case child +: more => rest = more; child match { case head +: tail => out += head; slots(slot) = Some(tail); case _ => () }; case _ => over = true } }
    out.result() }

  private var shown = 0
  private def text(p: Stream[F, ?]): String = p match { case Stream.Values(v) => s"values${v.size}"; case _: Stream.Source[F, ?] => "source"; case t: Stream.Transform[F, ?, ?] => s"map(${text(t.input)})"; case e: Stream.Evaluate[F, ?, ?] => s"evalMap(${text(e.input)})"; case e: Stream.EvaluateScoped[F, ?, ?] => s"evalMapScoped(${text(e.input)})"
    case a: Stream.Append[F, ?] => s"${text(a.first)}++.."; case m: Stream.Interleave[F, ?, ?] => s"interleave${m.width.value}(${text(m.input)})"; case _: Stream.Using[F, ?, ?] => "using(..)"; case _ => "?" }
  def main(seconds: Int): Unit = {
    val seed = System.nanoTime(); val end = System.nanoTime() + seconds * 1000000000L; var n = 0; var handles = 0L; var early = 0; var cut = 0; var under = 0L; var never = mutable.Map.empty[String, Int].withDefaultValue(0); var twice = mutable.Map.empty[String, Int].withDefaultValue(0); var ignored = 0; var failures = 0
    val ends = mutable.Map.empty[String, Int].withDefaultValue(0)
    try while (System.nanoTime() < end) {
      val random = new Random(seed + n); n += 1; val ledger = new Ledger(random, random.nextInt(3) == 0); val things = mutable.ListBuffer.empty[Thing]; trial.reports.clear(); if (trial.trace != null) trial.trace.clear()
      val (plan0, expected0, last0) = program(1 + random.nextInt(4), random, ledger, things); val offered = random.nextInt(5) == 0; val head = Vector.fill(random.nextInt(3))(random.nextInt(100)); val (first, _) = source(head, random, ledger, things)
      val expected = if (offered) head ++ expected0 else expected0; val last = if (offered) () => Nil else last0; var limit = random.nextInt(expected.size + 2)
      val got = new ConcurrentLinkedQueue[Int]; val way = random.nextInt(8); val linked = random.nextBoolean(); val watch = new AtomicReference[Watch]; val handled = new AtomicReference[Throwable](null)
      def boom(): F[String] = F.delay(ledger.fail("consumer"))
      def catching(f: F[String]): F[String] = F.recover(f) { case e: Broken => handled.set(e); "handled" }
      def consume(cursor: Cursor[F, Int]): F[String] = { def go(k: Int): F[String] = if (way == 1 && k == limit) F.pure("early") else if (way == 2 && k == limit) boom() else F.flatMap(cursor.pull()) { case Some(v) => F.delayAsync { got.add(v); go(k + 1) }; case None => F.pure("end") }
        def step(v: Int): F[Unit] = last().foldRight(ledger.answer { got.add(v); if (way == 6 && got.size > limit) ledger.fail("step") })((t, f) => t.used(f))
        way match { case 4 | 5 => F.map(cursor.foreach(step))(_ => "end"); case 6 => catching(F.map(cursor.foreach(step))(_ => "end")); case 7 => catching(go(0)); case _ => go(0) } }
      def run(scope: Scope[F], plan: Plan): F[String] = if (linked) scope.use(plan)(consume) else F.flatMap(scope.open(plan))(consume)
      val (result, interrupt) = host.launch(engine.root[String](watch.set)(page => if (offered) F.flatMap(page.offer(first))(o => run(page, o.stream ++ plan0)) else run(page, plan0)))
      val wait = random.nextInt(300).toLong; var gone = Future.successful(()); val sent = Promise[Unit]()
      if (way == 3) soon(wait) { val w = watch.get; if (w != null) w.stop() }
      if (way == 5) interrupt.foreach { cancel => gone = sent.future; soon(wait) { cancel().onComplete { _ => if (ledger.opened.get != ledger.closed.get) early += 1; cut += 1; sent.success(()) }(using ExecutionContext.parasitic) } }
      await(gone); val over = Promise[Unit](); Option(watch.get).fold[Unit](over.success(()))(_.whenOver(() => { over.trySuccess(()); () })); val done = await(over.future)
      val ending = if (way == 5 && interrupt.isDefined && !result.isCompleted) "interrupted" else await(result).fold(e => if (e.isInstanceOf[StreamCanceled]) "stopped" else s"failed: ${String.valueOf(e.getMessage).linesIterator.next()}", identity)
      def bad(text: String) = { if (trial.trace != null) trial.trace.asScala.foreach(t => println("TRACE " + t.replaceAll("spoonbill.effect.proposal.ScopeMachine\\$", ""))); throw new AssertionError(s"$text, seed ${seed + n - 1}, way $way, limit $limit, linked $linked, offered $offered, $ending\nexpected $expected\ngot ${got.asScala.toVector}\n${Option(watch.get).map(_.summary)}") }
      if (done.isFailure) bad("the scope never ended"); if (ending.startsWith("failed: Future timed out")) bad("the caller got no answer"); val values = got.asScala.toVector; ends(if (way == 5 && interrupt.isDefined) "interrupted" else ending) += 1; handles += ledger.opened.get; under += ledger.underStep.get
      if (ledger.wrong.get != null) bad(ledger.wrong.get); if (ledger.opened.get != ledger.closed.get) bad(s"${ledger.opened.get} opened, ${ledger.closed.get} closed when the run was over")
      if (!expected.startsWith(values)) bad("wrong values"); if (ending == "end" && values != expected) bad("values are missing")
      if (!ledger.failing && way != 3 && way != 5 && way != 2 && way != 6 && ending.startsWith("failed")) bad("unexpected failure"); if (handled.get != null && result.value.exists(_.failed.toOption.exists(_ eq handled.get))) { ignored += 1; if (rules.plans) bad("the handled failure came back") }
      // each failure is told once: as the result, to the one who handles it, as the cleanup error of the page, or in a report
      if (way != 5) { val outcome = result.value.flatMap(_.failed.toOption); val told = trial.reports.asScala.toList
        ledger.thrown.asScala.foreach { e => failures += 1; val direct = outcome.exists(_ eq e) || (handled.get eq e); val times = told.count(_ eq e) + (if (direct) 1 else 0); if ((times > 1 || times == 0 && !Option(watch.get).flatMap(_.over).exists(_.cleanupError.nonEmpty)) && sys.env.contains("SHOW") && shown < 6) { shown += 1; println(s"SHOW told $times: ${e.getMessage}, seed ${seed + n - 1} way $way limit $limit linked $linked offered $offered ending $ending outcome ${Option(watch.get).flatMap(_.over).map(o => (o.exit.getClass.getSimpleName, o.cleanupError.nonEmpty))} all thrown ${ledger.thrown.asScala.map(_.getMessage).mkString(";")} reports ${told.map(_.getMessage).mkString(";")} values ${got.asScala.toVector} of $expected plan ${text(plan0)}"); if (trial.trace != null) trial.trace.asScala.foreach(t => println("TRACE " + t.replaceAll("spoonbill.effect.proposal.ScopeMachine\\$", ""))) }; if (times > 1) twice(e.getMessage) += 1; if (times == 0 && !Option(watch.get).flatMap(_.over).exists(_.cleanupError.nonEmpty)) never(e.getMessage) += 1 }
        val strange = told.filterNot(_.isInstanceOf[Broken]); strange.foreach(e => twice(s"reported although nothing failed: $e") += 1) }
    } catch { case e: AssertionError => println(s"${host.name} | ${rules.name} | random programs: FAILED after $n: ${e.getMessage.take(1500)}"); return }
    def list(m: mutable.Map[String, Int]) = if (m.isEmpty) "none" else m.toList.sortBy(-_._2).map((k, v) => s"$v $k").mkString(", ")
    println(s"${host.name} | ${rules.name} | random programs: $n with $handles handles are right, $cut interrupted. Open when the interruption returned $early. Closed under a step $under. Of $failures failures told twice: ${list(twice)}; never: ${list(never)}; came back although handled: $ignored. Ends: ${list(ends)}") }
}
