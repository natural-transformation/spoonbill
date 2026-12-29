package spoonbill.effect.proposal

import java.nio.file.{Files as Disk, Path}
import scala.collection.mutable
import scala.concurrent.{ExecutionContext, Future, Promise}
import scala.util.{Failure, Success, Try}
import spoonbill.effect.Effect
import spoonbill.effect.StreamMergeMachine.{Action, Child, OnEnd, Slots}
import ScopeMachine.{Abnormal, Cause, Exit, Id, Outcome, Owner, Role, Work, Command as Do, Event as On}
import PullMachine.{Demand, StepDemand, Turn, Command as Ask, Event as Got, State as Reader}
import TaskMachine.{Command as Act, Event as Fact, State as Job}

/** How the trial reads the text.
  * @param plans every opened plan and every offer has a scope of its own, linked below the scope that asked. Its failure goes to whoever waits for it.
  * @param inner a step also enters the inner scopes that its value came from.
  * @param inline a read or a callback runs in the fiber of its consumer. Only the consumer of a scope is a worker of its own.
  */
final case class Rules(name: String, plans: Boolean, inner: Boolean, inline: Boolean)
object Rules { val text = Rules("as written", false, false, false); val mine = Rules("with my changes", true, true, false) }

/** A backend that can also run a task in the fiber of its caller. */
trait Inline[F[_]] { def inline[A](task: => F[Unit], answer: => F[A])(exited: TaskExit => Unit): F[A] }

/** What a probe can see of a running scope. */
trait Watch { def stop(): Unit; def over: Option[Outcome]; def whenOver(f: () => Unit): Unit; def summary: String }

/** A throwaway interpreter of revision 4 for any effect. It uses the machines unchanged, the API types and the StreamBackend of the proposal.
  * CHOICE marks what the text leaves open and I had to decide. Hubs, sort, buffer and decoders are missing.
  */
final class Trial(rules: Rules) extends StreamInterpreter {
  private type Batch = mutable.ArrayBuffer[() => Unit]
  private type Then = Batch => Unit
  private val nothing: Then = _ => ()
  private def batch(using b: Batch): Batch = b
  private val lock = new Object // CHOICE: one admission boundary for everything, because a claim can link two trees
  /** One commit. Its effects run outside of the monitor. */
  private def commit[A](decision: Batch ?=> A): A = {
    val effects: Batch = mutable.ArrayBuffer.empty; val a = lock.synchronized(decision(using effects)); var i = 0; while (i < effects.length) { effects(i)(); i += 1 }; a }
  val reports = new java.util.concurrent.ConcurrentLinkedQueue[Throwable]
  val trace = if (sys.env.contains("SHOW")) new java.util.concurrent.ConcurrentLinkedQueue[String] else null
  private def note(s: => String): Unit = if (trace != null) { trace.add(s); () }

  private[proposal] def scoped[F[_], R](runtime: StreamRuntime[F])(consume: Scope[F] => F[R]): F[R] = engine(runtime).root(_ => ())(consume)
  def engine[F[_]](runtime: StreamRuntime[F]): Engine[F] = new Engine(runtime)

  final class Engine[F[_]](rt: StreamRuntime[F]) {
    private val F: Effect[F] = rt.effect
    private val strict = F.unit.isInstanceOf[Future[?]]
    private def attempt[A](f: => F[A]): F[Try[A]] = F.recover(F.map(F.delayAsync(f))(a => Success(a): Try[A])) { case e => Failure(e) }
    private def await[A](p: Promise[A]): F[A] = p.future.value match { case Some(t) => F.fromTry(t); case None => F.promise(cb => p.future.onComplete(t => cb(t.toEither))(using ExecutionContext.parasitic)) }
    private def canceled[A]: F[A] = F.fail(new StreamCanceled)
    /** Tell a failure only after `closing`. If the one who waits is interrupted meanwhile, report it. */
    private def passOn[A](e: Throwable, closing: F[Unit]): F[A] = F.delayAsync { var passed = false
      F.flatMap(F.guarantee(F.map(closing)(_ => passed = true))(F.delay(if (!passed && !e.isInstanceOf[StreamCanceled]) { reports.add(e); () })))(_ => F.fail(e)) }

    /** Signals and releases run in the context of the fiber that called `scoped`, each in a fiber of its own. A Future has no context: there they start at once. */
    private final class Driver {
      private val todo = mutable.Queue.empty[() => F[Unit]]; private var bell = Promise[Unit](); private var over = false
      private def ring(change: => Unit): Unit = { val b = synchronized { change; val b = bell; bell = Promise[Unit](); b }; b.trySuccess(()); () }
      def put(effect: () => F[Unit]): Unit = if (strict) { effect(); () } else ring(todo.enqueue(effect))
      def wake(): Unit = ring(()); def close(): Unit = ring { over = true }
      /** Until the scope is over, or `enough`. An interruption loses nothing that was taken. */
      def loop(enough: => Boolean): F[Unit] = if (strict) F.unit else F.flatMap(F.uncancelable(F.delayAsync {
        val (wait, all, end) = synchronized { (bell, todo.dequeueAll(_ => true).toList, over) }
        F.map(all.foldLeft(F.unit)((before, f) => F.flatMap(before)(_ => F.map(F.start(f())(using ExecutionContext.global))(_ => ()))))(_ => (wait, end)) })) { case (wait, end) => if (end || enough) F.unit else F.flatMap(await(wait))(_ => loop(enough)) }
    }

