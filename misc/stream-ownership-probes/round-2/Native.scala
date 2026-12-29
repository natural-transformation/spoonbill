package spoonbill.effect.proposal

import scala.collection.mutable
import scala.concurrent.{ExecutionContext, Future, Promise}
import scala.util.{Failure, Success, Try}
import spoonbill.effect.Effect
import spoonbill.effect.StreamMergeMachine.{Action, Child, OnEnd, Slots}
import ScopeMachine.{Cause, Exit, Id, Outcome, Owner, Work, Command as Do, Event as On}
import PullMachine.{Demand, Turn, Command as Ask, Event as Got, State as Reader}

/** The trial of revision 3 for any Effect[F]. As written it uses nothing but today's Effect: `promise`, `runAsync` and `guarantee`.
  * With my changes a read counts as work, and a Backend can interrupt an effect in the caller's context. No files, queues and offers here.
  */
object Native {
  /** The one operation that today's Effect does not have. Run `task` in the caller's context and wait for `answer`.
    * If the answer comes first, or the caller is interrupted, interrupt the task. Its own finalizers say when it has really ended.
    */
  trait Backend[F[_]] { def raced[A](task: F[Unit], answer: Future[A]): F[A] }
  final class Stopped extends Exception("The scope was stopped") { override def fillInStackTrace(): Throwable = this }
  private type Batch = mutable.ArrayBuffer[() => Unit]
  private def batch(using b: Batch): Batch = b

  /** With 1-model.diff a read is admitted like an effect, so that its source is closed only after the read has ended. */
  private val readsAreWork = Model.patched
  final class Trial[F[_]](backend: Option[Backend[F]])(using F: Effect[F]) {
    private def background[A](f: => F[A])(done: Try[A] => Unit): Unit = F.runAsync(F.delayAsync(f))(r => done(r.toTry))
    private def attempt[A](f: => F[A]): F[Try[A]] = F.recover(F.map(F.delayAsync(f))(a => Success(a): Try[A])) { case e => Failure(e) }
    private def pure[A](a: A): F[A] = F.pure(a)

    final class Tree {
      val lock = new Object; private val causes = new java.util.IdentityHashMap[Throwable, Cause]; private val errors = mutable.Map.empty[Cause, Throwable]
      def cause(e: Throwable): Cause = causes.computeIfAbsent(e, _ => { val c = new Cause; errors(c) = e; c })
      def error(c: Cause): Throwable = lock.synchronized(errors(c))
      def exit(e: Throwable): ScopeMachine.Abnormal = e match { case _: Stopped => Exit.Canceled; case _ => Exit.Failed(cause(e)) }
      def reason(exit: Exit): Throwable = exit match { case Exit.Failed(c) => error(c); case _ => new Stopped }
      def commit[A](decision: Batch ?=> A): A = { val effects: Batch = mutable.ArrayBuffer.empty; val a = lock.synchronized(decision(using effects)); effects.foreach(_()); a }
    }
    private final class Handle(val interrupt: () => F[Unit], val close: () => F[Unit])
    private final class Opened(val fail: Throwable => Unit) { var signal: Option[() => F[Unit]] = None }
    private trait Node[A] { def read(): F[Option[A]]; def uses: Set[Id] }

    def root[R](publish: Run => Unit)(consume: Scope[F] => F[R]): F[R] = F.delayAsync { // register the finalizer first, then enter
      val run = new Run(new Tree, None); var work: Option[Work] = None
      F.guarantee(F.delayAsync { work = run.tree.commit(run.entry()); publish(run); run.body(consume, work.get) })(F.delayAsync(work.fold(F.unit)(run.abandoned))) }

    final class Run(val tree: Tree, parent: Option[(Run, Work)]) extends Scope[F] {
      val effect: Effect[F] = F
      private[Native] var state = ScopeMachine.initial(new Owner)
      private val handles = mutable.Map.empty[Id, Handle]; private val openings = mutable.Map.empty[Id, Opened]
      private val readers = mutable.Map.empty[Id, Reading[?]]; private val brackets = mutable.Map.empty[Id, Promise[Unit]]
      private val children = mutable.Map.empty[Work, Run]; private val cancels = mutable.Map.empty[Work, () => Unit]; private val settled = Promise[Outcome]()
      def over: Future[Outcome] = settled.future
      private def wait[A](f: Future[A]): F[A] = F.promise(cb => f.onComplete(t => cb(t.toEither))(using ExecutionContext.parasitic))
      private def after(f: => F[Unit])(event: Option[Cause] => On): Unit = background(f)(r => tree.commit(decide(event(r.failed.toOption.map(tree.cause)))))

