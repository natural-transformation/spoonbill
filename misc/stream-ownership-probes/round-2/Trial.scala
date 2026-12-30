package spoonbill.effect.proposal

import java.io.BufferedReader
import java.nio.file.Files as Disk
import scala.collection.mutable
import scala.concurrent.{ExecutionContext, Future, Promise, blocking}
import scala.util.{Failure, Success, Try}
import spoonbill.effect.Effect
import spoonbill.effect.StreamMergeMachine.{Action, Child, OnEnd, Slots}
import ScopeMachine.{Cause, Exit, Id, Outcome, Owner, Work, Command as Do, Event as On}
import PullMachine.{Demand, Turn, Command as Ask, Event as Got, State as Reader}

/** A throwaway interpreter of revision 3 for Future. It implements the proposal's own API types.
  * With ModelText it uses the machines unchanged and follows the text. With ModelPatched it uses 1-model.diff, and a read counts as work.
  * CHOICE marks what the text leaves open and I had to decide.
  */
object Trial {
  private val readsAreWork = Model.patched
  private given ExecutionContext = ExecutionContext.parasitic
  final class Stopped extends Exception("The scope was stopped") { override def fillInStackTrace(): Throwable = this }
  private type Batch = mutable.ArrayBuffer[() => Unit]
  private def batch(using b: Batch): Batch = b
  private def attempt[A](f: => Future[A]): Future[A] = try f catch { case e: Throwable => Future.failed(e) }

  /** "A short shared admission boundary for linked lifetimes": one monitor for a root and everything linked below it. */
  final class Tree(val pool: ExecutionContext) {
    val lock = new Object
    private val causes = new java.util.IdentityHashMap[Throwable, Cause]; private val errors = mutable.Map.empty[Cause, Throwable]
    val reports = mutable.ListBuffer.empty[Throwable]
    def cause(e: Throwable): Cause = causes.computeIfAbsent(e, _ => { val c = new Cause; errors(c) = e; c }) // CHOICE: one cause per Throwable
    def error(c: Cause): Throwable = lock.synchronized(errors(c))
    def report(c: Cause): Unit = reports += errors(c)
    def exit(e: Throwable): ScopeMachine.Abnormal = e match { case _: Stopped => Exit.Canceled; case _ => Exit.Failed(cause(e)) }
    def reason(exit: Exit): Throwable = exit match { case Exit.Failed(c) => error(c); case _ => new Stopped }
    /** One commit. Its effects run outside of the monitor. */
    def commit[A](decision: Batch ?=> A): A = { val effects: Batch = mutable.ArrayBuffer.empty; val a = lock.synchronized(decision(using effects)); effects.foreach(_()); a }
  }

  final class Runtime(pool: ExecutionContext)(using val effect: Effect[Future]) extends StreamRuntime[Future, Effect[Future]] {
    def scoped[R](consume: Scope[Future] => Future[R]): Future[R] = start(consume)._2
    /** For the probes: the root scope and its result. */
    def start[R](consume: Scope[Future] => Future[R]): (Run, Future[R]) = { val run = new Run(new Tree(pool), None); (run, run.body(consume, run.tree.commit(run.entry()))) }
  }

  private final class Handle(val interrupt: () => Future[Unit], val close: () => Future[Unit])
  private final class Opened(val fail: Throwable => Unit) { var signal: Option[() => Future[Unit]] = None }

  final class Run(val tree: Tree, parent: Option[(Run, Work)])(using val effect: Effect[Future]) extends Scope[Future] {
    private[Trial] var state = ScopeMachine.initial(new Owner)
    private val handles = mutable.Map.empty[Id, Handle]; private val openings = mutable.Map.empty[Id, Opened]
    private val readers = mutable.Map.empty[Id, Reading[?]]; private val brackets = mutable.Map.empty[Id, Promise[Unit]]
    private val children = mutable.Map.empty[Work, Run]; private val settled = Promise[Outcome]()
    def released: Future[Outcome] = settled.future
    def reports: List[Throwable] = tree.lock.synchronized(tree.reports.toList)
    private def after(f: => Future[Unit])(event: Option[Cause] => On): Unit = attempt(f).onComplete(r => tree.commit(decide(event(r.failed.toOption.map(tree.cause)))))