    /** TaskMachine and its answer. `finished` discharges the ticket, in the commit of the worker's exit. */
    private final class Task[B](run: Run, finished: Exit => Then) {
      private var job: Job = Job.Starting; private val reply = Promise[B](); private var value: Try[B] = null
      def tell(event: Fact)(using Batch): Boolean = { val (next, commands) = TaskMachine.step(job, event); job = next
        commands.foreach { case Act.Settle(r) => val result = r match { case Exit.Completed => value; case other => Failure(run.reason(other)) }; batch += (() => { reply.tryComplete(result); () }); case Act.Finished(r) => finished(r)(batch); case _ => () }
        commands(Act.Run) }
      def answered(result: Try[B])(using Batch): Unit = { value = result; tell(Fact.Answer(result.fold(run.exit, _ => Exit.Completed))); () }
      def settled: Boolean = reply.isCompleted
      private var taken = false
      def result: F[B] = F.flatMap(attempt(await(reply)))(r => F.delayAsync { taken = true; F.fromTry(r) })
      /** "Report any otherwise unobserved failure": the one who waited was interrupted. */
      def unheard(): Unit = if (!taken) reply.future.value.foreach { case Failure(e) if !e.isInstanceOf[StreamCanceled] => reports.add(e); () ; case _ => () }
      /** The scope has admitted this worker. `exited` is the only way to discharge its ticket. */
      def perform[A](task: => F[A], answer: => F[B] = result, inline: Boolean = rules.inline)(ended: Option[A] => Then): F[B] = {
        var got: Option[A] = None
        def worker: F[Unit] = F.delayAsync(if (commit(tell(Fact.Enter))) F.map(task)(a => got = Some(a)) else F.unit)
        def exited(how: TaskExit): Unit = commit { how match { case TaskExit.Rejected(e) => tell(Fact.Rejected(run.abnormal(run.exit(e)))); case TaskExit.Completed => tell(Fact.Exited(Exit.Completed)); case TaskExit.Canceled => tell(Fact.Exited(Exit.Canceled)); case TaskExit.Failed(e) => tell(Fact.Exited(run.exit(e))) }; ended(got)(batch) }
        rt.backend match { case b: Inline[F @unchecked] if inline => b.inline(worker, answer)(exited); case b => b.run(worker, answer)(exited) } }
    }

    private final class Handle(val interrupt: () => F[Unit], val close: () => F[Unit])
    private type Uses = List[(Run, Set[Id])]
    private trait Node[A] { def read(): F[Option[A]]; /** What the last value may still use, scope by scope. */ def uses: Uses }
    private def merged(a: Uses, b: Uses): Uses = b.foldLeft(a) { case (all, (run, ids)) => all.indexWhere(_._1 eq run) match { case -1 => all :+ (run, ids); case i => all.updated(i, (run, all(i)._2 ++ ids)) } }

    def root[R](publish: Scope[F] & Watch => Unit)(consume: Scope[F] => F[R]): F[R] = F.delayAsync { val run = new Run(null); run.consumer(consume)(() => { publish(run.view); true }) }

    private final class Run(shared: Driver) extends LiveScope[F] with Watch {
      val runtime = rt; val driver: Driver = if (shared == null) new Driver else shared
      def view: Scope[F] & Watch = this
      var state = ScopeMachine.initial(new Owner); var parents = List.empty[(Run, Work)]
      val handles = mutable.Map.empty[Id, Handle]; private val hooks = mutable.Map.empty[Id, () => F[Unit]]
      val readers = mutable.LinkedHashMap.empty[Id, Seat[?]]; private val retiring = mutable.Map.empty[Id, Then]; private val told = mutable.LinkedHashMap.empty[Object, Exit => Then]
      private val cancels = mutable.Map.empty[Work, Then]; private val results = mutable.Map.empty[Work, Outcome => Then]; private val errors = mutable.Map.empty[Cause, Throwable]
      private var offers = List.empty[Offer[?]]; private val end = Promise[Outcome]()
      val lent = mutable.Set.empty[Work] // links to a transfer. Its result is told to the receiver, not here
      private var why: Exit = Exit.Canceled
      /** A failure from an inner scope that comes after this scope has stopped for another reason. */
      def late(e: Throwable): Unit = if (!e.isInstanceOf[StreamCanceled] && why != exit(e) && !reports.contains(e)) { reports.add(e); () }
      // for the probes
      def stop(): Unit = { commit(decide(On.Finish(Exit.Canceled))); () }
      def over: Option[Outcome] = end.future.value.map(_.get); def whenOver(f: () => Unit): Unit = end.future.onComplete(_ => f())(using ExecutionContext.parasitic)
      def summary: String = lock.synchronized(s"$state")

      /** CHOICE: a failure is the same occurrence as one that this scope knows if it is the same object. The text says only how not to do it. */
      def cause(e: Throwable): Cause = lock.synchronized(errors.collectFirst { case (c, x) if x eq e => c }.getOrElse { val c = new Cause; errors(c) = e; c })
      def exit(e: Throwable): Exit = e match { case _: StreamCanceled => Exit.Canceled; case _ => Exit.Failed(cause(e)) }
      def abnormal(e: Exit): Abnormal = e match { case f: Exit.Failed => f; case _ => Exit.Canceled }
      def reason(e: Exit): Throwable = e match { case Exit.Failed(c) => lock.synchronized(errors(c)); case _ => new StreamCanceled }