      private[Native] def decide(event: On)(using Batch): Set[Do] = {
        val (next, commands) = ScopeMachine.step(state, event); state = next
        commands.toList.sortBy { case _: Do.Stopped => 0; case _: Do.Notify => 2; case _ => 1 }.foreach {
          case Do.Stopped(exit) => readers.values.foreach(_.told(Do.Stopped(exit))); val why = tree.reason(exit)
            openings.values.foreach(o => batch += (() => o.fail(why))); brackets.values.foreach(p => batch += (() => p.tryFailure(why)))
          case Do.StopOpening(id) => val o = openings(id); batch += (() => after(o.signal.fold(F.unit)(_()))(On.Interrupted(id, _)))
          case Do.Interrupt(id)   => val h = handles(id); batch += (() => after(h.interrupt())(On.Interrupted(id, _)))
          case Do.Release(id)     => val h = handles.remove(id).get; batch += (() => after(h.close())(On.Released(id, _)))
          case Do.Retired(id)     => readers.remove(id).foreach(_.told(Do.Retired(id))); brackets.remove(id).foreach(p => batch += (() => p.trySuccess(())))
          case Do.Cancel(work)    => children.get(work).fold { val cancel = cancels(work); batch += cancel; () }(c => { c.decide(On.Finish(Exit.Canceled)); () })
          case Do.Notify(result)  => batch += (() => settled.success(result)); parent.foreach { case (p, work) => p.children -= work; p.decide(Model.childClosed(work, result)) }
          case _ => () }
        commands
      }
      private[Native] def entry()(using Batch): Option[Work] = decide(On.Enter(Set.empty)).collectFirst { case Do.Run(w) => w }
      private[Native] def body[R](consume: Scope[F] => F[R], work: Work): F[R] =
        F.guarantee(F.flatMap(attempt(consume(this))) { result =>
          tree.commit(result match {
            case Success(_) => decide(On.Finish(Exit.Completed)); decide(On.Exited(work, Outcome(Exit.Completed)))
            case Failure(e) => decide(On.Exited(work, Outcome(tree.exit(e)))) })
          F.flatMap(wait(over)) { case Outcome(Exit.Completed, None) => F.fromTry(result); case Outcome(Exit.Completed, Some(e)) => F.fail(tree.error(e)); case Outcome(exit, _) => F.fail(tree.reason(exit)) }
        })(abandoned(work))
      /** The caller was interrupted: stop, count the consumer as gone, and wait for the release. Does nothing after a normal end. */
      private[Native] def abandoned(work: Work): F[Unit] = F.delayAsync {
        tree.commit { decide(On.Finish(Exit.Canceled)); decide(On.Exited(work, Outcome(Exit.Canceled))) }; F.map(wait(over))(_ => ()) }

      def scoped[R](consume: Scope[F] => F[R]): F[R] = F.delayAsync { var child: Option[(Run, Work)] = None // register the finalizer first, then enter
        F.guarantee(F.delayAsync {
          child = tree.commit(entry().map { work => val c = new Run(tree, Some((this, work))); children(work) = c; decide(On.Attached(work)); (c, c.entry().get) })
          child.fold(F.fail[R](new Stopped))((c, w) => c.body(consume, w))
        })(F.delayAsync(child.fold(F.unit)((c, w) => c.abandoned(w)))) }
      def use[A, R](stream: Stream[F, A])(consume: Cursor[F, A] => F[R]): F[R] = scoped(child => F.flatMap(child.open(stream))(consume))
      def requestStop(): F[Unit]   = F.delay { tree.commit(decide(On.Finish(Exit.Canceled))); () }
      def awaitReleased(): F[Unit] = F.flatMap(wait(over))(_.cleanupError.fold(F.unit)(e => F.fail(tree.error(e))))

