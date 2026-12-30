package spoonbill.effect.proposal

import java.nio.file.{Files as Disk, Path}
import java.util.concurrent.{Executors, ScheduledExecutorService, TimeUnit}
import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger, AtomicReference}
import scala.concurrent.{Await, ExecutionContext, Future, Promise}
import scala.concurrent.duration.*
import scala.util.{Failure, Success, Try}

/** What the proposal requires, then what I doubted. The same checks for every effect. */
final class Check[F[_]](host: Host[F]) {
  private val F = host.effect
  private var rules = Rules.text; private var protect = Protect.Value; private var trial: Trial = null; private var runtime: StreamRuntime[F] = null; private var engine: Trial#Engine[F] = null
  private given StreamRuntime[F] = runtime
  private val threads: ScheduledExecutorService = Executors.newScheduledThreadPool(6, r => { val t = new Thread(r); t.setDaemon(true); t })
  private given ExecutionContext = ExecutionContext.fromExecutor(threads)
  extension [A](f: F[A]) { private def >>=[B](g: A => F[B]): F[B] = F.flatMap(f)(g); private def >>[B](g: => F[B]): F[B] = F.flatMap(f)(_ => g); private def as[B](b: => B): F[B] = F.map(f)(_ => b); private def any: F[Any] = F.map(f)(a => a: Any)
    private def tried: F[Try[A]] = F.recover(F.map(f)(a => Success(a): Try[A])) { case e => Failure(e) }; private def handled[B >: A](b: => B): F[B] = F.recover(f) { case _ => b } }
  private def later(ms: Long): F[Unit] = F.promise(cb => { threads.schedule((() => cb(Right(()))): Runnable, ms, TimeUnit.MILLISECONDS); () })
  private def wait[A](p: Promise[A]): F[A] = F.promise(cb => p.future.onComplete(t => cb(t.toEither)))
  private def result[A](f: Future[A], ms: Int = 1500): Try[A] = Try(Await.result(f, ms.millis))
  private def go[A](f: => F[A], ms: Int = 5000): Try[A] = result(host.launch(f)._1, ms)
  private def until(test: => Boolean, ms: Int = 1500): Boolean = { val end = System.nanoTime() + ms * 1000000L; while (!test && System.nanoTime() < end) Thread.sleep(1); test }
  private def name[A](r: Try[A]): String = r.fold(e => e match { case _: java.util.concurrent.TimeoutException => "NO ANSWER"; case _: StreamCanceled => "StreamCanceled"; case e if e.getMessage != null && e.getClass == classOf[Exception] => s"failure '${e.getMessage}'"; case e => e.getClass.getSimpleName }, a => s"$a")
  private def say(what: String, seen: String): Unit = println(s"${host.name} | ${rules.name} | $what: $seen")
  private val files = new Files[F]
  private def temp(lines: Int = 2): Path = { val p = Disk.createTempFile("trial", ".txt"); Disk.writeString(p, (1 to lines).map(k => s"line $k\n").mkString); p.toFile.deleteOnExit(); p }
  private def openFiles(): Int = { java.lang.management.ManagementFactory.getOperatingSystemMXBean.asInstanceOf[com.sun.management.UnixOperatingSystemMXBean].getOpenFileDescriptorCount.toInt }
  private def values[A](as: A*): Stream[F, A] = Stream.Values(as.toVector)
  private def two = Width.from(2).get
  private def boom(text: String) = new Exception(text)
  private def toldAgain(run: => Unit): String = { Thread.sleep(30); trial.reports.clear(); run; Thread.sleep(50); s"${trial.reports.size}${if (trial.reports.isEmpty) "" else s" (${trial.reports.toArray.map(e => e.asInstanceOf[Throwable].getClass.getSimpleName).mkString(", ")})"}" }
  /** A run that this check can stop from outside. */
  private class Hosted[A](consume: Scope[F] => F[A]) { val watch = new AtomicReference[Watch]; val (end, interrupt) = host.launch(engine.root[A](w => watch.set(w))(consume)); until(watch.get != null)
    def stop(): Unit = watch.get.stop(); def over: Boolean = watch.get.over.nonEmpty; def scope: Scope[F] = watch.get.asInstanceOf[Scope[F]] }

