package spoonbill.effect.proposal

import java.nio.file.{Files as Disk, Path}
import java.util.concurrent.{Executors, ScheduledExecutorService, TimeUnit}
import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger, AtomicReference}
import scala.concurrent.{Await, ExecutionContext, Future, Promise}
import scala.concurrent.duration.*
import scala.util.{Failure, Random, Success, Try}
import spoonbill.effect.Effect
import Trial.*

/** What the proposal requires, then what I doubted, then random programs. */
object Check {
  private val threads: ScheduledExecutorService = Executors.newScheduledThreadPool(6, r => { val t = new Thread(r); t.setDaemon(true); t })
  private val pool = ExecutionContext.fromExecutor(threads)
  private given ExecutionContext = ExecutionContext.parasitic
  private given Effect[Future] = Effect.futureEffect
  private type Plan[A] = Stream[Future, A]
  private def await[A](f: Future[A], ms: Int = 5000): Try[A] = Try(Await.result(f, ms.millis))
  private def later(ms: Long): Future[Unit] = { val p = Promise[Unit](); threads.schedule((() => p.success(())): Runnable, ms, TimeUnit.MILLISECONDS); p.future }
  private def until(test: => Boolean): Unit = { val end = System.nanoTime() + 5000000000L; while (!test && System.nanoTime() < end) Thread.sleep(1) }
  private def openFiles(): Int = { java.lang.management.ManagementFactory.getOperatingSystemMXBean.asInstanceOf[com.sun.management.UnixOperatingSystemMXBean].getOpenFileDescriptorCount.toInt }
  private def name[A](r: Try[A]): String = r.fold(e => e match { case _: java.util.concurrent.TimeoutException => "NOTHING, it waits for ever"; case e => s"${e.getClass.getSimpleName}" }, _.toString)
  private val files = new Files[Future]
  private def temp(n: Int, lines: Int = 2): Vector[Path] = Vector.fill(n) { val p = Disk.createTempFile("trial", ".txt"); Disk.writeString(p, (1 to lines).map(k => s"line $k\n").mkString); p }
  private def values[A](as: A*): Plan[A] = Stream.Values(as.toVector)
  private def two = Width.from(2).get
  private def input[A](next: () => Future[Option[A]], end: () => Future[Unit] = () => Future.unit, stop: () => Future[Unit] = () => Future.unit): Input[Future, A] =
    new Input[Future, A] { def read() = next(); def interrupt() = stop(); def close() = end() }
  private def source[A](fresh: => Input[Future, A]): Plan[A] = Stream.resource[Future, A](o => o.acquire(Future.successful(fresh))(_.close()))
  private def iterator[A](as: Iterator[A], end: () => Future[Unit] = () => Future.unit): Input[Future, A] = input(() => Future.successful(as.nextOption()), end)

  final class Env {
    val runtime = new Runtime(pool)
    def use[A, R](plan: Plan[A])(f: Cursor[Future, A] => Future[R]): Future[R] = runtime.scoped(_.use(plan)(f))