      /** Run an effect of a decision, outside of the commit, and tell the scope how it went. */
      private def after(f: => F[Unit])(event: Option[Cause] => On)(using Batch): Unit = batch += (() => driver.put(() => F.map(attempt(f))(r => { commit(decide(event(r.failed.toOption.map(cause)))); () })))
      def decide(event: On)(using Batch): Set[Do] = { val (next, commands) = ScopeMachine.step(state, event); state = next; note(s"${name} $event -> ${commands.mkString(", ")}"); dispatch(commands); commands }
      private lazy val name: String = s"[${System.identityHashCode(this).toHexString.takeRight(3)}${parents.map(p => "<" + p._1.name).mkString}]"
      def dispatch(commands: Set[Do])(using Batch): Unit = commands.toList.sortBy { case _: Do.Stopped => 0; case _: Do.Notify => 2; case _ => 1 }.foreach {
        case Do.Stopped(exit)   => why = exit; readers.values.toList.foreach(_.told(Do.Stopped(exit))); told.values.toList.foreach(_(exit)(batch)); offers.foreach(_.withdraw()); offers = Nil
        case Do.StopOpening(id) => after(hooks.get(id).fold(F.unit)(_()))(On.Interrupted(id, _))
        case Do.Interrupt(id)   => val h = handles.get(id); after(h.fold(F.unit)(_.interrupt()))(On.Interrupted(id, _))
        case Do.Release(id)     => handles.remove(id) match { case Some(h) => after(h.close())(On.Released(id, _)); case None => decide(On.Released(id, None)) } // CHOICE: a member whose handle was given away
        case Do.Retired(id)     => readers.remove(id).foreach(_.told(Do.Retired(id))); retiring.remove(id).foreach(_(batch))
        case Do.Cancel(work)    => cancels.get(work).foreach(_(batch))
        case Do.ChildResult(work, result) => results.remove(work).foreach(_(result)(batch))
        case Do.Notify(result)  => batch += (() => end.trySuccess(result)); if (shared == null) batch += (() => driver.close())
          parents.foreach { case (p, work) => def own(c: Cause) = p.cause(errors(c)); val seen = Outcome(result.exit match { case Exit.Failed(c) => Exit.Failed(own(c)); case e => e }, result.cleanupError.map(own)); p.leave(work, if (work.role == Role.Child && !(rules.plans && p.lent(work))) seen else Outcome(Exit.Completed)) }
        case Do.Report(c)       => reports.add(errors(c))
        case _ => () } // Acquire, Admit, Run and Refuse answer the caller
      def attach(work: Work)(cancel: Then)(using Batch): Unit = { cancels(work) = cancel; decide(On.Attached(work)); () }
      def ticket(event: On)(cancel: Then)(using Batch): Option[Work] = decide(event).collectFirst { case Do.Run(w) => attach(w)(cancel); w }
      def leave(work: Work, result: Outcome)(using Batch): Unit = { cancels -= work; decide(On.Exited(work, result)); () }

      /** "Refuse the entire request if any dependency is stale." As written a step can name only members of its own scope. */
      def enter(uses: Uses, own: Set[Id] => On = On.Enter(_))(cancel: Then)(using Batch): Option[List[(Run, Work)]] = {
        val (here, others) = uses.partition(_._1 eq this); val ids = here.flatMap(_._2).toSet; val rest = if (rules.inner) others else Nil
        if (!((this, ids) :: rest).forall { case (r, ids) => ScopeMachine.accepting(r.state) && ids.forall(ScopeMachine.permits(r.state, _)) }) None
        else ticket(own(ids))(cancel).map(w => (this, w) :: rest.map { case (r, ids) => (r, r.ticket(On.Enter(ids))(nothing).get) }) }
      def left(tickets: List[(Run, Work)], exit: Exit)(using Batch): Unit = tickets.foreach { case (r, w) => r.leave(w, Outcome(if (r eq this) exit else Exit.Completed)) }

      // ---- what an application can call
      def scoped[R](consume: Scope[F] => F[R]): F[R] = linked(Nil)(consume)
      def linked[R](uses: Uses)(consume: Run => F[R]): F[R] = F.delayAsync { val child = new Run(null)
        child.consumer(consume)(() => commit { enter(uses, On.LinkChild(_))(b => { child.decide(On.Finish(Exit.Canceled))(using b); () }) match { case Some(ws) => child.parents = ws; true; case None => false } }) }