      private[Native] def entered[R](uses: => Set[Id], cancel: Option[() => Unit] = None)(f: => F[R])(done: (Work, Try[R]) => Batch ?=> Unit = (w: Work, r: Try[R]) => { decide(On.Exited(w, Outcome(r.fold(tree.exit, _ => Exit.Completed)))); () }): F[R] = F.delayAsync {
        var work: Option[Work] = None
        F.guarantee(F.delayAsync {
          work = tree.commit(decide(On.Enter(uses.filter(ScopeMachine.permits(state, _)))).collectFirst { case Do.Run(w) => cancel.foreach { c => cancels(w) = c; decide(On.Attached(w)) }; w })
          work.fold(F.fail[R](new Stopped))(w => F.flatMap(attempt(f)) { r => tree.commit(done(w, r)); F.fromTry(r) })
        })(F.delay { work.foreach(w => tree.commit(decide(On.Exited(w, Outcome(Exit.Canceled))))); () }) }
      /** A step of the consumer. With a backend the scope can interrupt it. */
      private[Native] def stepped[R](uses: => Set[Id])(f: => F[R]): F[R] = backend.fold(entered(uses)(f)()) { b => F.delayAsync { val answer = Promise[R]()
        val task = entered(uses, Some(() => { answer.tryFailure(new Stopped); () }))(f) { (w, r) => cancels -= w; decide(On.Exited(w, Outcome(r.fold(tree.exit, _ => Exit.Completed)))); batch += (() => answer.tryComplete(r)) }
        b.raced(F.map(attempt(task))(r => { r.failed.foreach(answer.tryFailure) }), answer.future) } }

      private def acquire[A](resource: Resource[F, A])(live: (Id, A) => Batch ?=> Unit): F[(Id, A)] = F.delayAsync {
        val ready = Promise[(Id, A)]()
        tree.commit(decide(Model.reserve(Set.empty)).head match {
          case Do.Acquire(id) =>
            val opened = new Opened(e => ready.tryFailure(e)); openings(id) = opened; var handed = false
            val opening = new Opening[F, A] {
              def onStop(signal: => F[Unit]) = F.delayAsync(tree.commit { if (ScopeMachine.accepting(state) && openings.contains(id)) { opened.signal = Some(() => signal); F.unit } else F.fail(new Stopped) })
              def acquire(create: => F[A])(rollback: A => F[Unit]) = F.delayAsync {
                if (!tree.commit(ScopeMachine.accepting(state) && !handed)) F.fail(new Stopped)
                else F.map(create)(a => tree.commit { handed = true; openings -= id; handles(id) = new Handle(() => resource.interrupt(a), () => resource.close(a))
                  if (decide(On.Acquired(id)).contains(Do.Admit(id))) { live(id, a); batch += (() => ready.trySuccess((id, a))) } }) } }
            batch += (() => background(resource.open(opening)) { end => tree.commit(if (!handed) {
              val e = end.failed.getOrElse(new IllegalStateException("The opening ended without a handle")); openings -= id; decide(On.Aborted(id, tree.exit(e))); batch += (() => ready.tryFailure(e)) }) })
          case _ => batch += (() => ready.tryFailure(new Stopped))
        }); wait(ready.future) }
      def useResource[A, R](resource: Resource[F, A])(consume: A => F[R]): F[R] = F.flatMap(acquire(resource)((_, _) => ())) { case (id, a) => val gone = Promise[Unit]()
        F.flatMap(entered(Set(id))(consume(a)) { (work, r) => r match {
          case Success(_) => brackets(id) = gone; decide(On.End(id)); decide(On.Exited(work, Outcome(Exit.Completed))); if (!ScopeMachine.accepting(state)) batch += (() => gone.tryFailure(new Stopped))
          case Failure(e) => gone.tryFailure(e); decide(On.Exited(work, Outcome(tree.exit(e)))) } })(r => F.map(wait(gone.future))(_ => r)) }
      def open[A](stream: Stream[F, A]): F[Cursor[F, A]] = F.delayAsync { var node: Node[A] = null
        val whole = Resource[F, Reading[A]](o => o.acquire(F.map(start(stream)) { n => node = n; null.asInstanceOf[Reading[A]] })(_ => F.unit), _ => F.unit, _ => F.unit)
        F.flatMap(acquire(whole) { (id, _) => readers(id) = new Reading(this, id, _ => node.read(), () => node.uses + id) }) { case (id, _) => F.delay(tree.lock.synchronized(readers.get(id)).fold(throw new Stopped)(_.asInstanceOf[Cursor[F, A]])) } }