    /** One decision of the scope, with all that it touches in this and in linked scopes. */
    private[Trial] def decide(event: On)(using Batch): Set[Do] = {
      val (next, commands) = ScopeMachine.step(state, event)
      state = next
      commands.toList.sortBy { case _: Do.Stopped => 0; case _: Do.Notify => 2; case _ => 1 }.foreach {
        case Do.Stopped(exit) => // "Always apply Stopped to the waiters before publishing Notify"
          readers.values.foreach(_.told(Do.Stopped(exit))); val why = tree.reason(exit)
          openings.values.foreach(o => batch += (() => o.fail(why))); brackets.values.foreach(p => batch += (() => p.tryFailure(why)))
        case Do.StopOpening(id) => val o = openings(id); batch += (() => after(o.signal.fold(Future.unit)(_()))(On.Interrupted(id, _)))
        case Do.Interrupt(id)   => val h = handles(id); batch += (() => after(h.interrupt())(On.Interrupted(id, _)))
        case Do.Release(id)     => val h = handles.remove(id).get; batch += (() => after(h.close())(On.Released(id, _)))
        case Do.Retired(id)     => readers.remove(id).foreach(_.told(Do.Retired(id))); brackets.remove(id).foreach(p => batch += (() => p.trySuccess(())))
        case Do.Cancel(work)    => children(work).decide(On.Finish(Exit.Canceled)) // "Stop reaches all descendants before waiting on any release"
        case Do.Notify(result)  => batch += (() => settled.success(result)); parent.foreach { case (p, work) => p.children -= work; p.decide(Model.childClosed(work, result)) }
        case Do.Report(error)   => tree.report(error)
        case _ => () // Acquire, Admit, Run and Refuse answer the caller
      }
      commands
    }
    private[Trial] def entry()(using Batch): Option[Work] = decide(On.Enter(Set.empty)).collectFirst { case Do.Run(w) => w }

    private[Trial] def body[R](consume: Scope[Future] => Future[R], ticket: Option[Work]): Future[R] = ticket match {
      case None => Future.failed(new Stopped)
      case Some(work) =>
        attempt(consume(this)).transformWith { result =>
          tree.commit(result match {
            case Success(_) => decide(On.Finish(Exit.Completed)); decide(On.Exited(work, Outcome(Exit.Completed)))
            case Failure(e) => decide(On.Exited(work, Outcome(tree.exit(e))))
          })
          released.flatMap {
            case Outcome(Exit.Completed, None)    => Future.fromTry(result)
            case Outcome(Exit.Completed, Some(e)) => Future.failed(tree.error(e))
            case Outcome(exit, _)                 => Future.failed(tree.reason(exit))
          }
        }
    }
    def scoped[R](consume: Scope[Future] => Future[R]): Future[R] = tree.commit {
      entry().map { work => val child = new Run(tree, Some((this, work))); children(work) = child; decide(On.Attached(work)); (child, child.entry()) }
    }.fold(Future.failed(new Stopped)) { case (child, ticket) => child.body(consume, ticket) }
    def use[A, R](stream: Stream[Future, A])(consume: Cursor[Future, A] => Future[R]): Future[R] = scoped(child => child.open(stream).flatMap(consume))
    def requestStop(): Future[Unit]   = { tree.commit(decide(On.Finish(Exit.Canceled))); Future.unit }
    def awaitReleased(): Future[Unit] = released.flatMap(_.cleanupError.fold(Future.unit)(e => Future.failed(tree.error(e))))

    /** Admit first, call later. `uses` are the members that the value may still need. */
    private[Trial] def entered[R](uses: Set[Id])(f: => Future[R])(done: (Work, Try[R]) => Batch ?=> Unit = (w: Work, r: Try[R]) => { decide(On.Exited(w, Outcome(r.fold(tree.exit, _ => Exit.Completed)))); () }): Future[R] =
      tree.commit(decide(On.Enter(uses.filter(ScopeMachine.permits(state, _)))).collectFirst { case Do.Run(w) => w }) match {
        case None => Future.failed(new Stopped)
        case Some(work) => attempt(f).transform { r => tree.commit(done(work, r)); r }
      }