      /** The consumer of this scope is a worker of its own. The calling fiber waits, and carries out the signals and releases meanwhile.
        * The finalizer is registered first, then the parent is asked. */
      def consumer[R](consume: Run => F[R])(link: () => Boolean): F[R] = {
        var work: Work = null; var entered = false; var got: Option[R] = None; var heard = false
        val job = new Task[R](this, exit => b => if (work != null) { given Batch = b; leave(work, Outcome(exit)); if (exit == Exit.Completed) decide(On.Finish(Exit.Completed)); () }) // CHOICE: in this order. The other way round the scope cancels its own consumer
        def rest: F[Unit] = if (strict) F.map(await(end))(_ => ()) else driver.loop(false)
        F.guarantee(F.delayAsync {
          entered = link(); if (!entered) canceled else {
            commit { work = ticket(On.Enter(Set.empty))(b => { job.tell(Fact.Stop)(using b); b += (() => driver.wake()) }).orNull }
            if (work == null) F.flatMap(rest)(_ => canceled) else {
              whenOver(() => commit(job.answered(got.fold(Failure(new StreamCanceled))(Success(_)))))
              F.flatMap(attempt(job.perform(consume(this), F.flatMap(driver.loop(job.settled))(_ => job.result), inline = false)(r => _ => got = r)))(_ => F.flatMap(rest)(_ => F.delayAsync { heard = true; over.get match {
                case Outcome(Exit.Completed, None)    => F.pure(got.get)
                case Outcome(Exit.Completed, Some(c)) => F.fail(reason(Exit.Failed(c)))
                case Outcome(exit, _)                 => F.fail(reason(exit)) } })) } }
        })(F.delayAsync(if (!entered || heard) F.unit else { commit { decide(On.Finish(Exit.Canceled)); job.tell(Fact.Stop) }; F.map(rest)(_ => over.get.exit match { case f: Exit.Failed => reports.add(reason(f)); () ; case _ => () }) })) }
      def requestStop(): F[Unit]   = F.delay(stop())
      def awaitReleased(): F[Unit] = F.flatMap(await(end))(_.cleanupError.fold(F.unit)(c => F.fail(reason(Exit.Failed(c)))))

      /** A callback that yields a value: admitted first, called later. */
      def callback[A](uses: Uses)(f: => F[A]): F[A] = F.delayAsync {
        var tickets: List[(Run, Work)] = Nil; val job = new Task[A](this, exit => b => left(tickets, exit)(using b))
        F.guarantee(F.delayAsync { commit { tickets = enter(uses)(b => { job.tell(Fact.Stop)(using b); () }).getOrElse(Nil) }
          if (tickets.isEmpty) canceled else job.perform(f)(a => b => a.foreach(x => job.answered(Success(x))(using b)))
        })(F.delay { commit { if (tickets.nonEmpty) job.tell(Fact.Stop); () }; job.unheard() }) }
      /** "Track synchronous callbacks that can touch a resource, including plan construction." */
      def tracked[A](uses: Uses)(f: => A): F[A] = if (uses.forall(_._2.isEmpty)) F.delay(f) else F.delay { val tickets = commit(enter(uses)(nothing)).getOrElse(throw new StreamCanceled)
        val r = Try(f); commit(left(tickets, r.fold(exit, _ => Exit.Completed))); r.get }

      /** OpeningMachine: reserve, run the factory, take custody of the handle, publish it. */
      def acquire[A](resource: Resource[F, A])(live: (Id, A) => Then): F[(Id, A)] = F.delayAsync {
        var id: Id = null; var opening: OpeningMachine.State = OpeningMachine.State.Ready; var value: Option[A] = None; val invalid = new Cause; val key = new Object
        lazy val job: Task[(Id, A)] = new Task[(Id, A)](this, exit => b => { step(OpeningMachine.Event.Returned(exit))(using b); () })
        def step(event: OpeningMachine.Event)(using Batch): OpeningMachine.Command = { val (next, command) = OpeningMachine.step(state, id, invalid, opening, event); opening = next
          command match { case OpeningMachine.Command.Resolve(result, second) => hooks -= id; second.foreach(c => reports.add(errors(c)))
              if (decide(result).contains(Do.Admit(id))) { told -= key; live(id, value.get)(batch); job.answered(Success((id, value.get))) } else told -= key
            case _ => () }; command }
        val reservation = new Reservation[F, A] {
          def onStop(signal: => F[Unit]) = F.delayAsync(if (commit { val may = ScopeMachine.canAcquire(state, id) && !hooks.contains(id); if (may) hooks(id) = () => signal; may }) F.unit else canceled)
          def acquire(create: => F[A])(rollback: A => F[Unit]) = F.delayAsync { var why: Abnormal = Exit.Canceled; var begun = false // first the finalizer, then Begin. An interrupted `create` has to be told as well
            F.guarantee(F.delayAsync { commit { begun = step(OpeningMachine.Event.Begin) == OpeningMachine.Command.Create }
              if (!begun) canceled else F.recoverF(rt.backend.handoff(create)(a => commit { value = Some(a); handles(id) = new Handle(() => resource.interrupt(a), () => resource.close(a)); step(OpeningMachine.Event.Deposited); () }, rollback)) {
                case e => F.delayAsync { why = abnormal(exit(e)); F.fail(e) } }
            })(F.delay(commit { if (begun && value.isEmpty) step(OpeningMachine.Event.Failed(why, None)); () })) } }
        F.guarantee(F.delayAsync {
          commit { errors(invalid) = new IllegalStateException("The opening ended without a handle")
            decide(On.Reserve).foreach { case Do.Acquire(i) => id = i; told(key) = exit => b => { job.tell(Fact.Answer(abnormal(exit)))(using b); () }; case _ => () } }
          if (id == null) canceled else job.perform(resource.open(reservation))(_ => nothing)
        })(F.delay { commit { if (id != null && ScopeMachine.canAcquire(state, id)) decide(On.Finish(Exit.Canceled)); () }; job.unheard() }) } // CHOICE: the model cannot stop one opening, only its scope