    // ---- required by the proposal
    def merges(): String = { val paths = temp(500); val before = openFiles()
      val got = paths.map(p => await(use(values(p).flatMap(files.lines))(_.pull())).get.get); val after = openFiles(); paths.foreach(Disk.delete)
      s"500 merges, one line of each: ${got.count(_ == "line 1")} lines, ${after - before} files stay open" }
    def page(): String = { val paths = temp(500); val before = openFiles(); var peak = 0
      await(runtime.scoped { page => paths.foldLeft(Future.unit)((f, p) => f.flatMap(_ => page.use(files.lines(p))(_.pull()).map { _ => peak = peak.max(openFiles()) })) }, 20000).get; paths.foreach(Disk.delete)
      s"one page scope, page.use for one line of each of 500 files: at most ${peak - before} files open at a time" }
    def failing(): String = { val paths = temp(200); val boom = new Exception("boom")
      def count(run: Path => Future[Any]) = { val before = openFiles(); val failed = paths.count(p => await(run(p)) == Failure(boom)); s"$failed failed, ${openFiles() - before} open" }
      val noSink = Resource[Future, String => Future[Unit]](_ => Future.failed(boom), _ => Future.unit, _ => Future.unit)
      val all = List("foreach" -> count(p => use(files.lines(p))(_.foreach(_ => Future.failed(boom)))), "foreach throws" -> count(p => use(files.lines(p))(_.foreach(_ => throw boom))), "fold" -> count(p => use(files.lines(p))(_.fold(0)((_, _) => throw boom))),
        "evalMap" -> count(p => use(files.lines(p).evalMap[Int](_ => Future.failed(boom)))(_.pull())), "no sink" -> count(p => runtime.scoped(s => s.open(files.lines(p)).flatMap(in => s.useResource(noSink)(w => in.foreach(w))))))
      paths.foreach(Disk.delete); s"200 files each: ${all.map((n, t) => s"$n $t").mkString("; ")}" }
    def queue(outer: Boolean): String = { val box = new Mailbox[Int]; val gate = Promise[Unit]()
      if (outer) box.offer(1)
      val plan: Plan[Int] = if (outer) box.stream.interleaveMap(two)(n => source(input(() => Future.successful(Some(n)), () => gate.future))) else values(1).flatMap(_ => box.stream)
      val (scope, run) = runtime.start(_.use(plan)(c => c.pull().flatMap(_ => c.pull()))); until(box.waiting); scope.requestStop(); val offered = box.offer(42); gate.success(())
      val ended = name(await(run)); s"stopped while it waits for ${if (outer) "the outer queue" else "a queue child"}: reader $ended, then 42: $offered, the next reader gets ${name(await(use(box.stream)(_.pull())))}" }
    def late(): String = { val gate = Promise[Input[Future, Int]](); val asked = Promise[Unit](); val reads = new AtomicInteger; val closes = new AtomicInteger
      val plan = values(1).flatMap(_ => Stream.resource[Future, Int](o => o.acquire { asked.trySuccess(()); gate.future }(_.close())))
      val (scope, run) = runtime.start(_.use(plan)(_.pull())); await(asked.future); scope.requestStop(); Thread.sleep(20); val early = run.isCompleted
      gate.success(input(() => { reads.incrementAndGet(); Future.successful(Some(7)) }, () => { closes.incrementAndGet(); Future.unit })); val end = name(await(run))
      s"stopped before the child arrives: over before that $early, then $end, the child was read ${reads.get} times and closed ${closes.get} times" }
    def effect(inside: Boolean): String = { val closed = new AtomicBoolean; val gate = Promise[Unit](); val started = Promise[Unit](); val seen = Promise[Boolean]()
      val file = source(iterator(Iterator(1, 2, 3), () => { closed.set(true); Future.unit }))
      val plan = file.evalMap(n => if (inside) { started.trySuccess(()); Await.result(gate.future, 5.seconds); seen.trySuccess(closed.get); Future.successful(n) } else { started.trySuccess(()); gate.future.map { _ => seen.trySuccess(closed.get); n } })
      val both = Promise[(Trial.Run, Future[Option[Int]])](); Future(both.success(runtime.start { s => both.trySuccess((s.asInstanceOf[Trial.Run], null)); s.use(plan)(_.pull()) }))(pool)
      await(started.future); val scope = await(both.future).get._1; scope.requestStop(); Thread.sleep(30); val early = scope.released.isCompleted; gate.success(()); val under = await(seen.future).get; await(scope.released)
      s"stopped ${if (inside) "while the evalMap function builds its Future" else "while an evalMap effect runs"}: scope over before it $early, source closed under it $under, closed afterwards ${closed.get}" }
    def nested(): String = { val reads = new AtomicInteger; val endless = source(input(() => { reads.incrementAndGet(); later(1).map(_ => Some(1)) }))
      val (scope, run) = runtime.start { s => s.use(values(1))(_.pull().flatMap(_ => s.use(endless)(_.fold(0)(_ + _)))) }; until(reads.get > 5); scope.requestStop(); await(scope.released); val at = reads.get; Thread.sleep(200)
      s"a linked run inside, the page stops: ${reads.get - at} more reads after the end" }
    def joins(n: Int): String = { val one = values(1); val t = System.nanoTime()
      val left = (1 until n).foldLeft(one)((a, _) => a ++ one); def right(k: Int): Plan[Int] = if (k == 1) one else one ++ right(k - 1)
      s"$n inputs joined with ++: from the left ${name(await(use(left)(_.fold(0)(_ + _)), 60000))}, from the right ${name(await(use(right(n))(_.fold(0)(_ + _)), 60000))}, ${(System.nanoTime() - t) / 1000000} ms" }