  /** A page: its consumer waits for the stop. A Future has to do that by itself. */
  private def openPage(): Hosted[Unit] = { val gone = Promise[Unit](); val h = new Hosted[Unit](_ => if (host.launch(F.unit)._2.isEmpty) wait(gone) else F.never) { override def stop() = { super.stop(); gone.trySuccess(()); () } }; h }

  /** A source that watches its own use. */
  private final class Watched(count: Int = 3, read: Int => F[Unit] = _ => F.unit, wake: () => F[Unit] = () => F.unit, label: String = "", log: String => Unit = _ => ()) {
    val opened = new AtomicInteger; val closed = new AtomicInteger; val reads = new AtomicInteger; val busy = new AtomicInteger; val used = new AtomicInteger; val badClose = new AtomicReference[String]("")
    val input: Input[F, Int] = new Input[F, Int] {
      def read() = F.delayAsync { busy.incrementAndGet(); val n = reads.incrementAndGet(); F.guarantee(F.uncancelable(Watched.this.read(n).as(if (n > count) None else Some(n))))(F.delay { busy.decrementAndGet(); () }) }
      def interrupt() = wake()
      def close() = F.delay { closed.incrementAndGet(); if (busy.get > 0) badClose.set("during a read"); if (used.get > 0) badClose.set("under a running step"); log(s"$label closed"); () } }
    def handle: Resource[F, Input[F, Int]] = Resource(_.acquire(F.delay { opened.incrementAndGet(); input })(_.close()), _.interrupt(), _.close())
    def plan: Stream[F, Int] = Stream.Source(handle)
    def using[A](f: F[A]): F[A] = F.delayAsync { used.incrementAndGet(); F.guarantee(f)(F.delay { used.decrementAndGet(); () }) }
    def state: String = s"opened ${opened.get}, closed ${closed.get}${if (badClose.get.isEmpty) "" else " " + badClose.get}" }