      def useResource[A, R](resource: Resource[F, A])(consume: A => F[R]): F[R] = linked(Nil) { child =>
        F.flatMap(child.acquire(resource)((_, _) => nothing)) { case (id, a) => F.flatMap(child.callback(List((child, Set(id))))(consume(a)))(r => F.map(child.retire(id))(_ => r)) } }
      def retire(id: Id): F[Unit] = F.delayAsync { val gone = Promise[Unit](); val key = new Object
        commit { if (!ScopeMachine.permits(state, id)) gone.tryFailure(new StreamCanceled) else {
          retiring(id) = b => { told -= key; b += (() => gone.trySuccess(())) }; told(key) = exit => b => b += (() => gone.tryFailure(reason(abnormal(exit)))); decide(On.End(id)) }; () }; await(gone) }
      def use[A, R](stream: Stream[F, A])(consume: Cursor[F, A] => F[R]): F[R] = linked(Nil)(child => F.flatMap(child.open(stream))(consume))

      /** A scope below this one that has no consumer: for a plan, a session or an offer. */
      private def branch(uses: Set[Id]): Option[Run] = commit { val child = new Run(driver); ticket(On.LinkChild(uses))(b => { child.decide(On.Finish(Exit.Canceled))(using b); () }).map { w => child.parents = List((this, w)); child } }
      private def branched[A](uses: Set[Id])(f: Run => F[A]): F[A] = F.delayAsync(branch(uses).fold(canceled[A]) { child => var done = false
        F.guarantee(F.recoverF(F.map(F.delayAsync(f(child))) { a => done = true; a }) { case e => passOn(e, F.map(child.finished(Exit.Canceled))(_ => ())) })(F.delay { if (!done) child.stop() }) })
      def finished(exit: Exit): F[Outcome] = F.delayAsync { commit(decide(On.Finish(exit))); await(end) }
      def open[A](stream: Stream[F, A]): F[Cursor[F, A]] = if (rules.plans) branched(Set.empty)(_.cursor(stream)) else cursor(stream)
      /** The cursor of a whole plan is a member without a handle. */
      private def cursor[A](stream: Stream[F, A]): F[Cursor[F, A]] = F.flatMap(attempt(start(stream))) { node => F.fromTry(commit(decide(On.Reserve).collectFirst { case Do.Acquire(id) => node match {
          case Success(n) => decide(On.Acquired(id)); val top = new Top[A](this, id, n); readers(id) = top.seat; Success(top)
          case Failure(e) => decide(On.Aborted(id, abnormal(exit(e)))); Failure(e) } }.getOrElse(Failure(node.failed.getOrElse(new StreamCanceled))))) }

      def offer[A](input: Resource[F, Input[F, A]]): F[OneShot[F, A]] = {
        def held(run: Run): F[OneShot[F, A]] = F.map(run.acquire(input)((_, _) => nothing)) { case (id, in) => commit { val o = new Offer[A](run, id, in); if (ScopeMachine.permits(run.state, id)) run.offers ::= o else o.withdraw(); o } }
        if (rules.plans) branched(Set.empty)(held) else held(this) }
      def queue[A](capacity: Capacity): F[Queue[F, A]] = F.delayAsync(commit { val q = new Mailbox[A](capacity.value)
        decide(On.Reserve).collectFirst { case Do.Acquire(id) => handles(id) = new Handle(() => q.stop(), () => F.unit); decide(On.Acquired(id)); q } }.fold(canceled[Queue[F, A]])(F.pure))
      def hub[A](source: Stream[F, A], capacity: Capacity): F[Hub[F, A]] = F.fail(new UnsupportedOperationException("not in the trial"))

      // ---- the plan
      private def start[A](plan: Stream[F, A]): F[Node[A]] = plan match {
        case Stream.Values(items)   => F.delay { val rest = items.iterator; new Node[A] { def read() = F.delay(rest.nextOption()); def uses = Nil } }
        case Stream.Lines(path)     => leaf(Trial.lines(F, path).asInstanceOf[Resource[F, Input[F, A]]])
        case Stream.Source(input)   => leaf(input)
        case Stream.Claim(offer)    => F.delayAsync(F.fromTry(commit(claim(offer.asInstanceOf[Offer[A]]))))
        case Stream.Dequeue(queue)  => F.delayAsync(F.fromTry(commit(dequeue(queue.asInstanceOf[Mailbox[A]]))))
        case Stream.Subscription(_) => F.fail(new UnsupportedOperationException("not in the trial"))
        case u: Stream.Using[F, r, A] => F.flatMap(acquire(u.resource)((_, _) => nothing)) { case (id, value) => branched(Set(id))(inside => F.map(F.flatMap(F.delay(u.plan(value)))(inside.start(_)))(in => new Node[A] {
            def uses = merged(List((Run.this, Set(id))), in.uses)
            // "On natural end, stop refills and drain the inner scope. When the child outcome arrives, retire the session."
            def read() = F.flatMap(in.read()) { case None => F.flatMap(inside.finished(Exit.Completed)) { case Outcome(Exit.Completed, Some(c)) => F.fail(inside.reason(Exit.Failed(c))); case _ => F.map(retire(id))(_ => None) }; case some => F.pure(some) } })) }
        case t: Stream.Transform[F, x, A] => F.map(start(t.input))(in => new Node[A] { def uses = in.uses; def read() = F.flatMap(in.read()) { case Some(v) => F.map(tracked(uses)(t.f(v)))(Some(_)); case None => F.none } })
        case e: Stream.Evaluate[F, x, A] => F.map(start(e.input))(in => new Node[A] { def uses = in.uses; def read() = F.flatMap(in.read()) { case Some(v) => F.map(callback(uses)(e.f(v)))(Some(_)); case None => F.none } })
        case e: Stream.EvaluateScoped[F, x, A] => F.map(start(e.input))(in => new Node[A] { def uses = in.uses; def read() = F.flatMap(in.read()) { case Some(v) => F.map(linked(uses)(scope => e.f(scope, v)))(Some(_)); case None => F.none } })
        case a: Stream.Append[F, A] => F.delayAsync { val joined = new Joined[A]; F.map(joined.descend(a))(_ => joined) }
        case m: Stream.Interleave[F, x, A] => F.map(start(m.input))(outer => new Merge(outer, m.width.value, m.child)) }
      private def leaf[A](input: Resource[F, Input[F, A]]): F[Node[A]] = F.delayAsync { var l: Leaf[A] = null; F.map(acquire(input)((id, in) => _ => { l = new Leaf[A](this, id, in); readers(id) = l.seat }))(_ => l) }