    /** The proposal's own example: an upload that can be claimed once, copied to a sink. */
    def offers(): String = { val closed = new AtomicInteger; val written = new AtomicInteger; val sinks = new AtomicInteger; val gone = new AtomicInteger
      def offer() = new Offer[Int](iterator(Iterator(1, 2, 3), () => { closed.incrementAndGet(); Future.unit }))
      val sink = Resource[Future, Int => Future[Unit]](_.acquire { sinks.incrementAndGet(); Future.successful((n: Int) => { written.addAndGet(n); Future.unit }) }(_ => Future.unit), _ => Future.unit, _ => { gone.incrementAndGet(); Future.unit })
      val one = offer(); val first = name(await(runtime.scoped(s => Example.copy(s, one, sink)))); val state = s"copied 1+2+3 = ${written.get}, input closed ${closed.get}, sink closed ${gone.get}"
      val again = name(await(runtime.scoped(s => Example.copy(s, one, sink)))); val unused = offer(); await(unused.withdraw()); val left = closed.get - 1; val refused = name(await(use(unused.stream)(_.pull())))
      val kept = offer(); val wait = Promise[Unit](); val (stopped, run) = runtime.start(_ => wait.future); stopped.requestStop(); val late = name(await(stopped.open(kept.stream))); wait.success(()); val still = name(await(use(kept.stream)(_.pull())))
      s"an offer: $first $state. A second copy: $again, sinks opened ${sinks.get}. An unused offer that is withdrawn: closed $left, then $refused. A stopped scope asks for it: $late, the next one gets $still" }
    def readers(): String = { val box = new Mailbox[Int]; val (scope, run) = runtime.start(_.use(box.stream)(_.pull())); until(box.waiting); val second = name(await(use(box.stream)(_.pull()))); box.offer(7); s"a queue with a waiting reader: the second reader gets $second, the first gets ${name(await(run))}" }
    def connect(): String = { val connecting = Promise[Input[Future, Int]](); val asked = Promise[Unit]()
      val plan = Stream.resource[Future, Int](o => o.onStop { connecting.tryFailure(new Exception("aborted")); Future.unit }.flatMap(_ => o.acquire { asked.trySuccess(()); connecting.future }(_.close())))
      val (scope, run) = runtime.start(_.use(plan)(_.pull())); await(asked.future); scope.requestStop(); s"stopped while a source connects, which has a stop signal: ${name(await(run, 1000))}, the scope is over ${scope.released.isCompleted}" }