  private def required(): Unit = {
    for (_ <- 1 to 3) { go(Stream.Values[F, Path](Vector(temp(), temp())).interleaveMap(two)(files.lines).use(_.pull())); go(files.lines(temp()).foreach(_ => F.fail(boom("warm")))); go(files.lines(Path.of("missing.txt")).use(_.pull())) }; Thread.sleep(50)
    val before = openFiles()
    val merges = (1 to 100).map { _ => val ps = Vector(temp(), temp()); go(Stream.Values[F, Path](ps).interleaveMap(two)(files.lines).use(_.pull())) }
    until(openFiles() <= before); say("100 merges of two files, one line of each", s"${merges.count(_ == Success(Some("line 1")))} lines, ${openFiles() - before} files stay open")
    val most = new AtomicInteger; val many = Vector.fill(100)(temp())
    val page = go(Scope.scoped[F, Int](page => many.foldLeft(F.pure(0))((n, p) => n >>= (k => page.use(files.lines(p))(_.pull()).as { most.set(most.get max (openFiles() - before)); k + 1 })))); say("one page reads a line of 100 files with page.use", s"${name(page)} lines, at most ${most.get} files open between")
    val kinds: List[(String, Stream[F, String] => F[Any])] = List("foreach" -> (s => s.foreach(_ => F.fail(boom("x"))).any), "foreach throws" -> (s => s.foreach(_ => throw boom("x")).any), "fold" -> (s => s.fold(0)((_, _) => throw boom("x")).any), "evalMap" -> (s => s.evalMap[Int](_ => F.fail(boom("x"))).use(_.pull()).any), "map" -> (s => s.map[Int](_ => throw boom("x")).use(_.pull()).any),
      "no sink" -> (s => Scope.scoped[F, Unit](c => c.open(s) >>= (in => c.useResource(Resource[F, Int](_ => F.fail(boom("x")), _ => F.unit, _ => F.unit))(_ => in.foreach(_ => F.unit)))).any))
    val failed = kinds.map { case (k, run) => s"$k ${(1 to 25).count(_ => name(go(run(files.lines(temp())))) == "failure 'x'")}" }; until(openFiles() <= before); say("25 failures of each kind", s"${failed.mkString(", ")}, ${openFiles() - before} files stay open")

    for ((where, plan) <- List[(String, Stream[F, Int] => Stream[F, Int])]("as a child" -> (q => values(1).flatMap(_ => q)), "as the outer input" -> (_.flatMap(n => values(n))))) {
      val owner = openPage(); val queue = go(owner.scope.queue[Int](Capacity.from(4).get)).get; val reader = new Hosted[Any](_.use(plan(queue.stream))(_.pull()).any); Thread.sleep(15); reader.stop(); val told = name(result(reader.end)); go(queue.offer(42))
      say(s"stopped while it waits for a queue $where, then 42 arrives", s"$told, the next reader gets ${name(go(queue.stream.use(_.pull())))}"); owner.stop() }
    locally { val owner = openPage(); val queue = go(owner.scope.queue[Int](Capacity.from(1).get)).get; val first = host.launch(queue.stream.use(_.pull()))._1; Thread.sleep(15); val second = name(go(queue.stream.use(_.pull()))); go(queue.offer(7)); val got = name(result(first))
      go(queue.offer(8)); val full = host.launch(queue.offer(9))._1; Thread.sleep(10); val waits = !full.isCompleted; val rest = host.launch(queue.stream.fold(List.empty[Int])(_ :+ _))._1; result(full); go(queue.stop()); say("a queue of one", s"the second reader gets $second, the first ${got}, a producer waits $waits, a third reads ${name(result(rest))} and the end"); owner.stop() }

    locally { val gate = Promise[Unit](); val late = new Watched(); val asked = Promise[Unit](); val h = new Hosted[Any](_.use(Stream.Source(Resource[F, Input[F, Int]](_.acquire(F.uncancelable(F.delay(asked.trySuccess(())) >> wait(gate) >> F.delay { late.opened.incrementAndGet(); late.input }))(_.close()), _.interrupt(), _.close())))(_.pull()).any)
      result(asked.future); h.stop(); Thread.sleep(20); val early = h.over; gate.success(()); say("stopped before the source arrives", s"over before that $early, then ${name(result(h.end))}, read ${late.reads.get} times, ${late.state}") }
    locally { val s = new Watched(); val in = Promise[Unit](); val gate = Promise[Unit](); val h = new Hosted[Any](_.use(s.plan.evalMap(n => s.using(F.uncancelable(F.delay(in.trySuccess(())) >> wait(gate).as(n)))))(_.pull()).any); result(in.future); h.stop(); Thread.sleep(20); val held = s.closed.get == 0; gate.success(())
      say("stopped while an evalMap effect runs that cannot be interrupted", s"source kept $held, then ${name(result(h.end))}, ${s.state}") }
    locally { val outer = new Watched(); val inner = new Watched(1000000, _ => later(1)); val h = new Hosted[Any](page => page.use(outer.plan)(_ => page.use(inner.plan)(_.foreach(_ => F.unit))).any); until(inner.reads.get > 3); h.stop(); val end = name(result(h.end)); val n = inner.reads.get; Thread.sleep(20); say("a linked run inside, the page stops", s"$end, ${inner.reads.get - n} more reads, ${outer.state}, ${inner.state}") }
    locally { val s = new Watched(); val sinks = new AtomicInteger; val sum = new AtomicInteger; val sink = Resource[F, Int => F[Unit]](_.acquire(F.delay { sinks.incrementAndGet(); (n: Int) => F.delay { sum.addAndGet(n); () } })(_ => F.unit), _ => F.unit, _ => F.unit)
      val r = go(Scope.scoped[F, String](sc => sc.offer(s.handle) >>= (o => Example.copy(sc, o, sink).tried >>= (a => Example.copy(sc, o, sink).tried >>= (b => sc.scoped(_ => F.unit).tried.as(s"${name(a)} copied ${sum.get}. The second copy: ${name(b)}, sinks opened ${sinks.get}"))))))
      say("the copy of the text, twice", s"${name(r)}, ${s.state}") }
    locally { val s = new Watched(); val r = go(Scope.scoped[F, Int](sc => sc.offer(s.handle).as(1))); say("an offer that nobody claims", s"${name(r)}, ${s.state}") }
    locally { val connect = Promise[Unit](); val waiting = Promise[Unit](); val h = new Hosted[Any](_.use(Stream.resource[F, Int](o => o.onStop(F.delay { connect.tryFailure(boom("aborted")); () }) >> F.delay(waiting.trySuccess(())) >> F.uncancelable(wait(connect)) >> o.acquire(F.fail(boom("never")))(_ => F.unit)))(_.pull()).any); result(waiting.future); h.stop(); say("stopped while a source connects, which has a stop signal", s"${name(result(h.end))}") }
    val n = 200000; def left = (1 to n).foldLeft(values(0))((s, k) => s ++ values(k)); def right = (1 to n).foldLeft(values(0))((s, k) => values(k) ++ s); say(s"$n inputs joined with ++, from the left and from the right", s"${name(go(left.fold(0)((k, _) => k + 1), 60000))}, ${name(go(right.fold(0)((k, _) => k + 1), 60000))}")
    host.cancelSelf.foreach { cancel => say("an effect that cancels itself", s"in foreach ${name(go(values(1, 2).foreach(_ => cancel), 1500))}, in evalMap ${name(go(values(1, 2).evalMap(_ => cancel).use(_.pull()), 1500))}, in the consumer ${name(go(values(1, 2).use(_ => cancel), 1500))}") }
    for (claimed <- List(false, true)) { val gate = Promise[Unit](); val in = Promise[Unit](); val s = new Watched(3, _ => F.delay(in.trySuccess(())) >> wait(gate)); val h = new Hosted[Any](sc => if (claimed) sc.offer(s.handle) >>= (o => sc.use(o.stream)(_.pull()).any) else sc.use(s.plan)(_.pull()).any); result(in.future); h.stop(); Thread.sleep(20); val held = s.closed.get == 0; gate.success(())
      say(s"stopped during a read of a source${if (claimed) " that was claimed" else ""}", s"kept $held, then ${name(result(h.end))}, ${s.state}") }
    locally { val s = new Watched(); val r = go(Stream.resource[F, Int](o => o.acquire(F.delay { s.opened.incrementAndGet(); s.input })(_.close()) >> F.fail(boom("after the handoff"))).use(_.pull())); val none = go(Stream.resource[F, Int](_ => F.unit).use(_.pull())); say("an opening that fails after its handoff, and one without a handle", s"${name(r)}, read ${s.reads.get} times, ${s.state}; ${name(none)}") }
    locally { val log = new java.util.concurrent.ConcurrentLinkedQueue[String]; val hook = Promise[Unit](); val gate = Promise[Unit](); val waits = Promise[Unit]()
      val session = Resource[F, String](_.acquire(F.pure("db"))(_ => F.unit), _ => F.unit, _ => F.delay { log.add("session closed"); () })
      val h = new Hosted[Any](_.use(Stream.using(session)(_ => Stream.resource[F, Int](o => o.onStop(F.delay(gate.trySuccess(())) >> wait(hook) >> F.delay { log.add("stop hook over"); () }) >> F.delay(waits.trySuccess(())) >> F.uncancelable(wait(gate)) >> F.fail(boom("aborted")))))(_.pull()).any); result(waits.future); h.stop(); Thread.sleep(20); val early = log.size; hook.success(()); say("a session, whose rows are stopped while they open, with a slow stop hook", s"closed before the hook ${early > 0}, ${name(result(h.end))}, ${log.toArray.mkString(", ")}") }
    locally { val log = new java.util.concurrent.ConcurrentLinkedQueue[String]; val session = Resource[F, String](_.acquire(F.pure("db"))(_ => F.unit), _ => F.unit, _ => F.delay { log.add("session closed"); () }); val rows = new Watched(label = "rows", log = s => { log.add(s); () }); def details = new Watched(1, label = "details", log = s => { log.add(s); () })
      val r = go(Example.report[F, String, Int](session, _ => rows.plan, (db, row) => details.plan.map(_ => s"$db $row")).fold(List.empty[String])(_ :+ _)); say("the report of the text", s"${name(r)}, ${log.toArray.mkString(", ")}") }
    locally { val r = go(Scope.scoped[F, String](page => page.use(files.lines(temp()))(_.pull()).tried >>= (a => page.use(files.lines(Path.of("missing.txt")))(_.pull()).tried >>= (b => page.use(files.lines(temp()))(_.pull()).tried >>= (c => F.pure(List(a, b, c).map(name).mkString(", ")))))))
      say("a page reads three files with page.use, the second is missing", name(r)) }
  }