    private def acquire[A](resource: Resource[Future, A], needs: Set[Id] = Set.empty)(live: (Id, A) => Batch ?=> Unit): Future[(Id, A)] = {
      val ready = Promise[(Id, A)]()
      tree.commit(decide(Model.reserve(needs)).head match {
        case Do.Acquire(id) =>
          val opened = new Opened(e => ready.tryFailure(e)); openings(id) = opened; var handed = false
          val opening = new Opening[Future, A] {
            def onStop(signal: => Future[Unit]) = tree.commit { if (ScopeMachine.accepting(state) && openings.contains(id)) { opened.signal = Some(() => signal); Future.unit } else Future.failed(new Stopped) }
            def acquire(create: => Future[A])(rollback: A => Future[Unit]) =
              if (!tree.commit(ScopeMachine.accepting(state) && !handed)) Future.failed(new Stopped) // CHOICE: nothing is created after the stop, or twice
              else attempt(create).map { a => tree.commit {
                handed = true; openings -= id; handles(id) = new Handle(() => resource.interrupt(a), () => resource.close(a))
                if (decide(On.Acquired(id)).contains(Do.Admit(id))) { live(id, a); batch += (() => ready.trySuccess((id, a))) }
              } }
          }
          batch += (() => attempt(resource.open(opening)).onComplete { end => tree.commit(if (!handed) { // CHOICE: success without a handle is a failure
            val e = end.failed.getOrElse(new IllegalStateException("The opening ended without a handle")); openings -= id; decide(On.Aborted(id, tree.exit(e))); batch += (() => ready.tryFailure(e)) }) })
        case _ => batch += (() => ready.tryFailure(new Stopped))
      })
      ready.future
    }
    def useResource[A, R](resource: Resource[Future, A])(consume: A => Future[R]): Future[R] =
      acquire(resource)((_, _) => ()).flatMap { case (id, a) =>
        val gone = Promise[Unit]()
        entered(Set(id))(consume(a)) { (work, r) => r match { // "commit End(sink) and the callback's Exited together"
          case Success(_) => brackets(id) = gone; decide(On.End(id)); decide(On.Exited(work, Outcome(Exit.Completed))); if (!ScopeMachine.accepting(state)) batch += (() => gone.tryFailure(new Stopped))
          case Failure(e) => gone.tryFailure(e); decide(On.Exited(work, Outcome(tree.exit(e))))
        } }.flatMap(r => gone.future.map(_ => r))
      }

    def open[A](stream: Stream[Future, A]): Future[Cursor[Future, A]] = { // the cursor of a whole plan is a member without a handle of its own
      var node: Node[A] = null
      val whole = Resource[Future, Reading[A]](o => o.acquire(start(stream, Set.empty).map { n => node = n; null })(_ => Future.unit), _ => Future.unit, _ => Future.unit)
      acquire(whole) { (id, _) => readers(id) = new Reading(this, id, _ => node.read(), () => node.uses + id) }.map { case (id, _) => tree.lock.synchronized(readers.get(id)).fold(throw new Stopped)(_.asInstanceOf[Cursor[Future, A]]) }
    }