      private def start[A](plan: Stream[F, A]): F[Node[A]] = plan match {
        case Stream.Values(items) => F.delay { val rest = items.iterator; new Node[A] { def read() = F.delay(rest.nextOption()); def uses = Set.empty } }
        case Stream.Source(input) => F.flatMap(acquire(input)((id, in) => readers(id) = new Reading[A](this, id, _ => in.read(), () => Set(id)))) { case (id, _) =>
            F.delay { val reader = tree.lock.synchronized(readers.get(id)).getOrElse(throw new Stopped).asInstanceOf[Reading[A]]; new Node[A] { def read() = reader.inner(); def uses = Set(id) } } }
        case t: Stream.Transform[F, x, A] => F.map(start(t.input))(in => new Node[A] { def read() = F.map(in.read())(_.map(t.f)); def uses = in.uses })
        case e: Stream.Evaluate[F, x, A] => F.map(start(e.input))(in => new Node[A] { def uses = in.uses
            def read() = F.flatMap(in.read()) { case Some(v) => F.map(entered(in.uses)(e.f(v))())(Some(_)); case None => pure(None) } })
        case a: Stream.Append[F, A] => F.delayAsync { val joined = new Joined[A]; F.map(joined.descend(a))(_ => joined) }
        case m: Stream.Interleave[F, x, A] => F.map(start(m.input))(outer => new Merge(outer, m.width.value, m.child))
        case _ => F.fail(new UnsupportedOperationException("not in this trial"))
      }
      private final class Joined[A] extends Node[A] { private var current: Node[A] = null; private var rest = List.empty[() => Stream[F, A]]; def uses = current.uses
        def descend(plan: Stream[F, A]): F[Unit] = { var p = plan; var going = true
          while (going) p match { case a: Stream.Append[F, A] => rest ::= a.later; p = a.first; case _ => going = false }; F.map(start(p))(n => current = n) }
        def read(): F[Option[A]] = F.delayAsync(F.flatMap(current.read()) { case None if rest.nonEmpty => val next = rest.head; rest = rest.tail; F.flatMap(F.delayAsync(descend(next())))(_ => read()); case other => pure(other) }) }
      private final class Merge[X, A](outer: Node[X], width: Int, child: X => Stream[F, A]) extends Node[A] {
        private var slots = Slots(width); private var turn = 0; private val live = new Array[Node[A]](width); private var last = Set.empty[Id]
        def uses = last ++ outer.uses
        def read(): F[Option[A]] = F.delayAsync(if (slots.finished) pure(None) else { val slot = slots.select(turn); turn = slots.following(slot); slots.action(slot) match { case Action.Fill => fill(slot); case Action.Read => from(slot, Child.Existing) } })
        private def fill(slot: Int): F[Option[A]] = F.flatMap(outer.read()) {
          case Some(x) => F.flatMap(start(child(x))) { n => live(slot) = n; slots = slots.opened(slot); from(slot, Child.NewlyOpened) }
          case None    => slots = slots.exhausted; read() }
        private def from(slot: Int, kind: Child): F[Option[A]] = F.flatMap(live(slot).read()) {
          case value @ Some(_) => last = live(slot).uses; pure(value)
          case None => val (next, action) = slots.retired(slot, kind); slots = next; live(slot) = null; action match { case OnEnd.Refill => fill(slot); case OnEnd.Advance => read() } } }
    }