  private def native(): Unit = {
    host.launch(F.unit)._2.foreach { _ =>
      locally { val s = new Watched(); val started = Promise[Unit](); val how = new AtomicReference("ended by itself"); def slow = F.guarantee(F.delay(started.trySuccess(())) >> later(300) >> F.delay(how.set("ran to its end")))(F.unit)
        for ((what, run) <- List[(String, F[Any])]("evalMap" -> s.plan.evalMap(_ => slow).use(_.pull()).any, "foreach" -> s.plan.foreach(_ => slow).any)) { val began = Promise[Unit](); val (_, cancel) = host.launch(s.plan.use(_ => F.delay(began.trySuccess(()))) >> run); result(started.future); Thread.sleep(30); val t = System.nanoTime(); result(cancel.get()); say(s"the caller is interrupted during a 300 ms effect in $what", s"returns after ${(System.nanoTime() - t) / 1000000} ms, the effect ${if (how.get == "ran to its end") how.get else "is interrupted"}, ${s.state}") } }
      host.local.foreach { case (get, set) => val seen = new java.util.concurrent.ConcurrentLinkedQueue[String]; def look(where: String): F[Unit] = get >>= (v => F.delay { seen.add(s"$where '$v'"); () })
        val source = Resource[F, Input[F, Int]](o => look("open") >> o.acquire(look("create").as(new Input[F, Int] { private var n = 0; def read() = (if (n == 0) look("read") else F.unit) >> F.delay { n += 1; Option.when(n < 3)(n) }; def interrupt() = look("interrupt"); def close() = look("close") }))(_ => F.unit), _.interrupt(), _.close())
        val r = go(set("caller") >> Stream.Source(source).evalMap(n => (if (n == 1) look("evalMap") else F.unit).as(n)).use(c => c.foreach(n => look(s"step $n") >> set(s"step $n"))) >> look("afterwards")); say("the caller's local value", s"${seen.toArray.mkString(", ")}${if (r.isFailure) name(r) else ""}")
        given spoonbill.effect.Effect[F] = F; val today = new spoonbill.effect.Stream[F, Int] { private var n = 0; def pull() = F.delay { n += 1; Option.when(n < 3)(n) }; def cancel() = F.unit }
        seen.clear(); go(set("caller") >> today.foreach(n => look(s"step $n") >> set(s"step $n")) >> look("afterwards")); say("the caller's local value with today's streams", seen.toArray.mkString(", "))
        seen.clear(); go(set("caller") >> Stream.Source(source).use(_.pull())); until(seen.toArray.exists(_.toString.startsWith("close"))); say("the caller's local value after an early return", seen.toArray.filter(x => x.toString.startsWith("interr") || x.toString.startsWith("close")).mkString(", ")) } } }