    // ---- the plan. All leaves are members of this one scope, no operator has a scope of its own.
    // `within` are the sessions around this part of the plan (only with 1-model.diff).
    private def start[A](plan: Stream[Future, A], within: Set[Id]): Future[Node[A]] = plan match {
      case Stream.Values(items)   => val rest = items.iterator; Future.successful(new Node[A] { def read() = Future.successful(rest.nextOption()); def uses = within })
      case Stream.Lines(path)     => leaf(Resource[Future, Input[Future, A]](_.acquire(Future(blocking { val r = Disk.newBufferedReader(path); (if (readsAreWork) new PlainFile(r, tree.pool) else new FileInput(r, tree.pool)).asInstanceOf[Input[Future, A]] })(tree.pool))(_.close()), _.interrupt(), _.close()), within)
      case Stream.Source(input)   => leaf(input, within)
      case s if Model.session(s).nonEmpty => val (resource, inner) = Model.session(s).get
        acquire(resource, within)((_, _) => ()).flatMap { case (id, value) => start(inner(value).asInstanceOf[Stream[Future, A]], within + id).map { in => new Node[A] {
          def uses = in.uses + id
          def read() = in.read().flatMap { case None => val gone = Promise[Unit](); tree.commit { brackets(id) = gone; decide(On.End(id)); if (!ScopeMachine.accepting(state)) batch += (() => gone.tryFailure(new Stopped)) }; gone.future.map(_ => None); case some => Future.successful(some) } } } }
      case Stream.Claim(offer)    => claim(offer.asInstanceOf[Offer[A]])
      case Stream.Dequeue(queue)  => dequeue(queue.asInstanceOf[Mailbox[A]])
      case Stream.Subscription(_) => Future.failed(new UnsupportedOperationException("not in the trial"))
      case t: Stream.Transform[Future, x, A] => start(t.input, within).map(in => new Node[A] { def read() = in.read().map(_.map(t.f)); def uses = in.uses })
      case e: Stream.Evaluate[Future, x, A] => start(e.input, within).map(in => new Node[A] {
          def read() = in.read().flatMap { case Some(v) => entered(in.uses)(e.f(v))().map(Some(_)); case None => Future.successful(None) }; def uses = in.uses
        })
      case a: Stream.Append[Future, A] => val joined = new Joined[A](within); joined.descend(a).map(_ => joined)
      case m: Stream.Interleave[Future, x, A] => start(m.input, within).map(outer => new Merge(outer, m.width.value, m.child, within))
    }
    private def node[A](id: Id, within: Set[Id] = Set.empty): Node[A] = { val reader = readers(id).asInstanceOf[Reading[A]]; new Node[A] { def read() = reader.pull(); def uses = within + id } }
    private def leaf[A](input: Resource[Future, Input[Future, A]], within: Set[Id]): Future[Node[A]] =
      acquire(input, within)((id, in) => readers(id) = new Reading[A](this, id, _ => in.read(), () => Set(id), physical = readsAreWork)).map { case (id, _) => tree.lock.synchronized(if (readers.contains(id)) node(id, within) else throw new Stopped) }
    private def claim[A](offer: Offer[A]): Future[Node[A]] = tree.commit(offer.synchronized {
      OfferMachine.claim(offer.state, state) match {
        case (bound, reserved, Some(id)) =>
          offer.state = bound; state = reserved; handles(id) = new Handle(() => offer.input.interrupt(), () => offer.input.close()); decide(On.Acquired(id))
          readers(id) = new Reading[A](this, id, _ => offer.input.read(), () => Set(id)); Future.successful(node[A](id))
        case _ => Future.failed(if (ScopeMachine.accepting(state)) new IllegalStateException("The input was already claimed") else new Stopped) // CHOICE: None has two reasons
      }
    })
    private def dequeue[A](queue: Mailbox[A]): Future[Node[A]] = queue.synchronized(tree.commit(decide(Model.reserve(Set.empty)).head match { // order of the monitors: queue, then tree
      case Do.Acquire(id) =>
        val acquired = ScopeMachine.step(state, On.Acquired(id))._1
        QueueReadMachine.attach(queue.reader, acquired, id) match {
          case Some(attached) =>
            queue.reader = attached; decide(On.Acquired(id)); def detach() = { queue.synchronized { queue.reader = QueueReadMachine.detach(queue.reader, id) }; Future.unit }
            handles(id) = new Handle(() => detach(), () => detach()); val reading = new Reading[A](this, id, turn => queue.take(this, readers(id).asInstanceOf[Reading[A]], turn), () => Set(id)); readers(id) = reading; Future.successful(node[A](id))
          case None => val e = new IllegalStateException("The queue has a reader"); decide(On.Aborted(id, tree.exit(e))); Future.failed(e)
        }
      case _ => Future.failed(new Stopped)
    }))