      private def claim[A](offer: Offer[A])(using Batch): Try[Node[A]] = Model.claim(offer.offered, offer.owner.state, offer.id, state) match {
        case Some(claimed) => val owner = offer.owner; val id = claimed.id
          def below(r: Run): Boolean = (r eq owner) || r.parents.exists(p => below(p._1))
          owner.state = claimed.owner; state = claimed.target; handles(id) = owner.handles.remove(offer.id).get; decide(On.Acquired(id)); val l = new Leaf[A](this, id, offer.input); readers(id) = l.seat
          // "Keep a link to the transfer until it ends." CHOICE: the model does not say that this belongs to the same commit. A receiver below the page has a link already.
          claimed.link.orElse(if (below(this)) None else owner.decide(On.LinkChild(Set.empty)).collectFirst { case Do.Run(w) => w }).foreach { w =>
            owner.attach(w)(b => { decide(On.Finish(Exit.Canceled))(using b); () }); parents ::= (owner, w)
            if (rules.plans) { owner.lent += w; owner.results(w) = _ => b => { owner.decide(On.Finish(Exit.Completed))(using b); () } } }
          claimed.still.foreach(owner.decide); Success(l)
        case None => Failure(if (ScopeMachine.accepting(state)) new IllegalStateException("The input is not offered any more") else new StreamCanceled) } // CHOICE: None has several reasons
      private def dequeue[A](queue: Mailbox[A])(using Batch): Try[Node[A]] = decide(On.Reserve).collectFirst { case Do.Acquire(id) =>
        QueueReadMachine.attach(queue.reader, ScopeMachine.step(state, On.Acquired(id))._1, id) match {
          case Some(attached) => queue.reader = attached; handles(id) = new Handle(() => queue.detach(id), () => queue.detach(id)); decide(On.Acquired(id)); val t = new Taker[A](this, id, queue); readers(id) = t.seat; Success(t)
          case None => val e = new IllegalStateException("The queue has a reader"); decide(On.Aborted(id, abnormal(exit(e)))); Failure(e) } }.getOrElse(Failure(new StreamCanceled))

      private final class Joined[A] extends Node[A] { // one flat stack for any nesting of ++
        private var current: Node[A] = null; private var rest = List.empty[() => Stream[F, A]]; def uses = current.uses
        def descend(plan: Stream[F, A]): F[Unit] = { var p = plan; var going = true
          while (going) p match { case a: Stream.Append[F, A] => rest ::= a.later; p = a.first; case _ => going = false }; F.map(start(p))(n => current = n) }
        def read(): F[Option[A]] = F.flatMap(current.read()) { case None if rest.nonEmpty => val next = rest.head; rest = rest.tail; F.flatMap(F.delayAsync(descend(next())))(_ => read()); case other => F.pure(other) } }
      private final class Merge[X, A](outer: Node[X], width: Int, child: X => Stream[F, A]) extends Node[A] {
        private var slots = Slots(width); private var turn = 0; private val live = new Array[Node[A]](width); private var last: Uses = Nil
        def uses = merged(last, if (slots.outerEnded) Nil else outer.uses) // "the child that actually yielded, any input still borrowed by that turn, and the enclosing brackets"
        def read(): F[Option[A]] = F.delayAsync(if (slots.finished) F.none else { val slot = slots.select(turn); turn = slots.following(slot); slots.action(slot) match { case Action.Fill => fill(slot); case Action.Read => from(slot, Child.Existing) } })
        private def fill(slot: Int): F[Option[A]] = F.flatMap(outer.read()) {
          case Some(x) => F.flatMap(F.flatMap(tracked(outer.uses)(child(x)))(start(_))) { n => live(slot) = n; slots = slots.opened(slot); from(slot, Child.NewlyOpened) }
          case None    => slots = slots.exhausted; read() }
        private def from(slot: Int, kind: Child): F[Option[A]] = F.flatMap(live(slot).read()) {
          case value @ Some(_) => last = live(slot).uses; F.pure(value)
          case None => val (next, action) = slots.retired(slot, kind); slots = next; live(slot) = null; action match { case OnEnd.Refill => fill(slot); case OnEnd.Advance => read() } } }
    }