    // ---- what I doubted
    def missing(): String = { val a = temp(1).head; val gone = Path.of("missing.txt"); val got = new java.util.concurrent.ConcurrentLinkedQueue[String]
      val page = await(runtime.scoped { page => def first(p: Path) = page.use(files.lines(p))(_.pull()).map(_.get).recover { case e => s"(${e.getClass.getSimpleName}, handled)" }.map { x => got.add(x); () }
        first(a).flatMap(_ => first(gone)).flatMap(_ => first(a)).map(_ => "fine") }); Disk.delete(a)
      s"a page reads three files, the second is missing and the caller handles that: ${got.toArray.mkString(", ")}. The page's scope ends with ${name(page)}" }
    def stopChild(): String = { val entered = Promise[Scope[Future]]()
      val (page, run) = runtime.start { page => page.scoped { child => entered.success(child); child.open(new Mailbox[Int].stream).flatMap(_.pull()) }.map(_ => "x").recover { case e => s"(${e.getClass.getSimpleName}, handled)" }.flatMap(first => page.use(values("next"))(_.pull()).map(second => (first, second.get))) }
      await(entered.future); Thread.sleep(20); entered.future.value.get.get.requestStop()
      s"one of the page's children is asked to stop, the caller handles that and goes on: ${name(await(run))}" }
    def siblings(): String = { val boom = new Exception("disk error"); val slow = source { var k = 0; input(() => later(20).map { _ => k += 1; Option.when(k <= 5)(k) }) }; val good = Promise[Int](); val bad = Promise[Int]()
      val (page, run) = runtime.start { page => good.completeWith(page.use(slow)(_.fold(0)(_ + _))); bad.completeWith(page.use(source(input[Int](() => later(30).flatMap(_ => Future.failed(boom)))))(_.fold(0)(_ + _)))
        good.future.transform(_ => Success(())).flatMap(_ => bad.future.transform(_ => Success("fine"))) }
      val ended = name(await(run)); s"two transfers linked to one page, one breaks: the good one ends with ${name(await(good.future))}, the broken one with ${name(await(bad.future))}, the page's scope with $ended" }
    def reports(): String = { val boom = new Exception("disk error"); val broken = source(input[Int](() => Future.failed(boom)))
      val (scope, run) = runtime.start(_.open(broken).flatMap(_.pull())); val flat = name(await(run)); val (s2, r2) = runtime.start(_.use(broken)(_.pull())); await(r2)
      s"a read fails and the caller gets the $flat: reported once more ${scope.reports.count(_ eq boom)} time(s) in one scope, ${s2.reports.count(_ eq boom)} with a child in between" }
    def lookAhead(): String = { def run(lines: String*) = name(await(use(source(iterator(lines.iterator)))(c => c.foreach(line => if (line.endsWith("\\")) c.pull().map(_ => ()) else Future.unit)), 1000))
      s"a foreach step reads one more line when a line ends with a backslash: with a next line ${run("a\\", "b", "c")}, at the end of the file ${run("a", "b\\")}" }
    /** A source written in the obvious way: the read blocks for 100 ms, interrupt can do nothing, close closes. */
    def slowRead(): String = { val reading = new AtomicBoolean; val during = Promise[Boolean](); val started = Promise[Unit]()
      val rows = Stream.resource[Future, Int](_.acquire(Future.successful(new Input[Future, Int] { def read() = Future { reading.set(true); started.trySuccess(()); Thread.sleep(100); reading.set(false); Option(1) }(pool); def interrupt() = Future.unit; def close() = { during.trySuccess(reading.get); Future.unit } }))(_.close()))
      val (scope, run) = runtime.start(_.use(rows)(_.pull())); await(started.future); Thread.sleep(10); scope.requestStop(); s"a source written in the obvious way, stopped during a read that blocks: closed while it reads ${await(during.future).get}" }
    /** A plan that brings its own session, as a download has to. */
    def session(): String = { val log = new java.util.concurrent.ConcurrentLinkedQueue[String]; val gate = Promise[Unit](); val inRow = Promise[Unit]()
      val open = Resource[Future, String](_.acquire(Future.successful("db"))(_ => Future.unit), _ => Future.unit, _ => { log.add("session closed"); Future.unit })
      def rows(db: String) = source(iterator(Iterator(1, 2), () => { log.add("rows closed"); Future.unit }))
      Model.using[Future, String, Int](open)(db => rows(db).evalMap { n => if (n == 1) inRow.trySuccess(()); gate.future.map { _ => log.add(s"row $n used $db"); n } } ++ rows(db)).fold("a plan cannot bring a session of its own, there is no way to write it") { plan =>
        val (scope, run) = runtime.start(_.use(plan)(_.pull())); await(inRow.future); scope.requestStop(); Thread.sleep(20); gate.success(()); await(run); val stopped = log.toArray.mkString(", "); log.clear()
        await(use(plan)(_.foreach(_ => Future.unit))); s"using(session)(rows), stopped inside a row: $stopped. Read to the end: ${log.toArray.mkString(", ")}" } }
    /** An effect of a plan has no scope at hand, so a stream that it runs is a root of its own. */
    def unlinked(): String = { val reads = new AtomicInteger; val endless = source(input(() => { reads.incrementAndGet(); later(1).map(_ => Some(1)) }))
      val (scope, run) = runtime.start(_.use(values(1).evalMap(_ => use(endless)(_.fold(0)(_ + _))))(_.pull())); until(reads.get > 5); scope.requestStop(); Thread.sleep(50); val at = reads.get; Thread.sleep(200)
      s"an evalMap effect runs a stream of its own, the page stops: ${if (reads.get - at > 50) "the inner stream reads on" else "the inner stream stops"}, the page's scope is over ${scope.released.isCompleted}" }
    /** A reader from another library: it pulls when it likes and cancels when it likes. `scoped` needs a consumer, so one has to wait inside. */
    final class Bridge[A](plan: Plan[A], wake: Boolean) { private val left = Promise[Unit](); private val ready = Promise[(Scope[Future], Cursor[Future, A])]()
      private val waiting = Resource[Future, Unit](_.acquire(Future.unit)(_ => Future.unit), _ => { if (wake) left.trySuccess(()); Future.unit }, _ => Future.unit)
      val over: Future[Unit] = runtime.scoped(s => s.open(plan).flatMap { c => ready.success((s, c)); s.useResource(waiting)(_ => left.future) }); over.failed.foreach(ready.tryFailure)
      def pull(): Future[Option[A]] = ready.future.flatMap(_._2.pull()).map { v => if (v.isEmpty) left.trySuccess(()); v }
      def cancel(): Future[Unit] = ready.future.flatMap(_._1.requestStop()) }
    def bridge(wake: Boolean): String = { def one(act: Bridge[Int] => Future[Any], fail: Boolean = false) = { val closed = new AtomicBoolean
        val b = new Bridge(source(input[Int]({ val it = Iterator(1, 2, 3); () => if (fail) Future.failed(new Exception("disk error")) else Future.successful(it.nextOption()) }, () => { closed.set(true); Future.unit })), wake); await(act(b), 500); await(b.over, 500); if (closed.get) "closed" else "OPEN" }
      s"a reader from another library, ${if (wake) "its waiting consumer is a Resource" else "its consumer just waits"}: read to the end ${one(b => b.pull().flatMap(_ => b.pull()).flatMap(_ => b.pull()).flatMap(_ => b.pull()))}, cancelled after one value ${one(b => b.pull().flatMap(_ => b.cancel()))}, cancelled before the first ${one(_.cancel())}, failed source ${one(_.pull(), true)}" }
    def order(): String = { val log = new java.util.concurrent.ConcurrentLinkedQueue[String]; val gate = Promise[Unit](); val inChild = Promise[Unit]()
      val session = source(iterator(Iterator("db"), () => { log.add("session closed"); Future.unit }))
      val plan = session.flatMap(db => source(iterator(Iterator(1, 2), () => { log.add("rows closed"); Future.unit })).evalMap { n => inChild.trySuccess(()); gate.future.map { _ => log.add(s"row $n still uses $db"); n } })
      val direct = new java.util.concurrent.ConcurrentLinkedQueue[String]
      val (scope, run) = runtime.start(_.use(plan)(_.pull())); await(inChild.future); scope.requestStop(); Thread.sleep(20); gate.success(()); await(run)
      s"session.flatMap(rows), stopped inside a row: ${log.toArray.mkString(", ")}" }
    def rowsThenSession(): String = { val log = new java.util.concurrent.ConcurrentLinkedQueue[String]; val box = new Mailbox[Int]; val slowClose = Promise[Unit]()
      val session = source(iterator(Iterator("db"), () => { log.add("session closed"); Future.unit }))
      val plan = session.flatMap(_ => source(input[Int](() => Future.never, () => slowClose.future.map(_ => { log.add("rows closed"); () }))))
      val (scope, run) = runtime.start(_.use(plan)(_.pull())); Thread.sleep(20); scope.requestStop(); Thread.sleep(20); slowClose.success(()); await(run)
      s"session.flatMap(rows), stopped while rows waits for its next value: ${log.toArray.mkString(", ")}" }
    def parked(hook: Boolean): String = { val closed = new AtomicBoolean; val file = source(iterator(Iterator(1, 2, 3), () => { closed.set(true); Future.unit })); val stalled = Promise[Unit]()
      val client = Resource[Future, Int => Future[Unit]](_.acquire(Future.successful((_: Int) => stalled.future))(_ => Future.unit), _ => { stalled.tryFailure(new Exception("aborted")); Future.unit }, _ => Future.unit)
      val (scope, run) = runtime.start(s => s.open(file).flatMap(in => if (hook) s.useResource(client)(w => in.foreach(w)) else in.foreach(_ => stalled.future))); Thread.sleep(20); scope.requestStop()
      s"a stalled client, the page stops, the writer is ${if (hook) "a Resource with interrupt" else "a plain function"}: ${name(await(run, 1000))}, file closed ${closed.get}" }
  }