  private def doubts(): Unit = {
    // 0. what a runtime makes of a failure that comes after an interruption
    locally { val how = Promise[String](); go(host.backend(Protect.Value).run[Unit](F.uncancelable(later(40) >> F.fail(boom("late"))), later(5))(e => { how.trySuccess(e match { case TaskExit.Failed(e) => s"Failed(${e.getMessage})"; case other => other.toString }); () })); say("a part that cannot be interrupted fails after the answer", s"the backend reports ${name(result(how.future))}") }
    // 1. who may handle a failure
    locally { val r = go(Scope.scoped[F, String](page => page.offer(Trial.lines(F, Path.of("missing.txt"))).tried >>= (a => page.use(values(1))(_.pull()).tried >>= (b => F.pure(s"the offer gives ${name(a)}, the next page.use ${name(b)}")))))
      say("a page offers a file that is missing, and handles that", name(r)) }
    locally { def bad = new Watched(3, n => if (n == 2) F.fail(boom("broken read")) else F.unit); say("a consumer reads with a default for a failed read", name(go(bad.plan.use(c => c.pull() >> c.pull().handled(Some(-1)))))) }
    locally { val s = new Watched(1000); say("a consumer refuses the third line and returns an answer", name(go(s.plan.use(c => c.foreach(n => if (n == 3) F.fail(boom("invalid")) else F.unit).as("accepted").tried.as("the answer: line 3 is invalid"))))) }
    locally { val r = go(Scope.scoped[F, Any](sc => (sc.open(files.lines(Path.of("missing.txt"))) >>= (_.pull())).tried >>= (_ => (sc.open(values("the other file")) >>= (_.pull())).any))); say("a consumer opens another source when the first is missing", name(r)) }
    host.timeout(F.unit, 1).foreach { _ => val s = new Watched(3, n => if (n == 2) later(150) else F.unit); val r = go(s.plan.use(c => c.pull() >>= (a => host.timeout(c.pull(), 20).get >>= (b => F.pure(s"has $a, the next one ${b.fold("is too late")(_.toString)}")))))
      say("a consumer reads with a time limit, and returns what it has", s"${name(r)}, ${s.state}") }
    locally { val request = openPage(); val body = new Watched(1000, n => if (n > 1) later(5) else F.unit); val upload = go(request.scope.offer(body.handle)).get; val seen = Promise[String]()
      val owner = new Hosted[String](page => (page.open(upload.stream) >>= (c => c.foreach(_ => F.unit))).tried >>= (r => F.delay(seen.trySuccess(name(r))) >> page.use(values(1))(_.pull()).tried >>= (n => F.pure(name(n))))); until(body.reads.get > 3); request.stop()
      say("a page opens the body of a request with page.open, the request is aborted", s"the reader gets ${name(result(seen.future))}, the next page.use ${name(result(owner.end))}, the request is over ${until(request.over, 300)}, body ${body.state}") }
    locally { var r = ""; val n = toldAgain { r = name(go(values(1, 2, 3).use(c => F.delay { host.launch(c.foreach(_ => F.fail(boom("unseen")))); () } >> later(30) >> F.pure("done")))) }; say("a consumer starts a loop, does not wait for it, and the loop fails", s"$r, reported $n") }
    // 2. how often a failure is told
    for (what <- List("the read", "the write")) { var r = ""; val n = toldAgain { val s = new Watched(5, n => if (what == "the read" && n == 3) F.fail(boom("x")) else F.unit); val sink = Resource[F, Int => F[Unit]](_.acquire(F.pure((n: Int) => if (what == "the write" && n == 3) F.fail(boom("x")) else F.unit))(_ => F.unit), _ => F.unit, _ => F.unit)
      r = name(go(Scope.scoped[F, Unit](sc => sc.offer(s.handle) >>= (o => Example.copy(sc, o, sink))))) }; say(s"the copy of the text, $what fails", s"the caller gets $r, and as a report $n") }
    locally { val gate = Promise[Unit](); val in = Promise[Unit](); var end = ""; val n = toldAgain { val s = new Watched(3, _ => F.delay(in.trySuccess(())) >> wait(gate) >> F.fail(new java.nio.channels.AsynchronousCloseException), () => F.delay { gate.trySuccess(()); () }); val h = new Hosted[Any](_.use(s.plan)(_.pull()).any); result(in.future); h.stop(); end = name(result(h.end)) }; say("a stop wakes a read, which then fails with 'closed' as sockets do", s"the caller gets $end, reported failures $n") }
    locally { val gate = Promise[Unit](); val in = Promise[Unit](); val n = toldAgain { val s = new Watched(3, _ => F.delay(in.trySuccess(())) >> wait(gate) >> F.fail(new StreamCanceled), () => F.delay { gate.trySuccess(()); () }); val h = new Hosted[Any](_.use(s.plan)(_.pull()).any); result(in.future); h.stop(); result(h.end) }; say("the same read, if it fails with StreamCanceled", s"reported failures $n") }
    // 3. what a step may still use
    for ((what, plan) <- List[(String, Watched => Stream[F, Int])]("rows" -> (_.plan), "using(session)(rows)" -> (s => Stream.using(Resource[F, Int](_.acquire(F.pure(1))(_ => F.unit), _ => F.unit, _ => F.unit))(_ => s.plan)))) for (step <- List("foreach", "evalMap")) {
      val s = new Watched(); val in = Promise[Unit](); val gate = Promise[Unit](); def use(n: Int) = s.using(F.uncancelable(F.delay(in.trySuccess(())) >> wait(gate).as(n)))
      val h = new Hosted[Any](sc => if (step == "foreach") sc.use(plan(s))(_.foreach(n => use(n).as(()))).any else sc.use(plan(s).evalMap(use))(_.pull()).any); result(in.future); h.stop(); Thread.sleep(25); val early = s.closed.get; gate.success(()); result(h.end); say(s"$what, stopped in a step of $step that uses the row", s"rows closed under the step: ${early > 0}") }
    // 4. a handle that is being created when the stop comes
    for ((what, more) <- List[(String, F[Input[F, Int]] => F[Input[F, Int]])]("acquire(F.blocking(open))" -> identity, "acquire(F.blocking(open).flatMap(wrap))" -> (_ >>= (F.pure(_))))) { val s = new Watched(); val in = Promise[Unit](); val h = new Hosted[Any](_.use(Stream.Source(Resource[F, Input[F, Int]](_.acquire(more(F.blocking { in.trySuccess(()); Thread.sleep(60); s.opened.incrementAndGet(); s.input }))(_.close()), _.interrupt(), _.close())))(_.pull()).any); result(in.future); h.stop(); val end = name(result(h.end)); Thread.sleep(100); say(s"stopped during $what", s"$end, ${s.state}") }
    host.bracket(F.unit)(_ => F.unit).foreach { _ => val s = new Watched(); val in = Promise[Unit](); val (_, cancel) = host.launch(host.bracket(F.delay(in.trySuccess(())) >> later(100) >> F.delay { s.opened.incrementAndGet(); s.input })(_.close()).get); result(in.future); Thread.sleep(5); result(cancel.get()); say("the library's own bracket, interrupted while it creates for 100 ms", s.state) }
    host.cancelSelf.foreach { cancel => val s = new Watched(); say("create cancels itself", s"${name(go(Stream.Source(Resource[F, Input[F, Int]](_.acquire(cancel >> F.delay { s.opened.incrementAndGet(); s.input })(_.close()), _.interrupt(), _.close())).use(_.pull()), 1500))}, ${s.state}") }
    host.timeout(F.unit, 1).foreach { _ => for (stop <- List(false, true)) { val s = new Watched(); val in = Promise[Unit](); val connect = F.delay(in.trySuccess(())) >> later(400) >> F.delay { s.opened.incrementAndGet(); s.input }
      val plan = Stream.Source(Resource[F, Input[F, Int]](_.acquire(host.timeout(connect, 40).get >>= (_.fold(F.fail[Input[F, Int]](boom("too late")))(F.pure(_))))(_.close()), _.interrupt(), _.close())); val t = System.nanoTime(); val h = new Hosted[Any](_.use(plan)(_.pull()).any); result(in.future); if (stop) h.stop(); val end = name(result(h.end)); val ms = (System.nanoTime() - t) / 1000000
      say(s"a time limit of 40 ms inside create, around a connect of 400 ms${if (stop) ", and a stop" else ""}", s"$end ${if (ms < 200) "in time" else if (ms < 380) s"after $ms ms" else "only when the connect is over"}, ${s.state}") } }
    locally { val in = Promise[Unit](); val n = toldAgain { val h = new Hosted[Any](_.use(Stream.resource[F, Int](o => F.delay(in.trySuccess(())) >> later(60) >> o.acquire(F.pure(new Watched().input))(_.close())))(_.pull()).any); result(in.future); Thread.sleep(5); h.stop(); result(h.end) }; say("stopped during a wait before acquire, without a stop signal", s"reported failures $n") }
    // 5. offers between a page and a request
    for (who <- List("page", "request")) { val s = new Watched(1000, n => if (n > 1) later(5) else F.unit); val owner = openPage(); val offer = go(owner.scope.offer(s.handle)).get; val request = new Hosted[Any](_.use(offer.stream)(_.foreach(_ => F.unit)).any); until(s.reads.get > 3); val t = if (who == "page") owner else request; t.stop(); val a = name(result(request.end)); val pageOver = until(owner.over, 200)
      say(s"a request streams an offer of the page, the $who stops", s"the request ends with $a, ${s.state}, the page is over: $pageOver${if (who == "request") ", and goes on: " + name(go(owner.scope.use(values(1))(_.pull()))) else ""}"); owner.stop() }
  }

  def main(args: Array[String]): Unit = {
    if (args(1) == "cost") new Cost(host).main()
    rules = args(0) match { case "written" => Rules.text; case "changed" => Rules.mine; case "inline" => Rules.mine.copy(name = "one worker", inline = true); case "masked" => Rules.mine.copy(name = "with my changes, create protected in place") }
    protect = args(0) match { case "written" => Protect.Value; case "masked" => Protect.Create; case _ => Protect.Apart }
    trial = new Trial(rules); runtime = trial.bind(host.backend(protect)); engine = trial.engine(runtime).asInstanceOf[Trial#Engine[F]]
    args(1) match { case "required" => required(); case "native" => native(); case "doubts" => doubts(); case "programs" => new Programs(host, rules, trial, runtime).main(args(2).toInt) }
    sys.exit(0) }
}