    /** PullMachine of one cursor, and the answer of its one demand. */
    private final class Seat[A](run: Run, id: Id) {
      var state: Reader = Reader.Idle; var waiting: Task[Option[A]] = null; var value: Option[A] = None
      def step(event: Got)(using Batch): Ask = { val (next, command) = PullMachine.step(run.state, id, state, event); state = next; command }
      def told(command: Do)(using Batch): Unit = { val (next, reply) = PullMachine.onScope(id, state, command); state = next; answer(reply) }
      def answer(reply: Ask)(using Batch): Unit = reply match {
        case Ask.Deliver(_)     => val v = value; value = None; waiting.answered(Success(v))
        case Ask.DeliverEnd(_)  => waiting.answered(Success(None))
        case Ask.Settle(_, why) => waiting.answered(Failure(run.reason(why)))
        case _ => () }
      def refused[B](reply: Ask): F[B] = F.fail(reply match { case Ask.Busy => new IllegalStateException("One read at a time"); case _ => run.over.map(_.exit) match { case Some(f: Exit.Failed) => run.reason(f); case _ => new StreamCanceled } })
      /** A native interruption of the reader ends its scope. */
      def interrupted(demand: Demand): F[Unit] = F.delay(commit { step(Got.Interrupted(demand)) match { case Ask.StopScope(exit) => run.decide(On.Finish(exit)); case _ => () }; () }) }

    /** A physical input: ReadMachine, one task per read. */
    private final class Leaf[A](run: Run, id: Id, input: Input[F, A]) extends Node[A] {
      val seat = new Seat[A](run, id); def uses = List((run, Set(id)))
      def read(): F[Option[A]] = F.delayAsync {
        val demand = new Demand; var ticket: ReadMachine.Ticket = null; var reply: Ask = null; var got: Option[Option[A]] = None
        def finish(exit: Exit)(using Batch): Unit = if (ticket != null) { import ReadMachine.Result
          val result = exit match { case Exit.Failed(c) => Result.Failed(c); case Exit.Completed if got.nonEmpty => if (got.get.isEmpty) Result.End else { seat.value = got.get; Result.Value }; case _ => Result.Canceled }
          val done = ReadMachine.finish(run.state, seat.state, ticket, result); run.state = done.scope; seat.state = done.cursor; ticket = null; seat.answer(done.reply); run.dispatch(done.actions) }
        val job = new Task[Option[A]](run, exit => b => finish(exit)(using b))
        F.guarantee(F.delayAsync {
          commit(ReadMachine.begin(run.state, id, seat.state, demand, new Turn) match {
            case Right(start) => seat.waiting = job; run.state = start.scope; seat.state = start.cursor; ticket = start.ticket; run.attach(start.ticket.work)(b => { job.tell(Fact.Stop)(using b); () })
            case Left(other)  => reply = other })
          reply match {
            case null => job.perform(F.map(input.read())(a => { got = Some(a); a }))(_ => nothing)
            case Ask.DeliverEnd(_) => F.none
            case other => seat.refused(other) }
        })(if (reply != null) F.unit else F.flatMap(seat.interrupted(demand))(_ => F.delay { commit(job.tell(Fact.Stop)); job.unheard() })) } }

    /** A queue's reader: its turn waits in the queue. There is no physical read. */
    private final class Taker[A](val run: Run, id: Id, queue: Mailbox[A]) extends Node[A] {
      val seat = new Seat[A](run, id); def uses = List((run, Set(id)))
      def read(): F[Option[A]] = F.delayAsync { val demand = new Demand; val turn = new Turn; val job = new Task[Option[A]](run, _ => nothing)
        F.guarantee(F.delayAsync(commit { job.tell(Fact.Enter); seat.step(Got.Begin(demand, turn)) match { case Ask.Read => seat.waiting = job; queue.take(this, turn); null; case other => other } } match {
          case null => job.result; case Ask.DeliverEnd(_) => F.none; case other => seat.refused(other) }))(seat.interrupted(demand)) }
      def handed(next: Reader, a: A)(using Batch): Unit = { seat.state = next; seat.waiting.answered(Success(Some(a))) }
      def ended(turn: Turn)(using Batch): Unit = if (seat.step(Got.Eof(turn)) == Ask.Retire) { run.decide(On.End(id)); () } }