    final class Reading[A](run: Run, id: Id, source: Turn => F[Option[A]], uses: () => Set[Id]) extends Cursor[F, A] {
      import run.tree.commit
      private var state: Reader = Reader.Idle; private var waiting: Either[Throwable, Option[A]] => Unit = null; private var value: Option[A] = None
      private def step(event: Got)(using Batch): Ask = { val (next, command) = PullMachine.step(run.state, id, state, event); state = next; answer(command); command }
      private[Native] def told(command: Do)(using Batch): Unit = { val (next, reply) = PullMachine.onScope(id, state, command); state = next; answer(reply) }
      private def answer(command: Ask)(using Batch): Unit = command match {
        case Ask.Deliver(_) => val v = value; value = None; settle(Right(v)); case Ask.DeliverEnd(_) if waiting != null => settle(Right(None)); case Ask.Settle(_, why) => settle(Left(run.tree.reason(why))); case _ => () }
      private def settle(result: Either[Throwable, Option[A]])(using Batch): Unit = { val cb = waiting; waiting = null; batch += (() => cb(result)) }
      private def ready[B](answer: Promise[B]): F[B] = F.promise(cb => answer.future.onComplete(t => cb(t.toEither))(using ExecutionContext.parasitic))
      /** What the consumer calls. In all of these the finalizer is registered first, then the machine is asked. */
      def pull(): F[Option[A]] = F.delayAsync { val demand = new Demand; val turn = new Turn; val answer = Promise[Option[A]](); var reads = false
        def chain = F.map(attempt(source(turn)))(arrived(turn, _))
        F.guarantee(F.delayAsync {
          commit(step(Got.Begin(demand, turn)) match {
            case Ask.Read => reads = true; waiting = r => answer.complete(r.toTry); case Ask.Busy => answer.failure(new IllegalStateException("One read at a time")); case Ask.DeliverEnd(_) => answer.success(None); case _ => answer.failure(new Stopped) })
          if (!reads) ready(answer) else backend.fold { background(chain)(_ => ()); ready(answer) }(_.raced(chain, answer.future))
        })(F.delay(commit(step(Got.Interrupted(demand)) match { case Ask.StopScope(exit) => run.decide(On.Finish(exit)); () ; case _ => () }))) }
      /** A read of an operator: it runs inside of the consumer's pull, and is work of the scope. */
      def inner(): F[Option[A]] = F.delayAsync { val turn = new Turn; val answer = Promise[Option[A]](); var work: Option[Work] = None; var reads = false
        def ended(got: Try[Option[A]]): Unit = commit { arrive(turn, got); work.foreach { w => work = None; run.decide(On.Exited(w, Outcome(Exit.Completed))) } }
        F.guarantee(F.delayAsync {
          commit(step(Got.Begin(new Demand, turn)) match {
            case Ask.Read => reads = true; waiting = r => answer.complete(r.toTry); if (readsAreWork) work = run.decide(On.Enter(Set(id))).collectFirst { case Do.Run(w) => w }
            case Ask.DeliverEnd(_) => answer.success(None); case _ => answer.failure(new Stopped) })
          if (!reads) ready(answer) else F.flatMap(attempt(source(turn))) { got => ended(got); ready(answer) }
        })(F.delay(if (reads) ended(Failure(new Stopped)))) }
      private def arrived(turn: Turn, got: Try[Option[A]]): Unit = commit(arrive(turn, got))
      private def arrive(turn: Turn, got: Try[Option[A]])(using Batch): Unit = got match {
        case Success(None) => if (step(Got.Eof(turn)) == Ask.Retire) run.decide(On.End(id))
        case Success(some) => value = some; step(Got.Value(turn))
        case Failure(e)    => step(Got.Failed(turn, run.tree.cause(e))) match { case Ask.StopScope(exit) => run.decide(On.Finish(if (e.isInstanceOf[Stopped]) Exit.Canceled else exit)); case _ => () } }
      def foreach(consume: A => F[Unit]): F[Unit] = F.flatMap(pull()) { case Some(a) => F.flatMap(run.stepped(uses())(consume(a)))(_ => foreach(consume)); case None => F.unit }
      def fold[R](initial: R)(f: (R, A) => R): F[R] = F.flatMap(pull()) { case Some(a) => F.flatMap(run.stepped(uses())(F.delay(f(initial, a))))(fold(_)(f)); case None => pure(initial) }
    }
  }
}