    private final class Joined[A](within: Set[Id]) extends Node[A] { // one flat stack for any nesting of ++
      private var current: Node[A] = null; private var rest = List.empty[() => Stream[Future, A]]
      def uses = current.uses
      def descend(plan: Stream[Future, A]): Future[Unit] = { var p = plan; var going = true
        while (going) p match { case a: Stream.Append[Future, A] => rest ::= a.later; p = a.first; case _ => going = false }; start(p, within).map(n => current = n) }
      def read(): Future[Option[A]] = current.read().flatMap {
        case None if rest.nonEmpty => val next = rest.head; rest = rest.tail; attempt(descend(next())).flatMap(_ => read())
        case other => Future.successful(other) }
    }
    private final class Merge[X, A](outer: Node[X], width: Int, child: X => Stream[Future, A], within: Set[Id]) extends Node[A] {
      private var slots = Slots(width); private var turn = 0; private val live = new Array[Node[A]](width); private var last = Set.empty[Id]
      def uses = last ++ outer.uses // CHOICE: a value may need its child and the outer value it came from
      def read(): Future[Option[A]] = if (slots.finished) Future.successful(None) else {
        val slot = slots.select(turn); turn = slots.following(slot); slots.action(slot) match { case Action.Fill => fill(slot); case Action.Read => from(slot, Child.Existing) } }
      private def fill(slot: Int): Future[Option[A]] = outer.read().flatMap {
        case Some(x) => start(child(x), within).flatMap { n => live(slot) = n; slots = slots.opened(slot); from(slot, Child.NewlyOpened) }
        case None    => slots = slots.exhausted; read() }
      private def from(slot: Int, kind: Child): Future[Option[A]] = live(slot).read().flatMap {
        case value @ Some(_) => last = live(slot).uses; Future.successful(value)
        case None => val (next, action) = slots.retired(slot, kind); slots = next; live(slot) = null; action match { case OnEnd.Refill => fill(slot); case OnEnd.Advance => read() } }
    }
  }
  private trait Node[A] { def read(): Future[Option[A]]; def uses: Set[Id] }

  /** A cursor: the PullMachine and the promise of its one demand. A `physical` read is work of the scope: its source is closed only after it. */
  final class Reading[A](run: Run, id: Id, source: Turn => Future[Option[A]], uses: () => Set[Id], physical: Boolean = false) extends Cursor[Future, A] {
    import run.tree.commit
    private[Trial] var state: Reader = Reader.Idle; private var waiting: Promise[Option[A]] = null; private var value: Option[A] = None
    private def step(event: Got)(using Batch): Ask = { val (next, command) = PullMachine.step(run.state, id, state, event); state = next; answer(command); command }
    private[Trial] def told(command: Do)(using Batch): Unit = { val (next, reply) = PullMachine.onScope(id, state, command); state = next; answer(reply) }
    private def answer(command: Ask)(using Batch): Unit = command match {
      case Ask.Deliver(_) => val v = value; value = None; settle(Success(v))
      case Ask.DeliverEnd(_) if waiting != null => settle(Success(None))
      case Ask.Settle(_, why) => settle(Failure(run.tree.reason(why)))
      case _ => () }
    private def settle(result: Try[Option[A]])(using Batch): Unit = { val p = waiting; waiting = null; batch += (() => p.complete(result)) }
    /** The queue has already decided to hand this value over, in the same commit. */
    private[Trial] def handed(next: Reader, a: A)(using Batch): Unit = { state = next; settle(Success(Some(a))) }