    /** The cursor of a whole plan. Its operators run in the caller's fiber. The loops hold it from the delivery to the end of the step. */
    private final class Top[A](run: Run, id: Id, node: Node[A]) extends LiveCursor[F, A] {
      val seat = new Seat[A](run, id)
      /** @param deliver decides with the delivery, in the same commit. */
      private def turn[B](demand: Demand)(deliver: A => Batch => B)(end: => B): F[B] = F.delayAsync {
        val t = new Turn; val job = new Task[Option[A]](run, _ => nothing); var out: Option[B] = None; var reply: Ask = null
        F.guarantee(F.delayAsync {
          commit { seat.step(Got.Begin(demand, t)) match { case Ask.Read => job.tell(Fact.Enter); seat.waiting = job; case other => reply = other } }
          reply match {
            case null => F.flatMap(attempt(node.read())) { got => commit(got match {
                case Success(Some(a)) => seat.value = Some(a); val r = seat.step(Got.Value(t)); if (r.isInstanceOf[Ask.Deliver]) out = Some(deliver(a)(batch)); seat.answer(r)
                case Success(None)    => if (seat.step(Got.Eof(t)) == Ask.Retire) run.decide(On.End(id))
                case Failure(e)       => if (seat.step(Got.Failed(t, run.cause(e))).isInstanceOf[Ask.StopScope]) run.decide(On.Finish(run.exit(e))) else run.late(e) })
              F.flatMap(attempt(job.result)) { case Success(Some(_)) => F.delay(out.get); case Success(None) => F.delay(end); case Failure(e) => passOn(e, closed) } }
            case Ask.DeliverEnd(_) => F.delay(end)
            case other => seat.refused(other) }
        })(F.map(seat.interrupted(demand))(_ => job.unheard())) }
      /** With my changes a plan that failed by itself is closed before its reader hears of it. */
      private def closed: F[Unit] = if (!rules.plans || strict && run.over.nonEmpty) F.unit else F.map(run.finished(Exit.Canceled))(_ => ())
      def pull(): F[Option[A]] = turn[Option[A]](new Demand)(a => _ => Some(a))(None)
      def foreach(consume: A => F[Unit]): F[Unit] = loop(())((_, a) => consume(a))
      def fold[R](initial: R)(f: (R, A) => R): F[R] = loop(initial)((r, a) => F.delay(f(r, a)))
      private def loop[R](r: R)(f: (R, A) => F[R]): F[R] = F.flatMap(F.delayAsync {
        val demand = new StepDemand; var tickets: List[(Run, Work)] = Nil; var held = false
        // "On return apply Exited before StepExited. Only Continue allows another iteration." A failed step ends the scope of its cursor.
        val job = new Task[R](run, exit => b => if (held) { held = false; run.left(tickets, exit)(using b) })
        F.guarantee(F.flatMap(turn[Option[A]](demand)(a => b => { tickets = run.enter(merged(List((run, Set(id))), node.uses))(b => { job.tell(Fact.Stop)(using b); () })(using b).getOrElse(throw new IllegalStateException("a value without its inputs")); held = true; Some(a) })(None)) {
          case None    => F.pure(Left(r): Either[R, R])
          case Some(a) => F.map(F.recoverF(job.perform(f(r, a))(next => b => { given Batch = b; seat.step(Got.StepExited(demand)) match { case Ask.Continue => next.foreach(x => job.answered(Success(x))); case _ => job.answered(Failure(new StreamCanceled)) } })) { case e => passOn(e, closed) })(Right(_)) }
        )(F.delay { commit { if (held) { job.tell(Fact.Stop); () }; () }; job.unheard() }) }) { case Left(end) => F.pure(end); case Right(next) => loop(next)(f) }
    }

    /** A live input that can be claimed once. As written it is a member of the scope that offers it. */
    private final class Offer[A](val owner: Run, val id: Id, val input: Input[F, A]) extends LiveOffer[F, A] {
      /** "Retirement withdraws unused offers." The scope closes the input itself, because it is its member. */
      val offered = new Model.Offered; def withdraw(): Unit = offered.withdraw() }

    /** A queue with one reader at a time. A full queue lets its producers wait. */
    private final class Mailbox[A](capacity: Int) extends LiveQueue[F, A] {
      var reader: QueueReadMachine.State = QueueReadMachine.State.Free
      private var values = Vector.empty[A]; private var from: Taker[A] = null; private var turn: Turn = null; private var over = false; private var producers = Vector.empty[() => Unit]
      private def pass()(using Batch): Unit = if (from != null) {
        if (values.nonEmpty) QueueReadMachine.take(reader, from.run.state, from.seat.state).foreach { h => reader = h.queue; val v = values.head; values = values.tail; from.handed(h.cursor, v); producers.foreach(batch += _); producers = Vector.empty }
        else if (over && turn != null) { val t = turn; turn = null; from.ended(t) } }
      def take(by: Taker[A], t: Turn)(using Batch): Unit = QueueReadMachine.register(reader, by.run.state, by.seat.state, t).foreach { next => reader = next; from = by; turn = t; pass() }
      def detach(id: Id): F[Unit] = F.delay(commit { reader = QueueReadMachine.detach(reader, id); if (reader == QueueReadMachine.State.Free) from = null })
      def offer(value: A): F[Boolean] = F.delayAsync { val room = Promise[Unit]()
        commit[Option[Boolean]] { if (over) Some(false) else if (values.size < capacity) { values :+= value; pass(); Some(true) } else { producers :+= (() => { room.trySuccess(()); () }); None } }.fold(F.flatMap(await(room))(_ => offer(value)))(F.pure) }
      def stop(): F[Unit] = F.delay(commit { over = true; pass(); producers.foreach(batch += _); producers = Vector.empty }) }
  }
}

object Trial {
  /** A file without any protection of its own. The scope never closes it during a read. */
  def lines[F[_]](F: Effect[F], path: Path): Resource[F, Input[F, String]] = { given ExecutionContext = ExecutionContext.global
    Resource(_.acquire(F.blocking { val r = Disk.newBufferedReader(path); new Input[F, String] { def read() = F.blocking(Option(r.readLine())); def interrupt() = F.unit; def close() = F.blocking(r.close()) } })(_.close()), _.interrupt(), _.close()) }
}