  // ---- random programs
  val duringRead = new AtomicInteger
  final class Ledger { val opened = new AtomicInteger; val closed = new AtomicInteger; val wrong = new AtomicReference[String](null); def bad(t: String): Unit = wrong.compareAndSet(null, t) }
  final class Leaf(items: Vector[Int], random: Random, ledger: Ledger, failing: Boolean) {
    private val late = random.nextInt(3); private val breakAt = if (failing && random.nextInt(5) == 0) random.nextInt(items.size + 1) else -1
    private val noOpen = failing && random.nextInt(12) == 0; private val noClose = failing && random.nextInt(12) == 0; private val noInterrupt = failing && random.nextInt(12) == 0
    val users = new AtomicInteger; @volatile var closing = false
    private def answer[A](value: => A): Future[A] = if (late == 0 || (late == 1 && ledger.opened.get % 2 == 0)) Future.fromTry(Try(value)) else Future(value)(pool)
    val plan: Plan[Int] = Stream.resource[Future, Int] { o => o.acquire(answer {
      if (noOpen) throw new Exception("open"); ledger.opened.incrementAndGet(); val done = new AtomicInteger; val reading = new AtomicBoolean; val at = new AtomicInteger; val signals = new AtomicInteger
      new Input[Future, Int] {
        def read() = { if (done.get > 0) ledger.bad("read after close"); if (!reading.compareAndSet(false, true)) ledger.bad("two reads at once")
          answer { val k = at.getAndIncrement(); reading.set(false); if (k == breakAt) throw new Exception("read"); if (k > items.size) ledger.bad("read after the end"); items.lift(k) } }
        def interrupt() = answer { if (signals.incrementAndGet() > 1) ledger.bad("interrupted twice"); if (done.get > 0) ledger.bad("interrupted after close"); if (noInterrupt) throw new Exception("interrupt") }
        def close() = { closing = true; if (reading.get) { if (Model.patched) ledger.bad("closed while it reads") else { duringRead.incrementAndGet(); () } }; if (users.get > 0) ledger.bad("closed under a running effect"); answer { if (done.incrementAndGet() > 1) ledger.bad("closed twice"); ledger.closed.incrementAndGet(); if (noClose) throw new Exception("close") } }
      } })(_ => { ledger.bad("rollback"); Future.unit }) }
  }
  def program(depth: Int, random: Random, ledger: Ledger, failing: Boolean): (Plan[Int], Vector[Int], List[Leaf]) = {
    def items() = Vector.fill(random.nextInt(4))(random.nextInt(100))
    if (depth == 0) { val xs = items(); if (random.nextInt(4) == 0) (Stream.Values(xs), xs, Nil) else { val leaf = new Leaf(xs, random, ledger, failing); (leaf.plan, xs, List(leaf)) } }
    else random.nextInt(if (Model.patched) 7 else 6) match {
      case 6 => // a session around a plan: it is closed after every leaf inside of it
        val (a, xs, leaves) = program(depth - 1, random, ledger, failing); val inside = new Ledger; val (b, ys, _) = program(depth - 1, random, inside, failing); val late = random.nextBoolean()
        def answer(f: => Unit): Future[Unit] = if (late) Future(f)(pool) else Future.fromTry(Try(f))
        val open = Resource[Future, Int](_.acquire(answer(ledger.opened.incrementAndGet()).map(_ => 1))(_ => Future.unit), _ => Future.unit, _ => { if (inside.opened.get != inside.closed.get) ledger.bad("a session closed before its rows"); answer { ledger.closed.incrementAndGet(); () } })
        val used = Model.using[Future, Int, Int](open)(one => { if (inside.wrong.get != null) ledger.bad(inside.wrong.get); b.map(_ + one) }).get
        (a ++ used, xs ++ ys.map(_ + 1), leaves)
      case 0 => val (a, xs, l) = program(depth - 1, random, ledger, failing); val (b, ys, k) = program(depth - 1, random, ledger, failing); (a ++ b, xs ++ ys, l ++ k)
      case 1 => val (a, xs, l) = program(depth - 1, random, ledger, failing); (a.map(_ + 1), xs.map(_ + 1), l)
      case 2 | 3 if depth == 1 => // an effect directly over its source: the source must stay open until the effect has ended
        val xs = items(); val leaf = new Leaf(xs, random, ledger, failing); val delayed = random.nextInt(3); val broken = failing && random.nextInt(8) == 0
        (leaf.plan.evalMap { n => leaf.users.incrementAndGet(); if (leaf.closing) ledger.bad("an effect started after the close")
          def end() = { if (leaf.closing) ledger.bad("closed under a running effect"); leaf.users.decrementAndGet(); if (broken) throw new Exception("effect"); n * 2 }
          delayed match { case 0 => Future.fromTry(Try(end())); case 1 => Future(end())(pool); case _ => end() match { case k => Future.successful(k) } } }, xs.map(_ * 2), List(leaf))
      case 2 | 3 => val (a, xs, l) = program(depth - 1, random, ledger, failing); val delayed = random.nextBoolean(); (a.evalMap(n => if (delayed) Future(n * 2)(pool) else Future.successful(n * 2)), xs.map(_ * 2), l)
      case _ => val width = 1 + random.nextInt(3); val children = Vector.fill(random.nextInt(5))(program(depth - 1, random, ledger, failing)); val xs = children.indices.toVector
        val outer: Plan[Int] = if (random.nextBoolean()) Stream.Values(xs) else new Leaf(xs, random, ledger, failing).plan;
        (outer.interleaveMap(Width.from(width).get)(k => children(k)._1), rotate(width, children.map(_._2)), children.toList.flatMap(_._3))
    }
  }
  /** Rotate over the slots; an ended child is replaced on its turn; an empty replacement gives the turn to the next slot. */
  def rotate(width: Int, children: Vector[Vector[Int]]): Vector[Int] = {
    val slots = Array.fill[Option[Vector[Int]]](width)(None); var rest = children; var over = false; var turn = 0; val out = Vector.newBuilder[Int]
    while (!(over && slots.forall(_.isEmpty))) { val slot = turn % width; turn += 1; var fill = slots(slot).isEmpty
      if (!fill) slots(slot).get match { case head +: more => out += head; slots(slot) = Some(more); case _ => slots(slot) = None; fill = true }
      if (fill && !over) rest match { case child +: more => rest = more; child match { case head +: tail => out += head; slots(slot) = Some(tail); case _ => () }; case _ => over = true } }
    out.result()
  }
  def programs(seconds: Int): String = {
    val seed = System.nanoTime(); val end = System.nanoTime() + seconds * 1000000000L; var n = 0; var handles = 0L; val ends = scala.collection.mutable.Map.empty[String, Int].withDefaultValue(0); val env = new Env; duringRead.set(0)
    while (System.nanoTime() < end) {
      val random = new Random(seed + n); n += 1; val ledger = new Ledger; val failing = random.nextInt(3) == 0; val (plan, expected, _) = program(1 + random.nextInt(4), random, ledger, failing)
      val got = new java.util.concurrent.ConcurrentLinkedQueue[Int]; val way = random.nextInt(5); val limit = random.nextInt(expected.size + 2); val linked = random.nextBoolean()
      def consume(cursor: Cursor[Future, Int]): Future[String] = { def go(k: Int): Future[String] = if (way == 1 && k == limit) Future.successful("early") else if (way == 2 && k == limit) Future.failed(new Exception("consumer"))
        else cursor.pull().flatMap { case Some(v) => got.add(v); go(k + 1); case None => Future.successful("end") }
        if (way == 4) cursor.foreach(v => if (random.nextBoolean()) { got.add(v); Future.unit } else Future { got.add(v); () }(pool)).map(_ => "end") else go(0) }
      val (scope, run) = env.runtime.start(s => if (linked) s.use(plan)(consume) else s.open(plan).flatMap(consume))
      if (way == 3) threads.schedule((() => scope.requestStop()): Runnable, random.nextInt(300).toLong, TimeUnit.MICROSECONDS)
      val result = await(run); val values = got.toArray(Array.empty[Integer]).toVector.map(_.intValue); val ending = result.fold(e => if (e.isInstanceOf[Stopped]) "stopped" else s"failed: ${e.getMessage}", identity); ends(ending) += 1; handles += ledger.opened.get
      def bad(text: String) = throw new AssertionError(s"$text, seed ${seed + n - 1}, way $way, limit $limit, linked $linked, $ending\nexpected $expected\ngot $values")
      if (ledger.wrong.get != null) bad(ledger.wrong.get); if (ledger.opened.get != ledger.closed.get) bad(s"${ledger.opened.get} opened, ${ledger.closed.get} closed when the run was over")
      if (!expected.startsWith(values)) bad("wrong values"); if (ending == "end" && values != expected) bad("values are missing"); if (!failing && way != 3 && result.isFailure && ending != "failed: consumer") bad("unexpected failure")
    }
    s"$n random programs with $handles handles: right values in the right order, each handle closed once before its run was over and never under a running effect${if (Model.patched) " or during a read, each session after its rows" else s". Sources closed while they were reading: ${duringRead.get}"}. Ends: ${ends.toList.sortBy(-_._2).map((k, v) => s"$v $k").mkString(", ")}"
  }

  def main(args: Array[String]): Unit = {
    val env = new Env; import env.*; val name = if (Model.patched) "with my changes" else "as written"
    def say(text: => String): Unit = println(s"$name | ${Try(text).fold(e => s"FAILED ${e.toString.take(600)}", identity)}")
    if (args.contains("required")) { say(merges()); say(page()); say(failing()); say(queue(false)); say(queue(true)); say(late()); say(effect(false)); say(effect(true)); say(nested()); say(offers()); say(readers()); say(connect()); say(joins(1000000)) }
    if (args.contains("doubts")) { say(missing()); say(stopChild()); say(siblings()); say(reports()); say(lookAhead()); say(slowRead()); say(session()); say(order()); say(unlinked()); say(bridge(true)); say(parked(false)); say(parked(true)) }
    if (args.contains("programs")) say(programs(args(1).toInt)); sys.exit(0)
  }
}