    def pull(): Future[Option[A]] = { val p = Promise[Option[A]](); val turn = new Turn
      commit(step(Got.Begin(new Demand, turn)) match {
        case Ask.Read => waiting = p; val work = if (physical) run.decide(On.Enter(Set(id))).collectFirst { case Do.Run(w) => w } else None
          batch += (() => attempt(source(turn)).onComplete(got => commit { arrived(turn, got); work.foreach(w => run.decide(On.Exited(w, Outcome(Exit.Completed)))) }))
        case Ask.Busy => batch += (() => p.failure(new IllegalStateException("One read at a time")))
        case Ask.DeliverEnd(_) => batch += (() => p.success(None))
        case _ => batch += (() => p.failure(new Stopped)) }); p.future }
    private def arrived(turn: Turn, got: Try[Option[A]])(using Batch): Unit = got match {
      case Success(None) => if (step(Got.Eof(turn)) == Ask.Retire) { run.decide(On.End(id)); () }
      case Success(some) => value = some; step(Got.Value(turn)); ()
      case Failure(e)    => step(Got.Failed(turn, run.tree.cause(e))) match { case Ask.StopScope(exit) => run.decide(On.Finish(exit)); () ; case _ => () } }
    // "Track consumer steps": each step is work that uses the input
    def foreach(consume: A => Future[Unit]): Future[Unit] = pull().flatMap { case Some(a) => run.entered(uses())(consume(a))().flatMap(_ => foreach(consume)); case None => Future.unit }
    def fold[R](initial: R)(f: (R, A) => R): Future[R] = pull().flatMap { case Some(a) => run.entered(uses())(Future.successful(f(initial, a)))().flatMap(fold(_)(f)); case None => Future.successful(initial) }
  }

  /** A live input that can be claimed once. The API has no way to make one, so the trial has its own. */
  final class Offer[A](val input: Input[Future, A]) extends OneShot[Future, A] {
    private[Trial] var state: OfferMachine.State = OfferMachine.State.Available
    def withdraw(): Future[Unit] = synchronized { val (next, command) = OfferMachine.step(state, OfferMachine.Event.Withdraw); state = next; command } match { case OfferMachine.Command.Release => input.close(); case _ => Future.unit }
  }
  /** A queue with one reader at a time. */
  final class Mailbox[A] extends Queue[Future, A] {
    private[Trial] var reader: QueueReadMachine.State = QueueReadMachine.State.Free
    private var values = Vector.empty[A]; private var from: (Run, Reading[A]) = null
    def size: Int = synchronized(values.size); def waiting: Boolean = synchronized(reader.isInstanceOf[QueueReadMachine.State.Waiting])
    private def pass()(using Batch): Boolean = values.nonEmpty && from != null && QueueReadMachine.take(reader, from._1.state, from._2.state).exists { h => reader = h.queue; val v = values.head; values = values.tail; from._2.handed(h.cursor, v); true }
    def offer(a: A): String = synchronized { values :+= a; if (from == null) "it stays in the queue" else if (from._1.tree.commit(pass())) "a reader took it" else "it stays in the queue" }
    private[Trial] def take(run: Run, reading: Reading[A], turn: Turn): Future[Option[A]] = synchronized { from = (run, reading)
      run.tree.commit { QueueReadMachine.register(reader, run.state, reading.state, turn).foreach { next => reader = next; pass() } }; Future.never } // the handoff answers
  }
  /** A file without any protection of its own. The scope never closes it during a read. */
  final class PlainFile(reader: BufferedReader, pool: ExecutionContext) extends Input[Future, String] {
    def read() = Future(Option(blocking(reader.readLine())))(pool); def interrupt() = Future.unit; def close() = Future(blocking(reader.close()))(pool)
  }
  /** The proposal's FileReadMachine. */
  final class FileInput(reader: BufferedReader, pool: ExecutionContext) extends Input[Future, String] {
    import FileReadMachine.{Command, Event, State, Ticket}
    private var state: State = State.Idle; private val closed = Promise[Unit]()
    private def send(event: Event): Command = { val command = synchronized { val (next, c) = FileReadMachine.step(state, event); state = next; c }; act(command); command }
    private def act(command: Command): Unit = command match {
      case Command.Close => Future(blocking(reader.close()))(pool).onComplete { r => failure = r.failed.toOption; send(Event.CloseSettled(failure.map(_ => new Cause))) }
      case Command.Acknowledge(_) => failure.fold(closed.success(()))(closed.failure)
      case _ => () }
    @volatile private var failure: Option[Throwable] = None
    def read() = { val ticket = new Ticket; Future { if (send(Event.Begin(ticket)) != Command.Read) throw new Stopped; try Option(blocking(reader.readLine())) finally send(Event.Exited(ticket)) }(pool) }
    def interrupt() = { send(Event.Interrupt); Future.unit }
    def close() = { send(Event.Release); closed.future }
  }
}
