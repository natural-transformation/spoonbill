package spoonbill.effect.scoped

import scala.collection.mutable
import scala.concurrent.{ExecutionContext, Promise}
import scala.util.{Success, Try}
import spoonbill.effect.{Effect, StreamLoop, StreamRoutingMachine}
import StreamControl.*
import ScopeMachine.{Command as SC, Event as SE, *}
import TaskMachine.{Command as TC, Event as TE}

/** Each admitted read has its own identity, including when its lane leaves
  * during a native interruption. The enclosing leaf observes physical exit.
  */
private[scoped] final class HubLane[F[_], A](
  val read: StreamRoutingMachine.Pull => F[Option[A]],
  val exited: (StreamRoutingMachine.Pull, Option[Throwable]) => Unit,
  val detach: () => F[Unit]
)

/** The interpreter keeps opaque payloads beside the pure decisions. All
  * operations on an ownership tree commit under its own short monitor.
  * Notifications, physical I/O and application functions run afterwards.
  */
private[scoped] final class StreamEngine(
  report: Throwable => Unit,
  cleanupExecutor: ExecutionContext = ExecutionContext.global
) extends StreamInterpreter {
  private[scoped] def scoped[F[_], R](runtime: StreamRuntime[F])(consume: Scope[F] => F[R]): F[R] =
    runtime.effect.delayAsync {
      val tree = new Tree(runtime)
      tree.root(consume)
    }

  private final class Tree[F[_]](rt: StreamRuntime[F]) {
    // A continuation hook may reject application work before entry. Once a
    // use is admitted, its observation and cleanup must run unconditionally.
    // Custom effects and native runtimes keep their own control primitives.
    private given f: Effect[F] = Effect.bookkeeping(rt.effect)
    private def application[A](body: => F[A]): F[A] =
      if (f eq rt.effect) body else rt.effect.delayAsync(body)

    private val boundary = new Boundary
    private type Uses = Map[Run, Set[Id]]
    private type Opened[A] = Node[F, A, Uses]
    private type Tickets = List[(Run, Work)]
    private val nothing: Action = _ => ()

    private def batch(using b: Batch): Batch = b
    private def attempt[A](task: => F[A]): F[Try[A]] =
      f.recover(f.map(f.delayAsync(task))(a => Success(a): Try[A])) { case e => scala.util.Failure(e) }

    def root[A](consume: Scope[F] => F[A]): F[A] =
      new Run(new Driver(cleanupExecutor)).consumer(consume)

    /** An answer can arrive before an executing worker has finally left.
      * Only Finished discharges the admitted work. The native run primitive
      * interrupts its worker when the answer settles first.
      */
    private final class Job[A](owner: Run, finished: Exit => Action) {
      private var state = TaskMachine.State.Starting
      private val reply = Promise[A]()
      private var value = Option.empty[A]

      private def signal(event: TE)(using Batch): Boolean = {
        val (next, commands) = TaskMachine.step(state, event)
        state = next
        commands.foreach {
          case TC.Settle(result) =>
            val answer = result match {
              case Exit.Completed => Success(value.get)
              case other => scala.util.Failure(reason(other))
            }
            batch += (() => { reply.tryComplete(answer); owner.driver.wake() })
          case TC.Finished(result) => finished(result)(batch)
          case TC.Run | TC.Interrupt => ()
        }
        commands(TC.Run)
      }

      val stop: Action = b => { signal(TE.Stop)(using b); () }

      private def answer(a: A)(using Batch): Unit = {
        value = Some(a)
        signal(TE.Answer(Exit.Completed))
        ()
      }

      def perform(task: => F[A], drive: Boolean = false): F[A] = {
        // The backend suspends its by-name task and observes what it returns.
        // Another suspension here could end before the work that it started.
        def worker =
          if (boundary.commit(signal(TE.Enter))) f.map(task)(a => value = Some(a))
          else f.unit
        def exited(result: TaskExit): Unit = boundary.commit {
          val why = owner.taskExit(result)
          val event = (state, why) match {
            case (TaskMachine.State.Starting, e: Exit.Failed) => TE.Rejected(e)
            case (TaskMachine.State.Starting, _) => TE.Rejected(Exit.Canceled)
            case _ => TE.Exited(why)
          }
          signal(event)
          if (why == Exit.Completed) value.foreach(answer)
          ()
        }
        def waitForAnswer =
          if (drive) f.flatMap(owner.driver.drive(reply.isCompleted))(_ => await(reply))
          else await(reply)
        rt.backend.run(worker, waitForAnswer)(exited)
      }
    }

    /** Only the outward result owns notification. A disappearing recipient
      * hands that obligation to the reporter even when the error comes later.
      */
    private final class Delivery {
      private var state = DeliveryMachine.State.Pending
      private var failure = Option.empty[Throwable]
      def event(e: DeliveryMachine.Event)(using Batch): Unit = {
        val (next, action) = DeliveryMachine.step(state, e)
        state = next
        if (action == DeliveryMachine.Command.Report)
          failure.foreach(err => batch += (() => guardReport(report, err)))
      }
      def publish(error: Throwable)(using Batch): Unit = {
        failure = Some(error)
        event(DeliveryMachine.Event.Publish)
      }
    }

    private final class Handle[A](resource: Resource[F, A], val value: A) {
      def interrupt(): F[Unit] = resource.interrupt(value)
      def close(): F[Unit] = resource.close(value)
    }
    private type Destination = Parent[Run, TransferReceipt[F]]
    private final class Run(val driver: Driver[F], parent: Destination = Parent.Root)
        extends LiveScope[F] with PlanRuntime[F, Uses] {
      // A using bracket can have no consumer of its own. Its stop target
      // is the enclosing cursor, which can interrupt the active loop.
      private def stopTarget: Run = parent match {
        case Parent.Enclosing(_, worker) => worker
        case _ => this
      }
      val runtime = rt
      val emptyUses: Uses = Map.empty
      val gate = boundary
      var state: State = initial(new Owner)
      private val handles = mutable.Map.empty[Id, Handle[?]]
      private val hooks = mutable.Map.empty[Id, () => F[Unit]]
      private val stops = mutable.Map.empty[Work, Action]
      private val factories = mutable.Map.empty[Id, Action]
      private val retiring = mutable.Map.empty[Id, Promise[Unit]]
      private val onEnd = mutable.ListBuffer.empty[Outcome => Action]
      private val completed = Promise[Outcome]()
      private val delivery = new Delivery
      def abandonResult()(using Batch): Unit = delivery.event(DeliveryMachine.Event.Withdraw)

      def accepting: Boolean = gate.synchronized(ScopeMachine.accepting(state))
      def activeChildren: Int = gate.synchronized(ScopeMachine.childCount(state))

      private def primary(e: Throwable): Option[Cause] =
        ScopeMachine.exit(state).collect { case Exit.Failed(c) if error(c) eq e => c }

      def abnormal(e: Throwable): Abnormal = e match {
        case _: StreamCanceled => Exit.Canceled
        case _ => gate.synchronized(Exit.Failed(primary(e).getOrElse(new Failure(e))))
      }
      def taskExit(result: TaskExit): Exit = result match {
        case TaskExit.Completed => Exit.Completed
        case TaskExit.Canceled => Exit.Canceled
        case TaskExit.Failed(e) => abnormal(e)
        case TaskExit.Rejected(e) => abnormal(e)
      }

      // A stopped segment sees cancellation locally. Its enclosing traversal
      // can already own the error that the handle repeats during disposal.
      // Caller-owned children have independent results and never look beyond
      // their own scope. Both checks run in the acknowledgement commit.
      private def cleanupCause(e: Throwable): Cause =
        primary(e).orElse(parent.enclosing.flatMap(_ => stopTarget.primary(e))).getOrElse(new Failure(e))

      private def schedule(task: () => F[Unit], ack: Option[Cause] => SE)(using Batch): Unit =
        batch += (() => driver.submit(() => rt.backend.inline(task(), f.unit) { result =>
          gate.commit {
            val failure = result match {
              case TaskExit.Completed => None
              case TaskExit.Canceled => Some(new Failure(new StreamCanceled))
              case TaskExit.Failed(e) => Some(cleanupCause(e))
              case TaskExit.Rejected(e) => Some(cleanupCause(e))
            }
            decide(ack(failure))
            ()
          }
        }))

      def decide(event: SE)(using Batch): Set[SC] = {
        val (next, commands) = ScopeMachine.step(state, event)
        state = next
        dispatch(commands)
        commands
      }

      def dispatch(commands: Set[SC])(using Batch): Unit = {
        def enqueueReport(cause: Cause): Unit = batch += (() => guardReport(report, error(cause)))
        commands.foreach {
          // Queue reports before waking waiters on a simultaneous Notify.
          case SC.Report(cause) => enqueueReport(cause)
          case SC.Stopped(why) =>
            // A private operator has no caller that can recover separately.
            // Transfer its failure to the enclosing computation now. The
            // child link remains outstanding until the actual cleanup exits.
            parent.forwards(why).foreach(_.decide(SE.Finish(why)))
            val error = reason(why)
            val waiting = retiring.values.toList
            retiring.clear()
            waiting.foreach(p => batch += (() => { p.tryFailure(error); () }))

          case _ => ()
        }
        commands.foreach {
          case SC.StopOpening(id) =>
            val hook = hooks.getOrElse(id, () => f.unit)
            factories.get(id).foreach(_(batch))
            schedule(hook, SE.Interrupted(id, _))
          case SC.Interrupt(id) => schedule(handles(id).interrupt, SE.Interrupted(id, _))
          case SC.Release(id) => schedule(handles.remove(id).get.close, SE.Released(id, _))
          case SC.Retired(id) =>
            retiring.remove(id).foreach(p => batch += (() => { p.trySuccess(()); () }))
          case SC.Cancel(w) => stops.get(w).foreach(_(batch))
          case SC.Notify(result) =>
            parent match {
              case Parent.Exchange(receipt) => receipt.store(result)
              case Parent.Enclosing(_, _) => () // Already forwarded in the stop commit.
              case Parent.Caller(_) | Parent.Root =>
                result.callerFailure.foreach(c => delivery.publish(error(c)))
                // Children pass hidden cleanup to their parent. A root is
                // the last owner, regardless of who awaits release.
                if (parent == Parent.Root) result.hiddenCleanup.foreach(enqueueReport)
            }
            onEnd.foreach(_(result)(batch))
            onEnd.clear()
            batch += (() => { completed.trySuccess(result); driver.wake() })
          case _ => () // The entry point consumes admission and the child returns its own result.
        }
      }

      def stop()(using Batch): Unit = { decide(SE.Finish(Exit.Canceled)); () }
      def requestStop(): F[Unit] = f.delay(gate.commit(stop()))
      def awaitReleased(): F[Unit] =
        f.flatMap(await(completed))(_.cleanupError.fold(f.unit)(c => f.fail(error(c))))

      def finish(exit: Exit): F[Outcome] = f.delayAsync {
        gate.commit(decide(SE.Finish(exit)))
        await(completed)
      }

      /** The effect can suspend while lifting an error. Accept only once
        * that lift has actually failed. If interrupted meanwhile, withdraw
        * the recipient and let the existing delivery report it once.
        */
      private def deliverFailure[A](cause: Cause): F[A] = {
        val lifted = f.recoverF(f.fail[A](error(cause))) { case observed =>
          f.delayAsync {
            val accepted = gate.commit {
              val present = parent.recipient.forall(_.accepting)
              delivery.event(if (present) DeliveryMachine.Event.Accept else DeliveryMachine.Event.Withdraw)
              present
            }
            f.fromTry(scala.util.Failure(if (accepted) observed else new StreamCanceled))
          }
        }
        f.guarantee(lifted)(f.delay(gate.commit(abandonResult())))
      }

      def result[A](value: => A): F[A] = f.flatMap(await(completed)) {
        case Outcome(Exit.Completed, None) => f.delay(value)
        // The enclosing plan already accepted the internal branch's
        // outcome in the same commit as its exit. Propagate its winner.
        case other if parent.enclosing.isDefined =>
          val winner = gate.synchronized(parent.enclosing.flatMap(c => ScopeMachine.exit(c.state)))
          f.fail(reason(winner.getOrElse(other.exit)))
        case other => other.callerFailure.fold(f.fail[A](new StreamCanceled))(deliverFailure[A])
      }

      private def attach(work: Work, cancel: Action)(using Batch): Unit = {
        stops(work) = cancel
        decide(SE.Attached(work))
        ()
      }
      def leave(work: Work, result: Outcome)(using Batch): Unit = {
        stops -= work
        decide(SE.Exited(work, result))
        ()
      }

      /** A stop can finish a job before its worker even starts. Capture
        * the exact work ticket in the exit action before publishing its
        * stop action. Neither action needs the caller to resume first.
        */
      def admitJob[A](after: Exit => Action)(using Batch): Option[Job[A]] =
        decide(SE.Enter(Set.empty)).collectFirst { case SC.Run(work) =>
          val job = new Job[A](this, exit => b => {
            leave(work, Outcome(exit))(using b)
            after(exit)(b)
          })
          attach(work, job.stop)
          job
        }

      /** Tickets for other scopes only hold their resources. Exactly one
        * operation owns cancellation and failure. Validate every dependency
        * under the same boundary before changing any of them.
        */
      def enter(uses: Uses, cancel: Action, child: Boolean = false)(using Batch): Option[Tickets] = {
        val all = uses.updated(this, uses.getOrElse(this, Set.empty))
        if (!all.forall { case (r, ids) =>
          (r.gate eq gate) && ScopeMachine.accepting(r.state) && ids.forall(permits(r.state, _))
        }) None
        else Some(all.iterator.map { case (r, ids) =>
          val primary = r eq this
          val event = if (primary && child) SE.LinkChild(ids) else SE.Enter(ids)
          val work = r.decide(event).collectFirst { case SC.Run(w) => w }.get
          if (primary) r.attach(work, cancel)
          (r, work)
        }.toList)
      }
      def left(tickets: Tickets, result: Outcome)(using Batch): Unit =
        tickets.foreach { case (r, w) => r.leave(w, if (r eq this) result else Outcome(Exit.Completed)) }

      private def branch(uses: Uses, childDriver: Driver[F], owner: Destination)(using Batch): Option[Run] = {
        val inner = new Run(childDriver, owner)
        enter(uses, b => inner.stop()(using b), child = true).map { tickets =>
          inner.onEnd += (outcome => b => left(tickets, owner.linkResult(outcome))(using b))
          inner
        }
      }

      def consumer[A](body: Scope[F] => F[A]): F[A] =
        supervise(body)((answer, _) => result(answer.get))

      private def supervise[A, B](body: Scope[F] => F[A])(deliver: (Try[A], Outcome) => F[B]): F[B] = {
        def drain = f.flatMap(driver.drive(completed.isCompleted))(_ => await(completed))
        f.guarantee(f.delayAsync {
          val job = gate.commit(admitJob[A](exit => b => { decide(SE.Finish(exit))(using b); () }))
          val run = job.fold(f.fail[A](new StreamCanceled))(_.perform(application(body(this)), drive = true))
          f.flatMap(attempt(run))(r => f.flatMap(drain)(outcome => deliver(r, outcome)))
        })(f.delayAsync {
          gate.commit {
            delivery.event(DeliveryMachine.Event.Withdraw)
            stop()
          }
          f.map(drain)(_ => ())
        })
      }

      def scoped[A](body: Scope[F] => F[A]): F[A] = nested(Map.empty)(body)

      def nested[A](uses: Uses)(body: Scope[F] => F[A]): F[A] =
        linked(uses, Parent.Caller(this))(_.consumer(body))

      private def linked[A](uses: Uses, owner: Destination)(run: Run => F[A]): F[A] = f.delayAsync {
        var started = Option.empty[Run]
        f.guarantee(f.delayAsync {
          started = gate.commit {
            owner match {
              case Parent.Exchange(receipt) if !receipt.ready => None
              case Parent.Exchange(receipt) =>
                val child = branch(uses, new Driver(cleanupExecutor), owner)
                child match {
                  case Some(target) => receipt.start(b => target.stop()(using b))
                  case None => receipt.refuse()
                }
                child
              case _ => branch(uses, new Driver(cleanupExecutor), owner)
            }
          }
          started.fold(f.fail[A](new StreamCanceled))(run)
        })(f.delayAsync {
          started.fold(f.unit)(child => child.abandon())
        })
      }

      private def abandon(): F[Unit] = f.delayAsync {
        gate.commit { delivery.event(DeliveryMachine.Event.Withdraw); stop() }
        f.flatMap(driver.drive(completed.isCompleted))(_ => f.map(await(completed))(_ => ()))
      }

      def use[A, R](plan: Stream[F, A])(consume: Cursor[F, A] => F[R]): F[R] =
        scoped(child => f.flatMap(child.open(plan))(consume))

      def transfer[A](source: Stream[F, A], sink: Resource[F, Sink[F, A]]): F[Unit] =
        linked(Map.empty, Parent.Caller(this))(child => child.consumer(_ => child.copyTo(source, sink)))

      def newReceipt(): TransferReceipt[F] = new TransferReceipt[F](gate, report, f) {
        def transfer[A](source: Stream[F, A], sink: Resource[F, Sink[F, A]]): F[Outcome] =
          linked(Map.empty, Parent.Exchange(this)) { child =>
            child.supervise(_ => child.copyTo(source, sink))((_, result) => f.pure(result))
          }
      }

      /** One traversal owns the sink as well as the source. Its worker
        * stays interruptible during acquisition, each write and finish.
        * Only whole-plan EOF reaches finish. Close is unconditional.
        */
      private def copyTo[A](source: Stream[F, A], sink: Resource[F, Sink[F, A]]): F[Unit] =
        f.flatMap(start(source)) { input =>
          f.flatMap(acquire(sink)) { case (id, target) =>
            val turns = new StreamLoop
            def next(): F[Unit] = f.flatMap(input.next()) {
              case Some(item) =>
                val uses = item.uses.updated(this, item.uses.getOrElse(this, Set.empty) + id)
                val write = callback(uses)(target.write(item.value))
                f.flatMap(write)(_ => turns.again(write)(next()))
              case None =>
                f.flatMap(callback(Map(this -> Set(id)))(target.finish()))(_ => retire(id))
            }
            next()
          }
        }

      def useResource[A, R](resource: Resource[F, A])(consume: A => F[R]): F[R] =
        nested(Map.empty) { scope =>
          val child = scope.asInstanceOf[Run]
          f.flatMap(child.acquire(resource)) { case (id, value) =>
            f.flatMap(child.callback(Map(child -> Set(id)))(consume(value))) { r =>
              f.map(child.retire(id))(_ => r)
            }
          }
        }

      def waitRetired(id: Id, success: () => Unit, failure: Throwable => Unit): Unit = {
        val done = Promise[Unit]()
        retiring(id) = done
        done.future.onComplete(_.fold(failure, _ => success()))(ExecutionContext.parasitic)
      }

      def retire(id: Id): F[Unit] = f.delayAsync {
        val done = Promise[Unit]()
        gate.commit {
          if (permits(state, id)) {
            retiring(id) = done
            decide(SE.End(id))
          } else batch += (() => { done.tryFailure(new StreamCanceled); () })
        }
        await(done)
      }

      /** Scope cancellation can revoke the factory while it is waiting.
        * Inside acquire the backend joins the creator through its deposit.
        */
      def acquire[A](resource: Resource[F, A]): F[(Id, A)] = f.delayAsync {
        val reserved = gate.commit {
          decide(SE.Reserve).collectFirst { case SC.Acquire(id) =>
            val opening = new Factory(this, id, resource)
            factories(id) = opening.job.stop
            opening
          }
        }
        reserved.fold(f.fail[(Id, A)](new StreamCanceled))(_.open())
      }

      def install[A](id: Id, resource: Resource[F, A], value: A): Unit =
        handles(id) = new Handle(resource, value)

      def register(id: Id, signal: () => F[Unit]): Boolean =
        canAcquire(state, id) && !hooks.contains(id) && { hooks(id) = signal; true }

      def resolved(id: Id, event: SE)(using Batch): Set[SC] = {
        factories -= id
        hooks -= id
        decide(event)
      }

      /** The outer job is the independently stoppable unit. Inline work
        * stays on that fiber but holds each producing scope until it exits.
        */
      def callback[A](uses: Uses)(task: => F[A]): F[A] = f.delayAsync {
        val answer = Promise[A]()
        var value = Option.empty[A]
        var tickets = Option.empty[Tickets]
        def work: F[Unit] = {
          tickets = gate.commit(enter(uses, nothing))
          if (tickets.isEmpty) f.fail(new StreamCanceled)
          else f.map(application(task))(a => value = Some(a))
        }
        rt.backend.inline(work, await(answer)) { exit =>
          gate.commit {
            val result = taskExit(exit)
            tickets.foreach(left(_, Outcome(result)))
            val reply = result match {
              case Exit.Completed if accepting => Success(value.get)
              // The operation has already reported an independent late
              // failure. Propagate only the scope's winning exit upwards.
              case other => scala.util.Failure(reason(ScopeMachine.exit(state).getOrElse(other)))
            }
            batch += (() => { answer.tryComplete(reply); () })
          }
        }
      }

      /** Link before executing the body. The caller observes a setup error
        * after the branch has drained. Success hands off its lifetime.
        */
      private def opened[A](uses: Uses, target: Option[Run] = None)(body: Run => F[A]): F[A] = f.delayAsync {
        var current = Option.empty[Run]
        f.guarantee(f.delayAsync {
          val owner = target.fold[Destination](Parent.Caller(this))(Parent.Enclosing(this, _))
          current = gate.commit(branch(uses, driver, owner))
          current match {
            case None => f.fail(new StreamCanceled)
            case Some(child) =>
              f.flatMap(attempt(body(child))) {
                case Success(a) => current = None; f.pure(a)
                case scala.util.Failure(e) =>
                  // A nested opening may return an error after this plan
                  // was already stopped. Route the displaced failure once.
                  val why = child.abnormal(e)
                  gate.commit {
                    val (next, commands) = ScopeMachine.setupFailed(child.state, why)
                    child.state = next
                    child.dispatch(commands)
                  }
                  child.result(throw e)
              }
          }
        })(f.delayAsync {
          // As for an interrupted read: the setup can use a handle of the
          // caller's bracket, so return only after the branch has drained.
          current.fold(f.unit) { child =>
            gate.commit { child.delivery.event(DeliveryMachine.Event.Withdraw); child.stop() }
            f.recover(child.awaitReleased()) { case _ => () }
          }
        })
      }

      def open[A](stream: Stream[F, A]): F[Cursor[F, A]] = opened(Map.empty) { plan =>
        f.flatMap(plan.start(stream)) { node =>
          f.map(plan.acquire(logical)) { case (id, _) =>
            val reader = new Reader(this, plan, id, node)
            gate.synchronized {
              if (outcome(plan.state).isDefined) reader.detach()
              else plan.onEnd += (_ => _ => reader.detach())
            }
            reader
          }
        }
      }

      def source[A](input: Resource[F, Input[F, A]]): F[Opened[A]] =
        f.map(acquire(input)) { case (id, in) => new Leaf(this, id, in) }

      def usingPlan[R, A](resource: Resource[F, R], plan: R => Stream[F, A]): F[Opened[A]] =
        f.flatMap(acquire(resource)) { case (id, value) =>
          val session = Map(this -> Set(id))
          opened(session, Some(stopTarget)) { inner =>
            val build = inner.callback(Map.empty)(f.delay(plan(value)))
            f.map(f.flatMap(build)(inner.start)) { node =>
              new Node[F, A, Uses] {
                def next(): F[Option[Item[A, Uses]]] = f.flatMap(node.next()) {
                  case Some(item) => f.pure(Some(Item(item.value, item.uses.updated(Run.this, Set(id)))))
                  case None => f.flatMap(inner.finish(Exit.Completed)) { _ =>
                    f.flatMap(inner.result(()))(_ => f.map(retire(id))(_ => None))
                  }
                }
              }
            }
          }
        }

      def offer[A](input: Resource[F, Input[F, A]]): F[OneShot[F, A]] = opened(Map.empty) { issuer =>
        f.map(issuer.acquire(input)) { case (id, _) => new Offer[A](issuer, id) }
      }

      def claim[A](token: OneShot[F, A]): F[Opened[A]] = f.delayAsync {
        val offered = token.asInstanceOf[Offer[A]]
        val issuer = offered.issuer
        if (issuer.runtime ne runtime) f.fail(new IllegalArgumentException("Offer belongs to another runtime"))
        else opened(Map.empty, Some(stopTarget)) { segment =>
          f.delay {
            gate.together(issuer.gate) {
              if (!segment.accepting) throw new StreamCanceled
              val transfer = OfferMachine.claim(issuer.state, offered.id, segment.state)
                .getOrElse(throw new IllegalStateException("The input is no longer available"))
              issuer.state = transfer.issuer
              segment.state = transfer.segment
              // Only offer[A] can issue this id, for an Input[F, A]. The
              // handle moves with the value. No payload stays on the token.
              val handle = issuer.handles.remove(offered.id).get
              segment.handles(transfer.id) = handle
              issuer.stops(transfer.link) = b => b += (() => gate.commit {
                // Invalidate only a traversal still consuming this segment.
                if (segment.accepting) stopTarget.stop()
              })
              segment.onEnd += (_ => b => b += (() => issuer.gate.commit {
                issuer.leave(transfer.link, Outcome(Exit.Completed))
              }))
              val leaf = new Leaf(segment, transfer.id, handle.value.asInstanceOf[Input[F, A]])
              new Node[F, A, Uses] {
                def next(): F[Option[Item[A, Uses]]] = f.flatMap(leaf.next()) {
                  case None =>
                    f.flatMap(segment.finish(Exit.Completed))(_ => segment.result(None))
                  case some => f.pure(some)
                }
              }
            }
          }
        }
      }

      def queue[A](capacity: Capacity): F[Queue[F, A]] = {
        val resource = Resource[F, Mailbox[A]](
          _.acquire(f.delay(new Mailbox(new StreamQueue(f, capacity, () => accepting))))(_.queue.cancel()),
          _.queue.cancel(), _ => f.unit
        )
        f.map(acquire(resource))(_._2)
      }

      def dequeue[A](queue: Queue[F, A]): F[Opened[A]] = {
        val mailbox = queue.asInstanceOf[Mailbox[A]]
        if (mailbox.runtime ne runtime) f.fail(new IllegalArgumentException("Queue belongs to another runtime"))
        else source(mailbox.queue.input(() => accepting))
      }

      def hub[A](input: Stream[F, A], capacity: Capacity): F[Hub[F, A]] = opened(Map.empty) { owner =>
        f.flatMap(owner.open(input)) { reader =>
          f.flatMap(owner.acquire(logical)) { case (id, _) =>
            val shared = new Shared[A](owner, id, capacity)
            if (shared.start(reader)) f.pure(shared) else f.fail(new StreamCanceled)
          }
        }
      }

      def subscribe[A](hub: Hub[F, A]): F[Opened[A]] = {
        val shared = hub.asInstanceOf[Shared[A]]
        if (shared.owner.runtime ne runtime) f.fail(new IllegalArgumentException("Hub belongs to another runtime"))
        else {
          val lane = Resource[F, HubLane[F, A]](
            _.acquire(f.delay(shared.attach()))(_.detach()), _.detach(), _.detach()
          )
          f.map(acquire(lane)) { case (id, in) => new Leaf(this, id, in) }
        }
      }
    }

    private def logical = Resource[F, Unit](_.acquire(f.unit)(_ => f.unit), _ => f.unit, _ => f.unit)
    private final class Offer[A](val issuer: Run, val id: Id) extends LiveOffer[F, A]
    /** A single producer owns the fanout and its read credit. The producer's
      * tree boundary orders subscription, publication, stop and retirement.
      * A subscriber only enters this boundary after releasing its own.
      */
    private final class Shared[A](val owner: Run, id: Id, capacity: Capacity) extends LiveHub[F, A] {
      import StreamRoutingMachine.{Lane, Phase, Pull}
      import HubMachine.Event.*
      private var state = HubMachine.initial[A](capacity)
      private val replies = mutable.Map.empty[Pull, Effect.Promise[Option[A]]]
      private var waiting = Option.empty[Effect.Promise[Boolean]]
      private var producer = List.empty[(Run, Work)]

      def start(reader: Cursor[F, A]): Boolean = boundary.commit {
        owner.enter(Map(owner -> Set(id)), b => change(Stop)(using b)).exists { tickets =>
          producer = tickets
          batch += (() => owner.driver.submit(() => run(reader)))
          true
        }
      }

      private def wake()(using Batch): Unit = waiting.foreach { resume =>
        val (next, answer) = HubMachine.credit(state)
        state = next
        answer.foreach { read =>
          waiting = None
          batch += (() => resume(Right(read)))
        }
      }

      // The loop belongs to the producer, never to the first subscriber.
      // Only its exit publishes a terminal answer. Stopping the owner also
      // stops its upstream cursor, including any physical read in progress.
      private def run(reader: Cursor[F, A]): F[Unit] = {
        lazy val turns = new StreamLoop
        def credit = f.promise[Boolean](cb => boundary.commit { waiting = Some(cb); wake() })
        def loop(): F[Unit] = f.flatMap(credit) {
          case false => f.unit
          case true =>
            val item = reader.pull()
            f.flatMap(item) {
              case None => f.unit
              case Some(value) =>
                boundary.commit(change(Value(value)))
                turns.again(item)(loop())
            }
        }
        rt.backend.inline(loop(), f.unit) { result =>
          boundary.commit {
            result match {
              case TaskExit.Completed   => change(End)
              case TaskExit.Canceled    => change(Fail(new StreamCanceled))
              case TaskExit.Failed(e)   => change(Fail(e))
              case TaskExit.Rejected(e) => change(Fail(e))
            }
          }
        }
      }

      private def change(event: HubMachine.Event[A])(using Batch): Unit = {
        val decision = HubMachine.step(state, event)
        state = decision.state
        decision.report.foreach(e => batch += (() => guardReport(report, e)))
        decision.cancel.foreach { pull =>
          val resume = replies.remove(pull).get
          batch += (() => resume(Left(new StreamCanceled)))
        }
        decision.deliveries.foreach { d =>
          val resume = replies.remove(d.pull).get
          batch += (() => resume(d.result))
        }
        wake()
        decision.release match {
          case HubMachine.Release.Retire if permits(owner.state, id) =>
            owner.left(producer, Outcome(Exit.Completed))
            owner.waitRetired(id, () => boundary.commit { owner.decide(SE.Finish(Exit.Completed)); () }, _ => ())
            owner.decide(SE.End(id))
            ()
          case HubMachine.Release.Withdraw => owner.left(producer, Outcome(Exit.Completed))
          case _ => ()
        }
      }

      def attach(): HubLane[F, A] = {
        val key = new Lane
        boundary.commit {
          state.routing.phase match {
            case Phase.Open => change(Attach(key))
            case Phase.Canceled => throw new StreamCanceled
            case _ => throw new IllegalStateException("Hub is closed")
          }
        }
        new HubLane[F, A](
          pull => f.promise(cb => boundary.commit {
            replies(pull) = cb
            change(Read(key, pull))
          }),
          (pull, error) => boundary.commit(change(Exited(key, pull, error))),
          () => f.delay(boundary.commit(change(Detach(key))))
        )
      }
    }
    private final class Mailbox[A](val queue: StreamQueue[F, A]) extends LiveQueue[F, A] {
      val runtime = rt
      def offer(value: A): F[Boolean] = queue.offer(value)
      def stop(): F[Unit] = queue.stop()
    }

    private final class Factory[A](run: Run, id: Id, resource: Resource[F, A]) extends Reservation[F, A] {
      import OpeningMachine.{Command as OC, Event as OE}
      private var state = OpeningMachine.State.Ready
      private val ready = Promise[(Id, A)]()
      private var held = Option.empty[A]
      private val invalid = new Failure(new IllegalStateException("Factory returned without a handoff"))
      private var creationFailure = Option.empty[Abnormal]
      val job = new Job[Unit](run, exit => b => {
        val actual = (creationFailure, exit) match {
          case (Some(failed: Exit.Failed), Exit.Failed(c)) if error(failed.cause) eq error(c) => failed
          case _ => exit
        }
        send(OE.Returned(actual))(using b)
        ()
      })

      private def send(event: OE)(using Batch): OC = {
        val (next, command) = OpeningMachine.step(run.state, id, invalid, state, event)
        state = next
        command match {
          case OC.Stop(why) => run.decide(SE.Finish(why))
          case OC.Resolve(result, other) =>
            other.foreach(c => batch += (() => guardReport(report, error(c))))
            val actions = run.resolved(id, result)
            val reply =
              if (actions.contains(SC.Admit(id))) Success(id -> held.get)
              else scala.util.Failure(reason(ScopeMachine.exit(run.state).getOrElse(Exit.Canceled)))
            batch += (() => { ready.tryComplete(reply); () })
          case _ => ()
        }
        command
      }

      def onStop(signal: => F[Unit]): F[Unit] = f.delay {
        if (!boundary.commit(run.register(id, () => signal))) throw new StreamCanceled
      }

      def acquire(create: => F[A])(rollback: A => F[Unit]): F[Unit] = f.delayAsync {
        var begun = false
        f.guarantee(f.delayAsync {
          begun = boundary.commit(send(OE.Begin) == OC.Create)
          if (!begun) f.fail(new StreamCanceled)
          else {
            // Capture a failure inside the protected creator. A pending
            // native interruption can otherwise replace it at join.
            def record(e: Throwable): Unit =
              if (creationFailure.isEmpty) creationFailure = Some(run.abnormal(e))
            def observed = rt.backend.observeFailure(application(create))(record)
            val transfer = rt.backend.handoff(observed)(a => boundary.commit {
              held = Some(a)
              run.install(id, resource, a)
              send(OE.Deposited)
              ()
            }, rollback)
            rt.backend.observeFailure(transfer)(record)
          }
        })(f.delay {
          if (begun) boundary.commit {
            if (held.isEmpty) send(OE.Failed(creationFailure.getOrElse(Exit.Canceled)))
            ()
          }
        })
      }

      def open(): F[(Id, A)] = {
        // Only a secondary failure already reported by Resolve can give
        // way to the primary answer. A stop or an early return while the
        // creator is still running must propagate immediately.
        def reported(e: Throwable): Boolean = boundary.synchronized {
          state match {
            case OpeningMachine.State.Done(Some(cause)) => error(cause) eq e
            case _ => false
          }
        }
        val finished = f.recover(job.perform(application(resource.open(this)))) { case e if reported(e) => () }
        f.flatMap(finished)(_ => await(ready))
      }
    }

    /** A read enters inside the observed worker. Its return and retirement
      * decision commit together. The release acknowledgment may come later.
      */
    private final class Leaf[A](run: Run, id: Id, input: Input[F, A] | HubLane[F, A]) extends Node[F, A, Uses] {
      import PullMachine.{Command as PC}
      private var cursor: PullMachine.State = PullMachine.State.Idle

      def next(): F[Option[Item[A, Uses]]] = f.delayAsync {
        val done = Promise[Option[Item[A, Uses]]]()
        var started = Option.empty[ReadMachine.Ticket]
        var laneExit = Option.empty[Option[Throwable] => Unit]
        var value = Option.empty[A]
        def work: F[Unit] = {
          val begin = boundary.commit {
            ReadMachine.begin(run.state, id, cursor, new PullMachine.Demand, new PullMachine.Turn) match {
              case Right(read) =>
                run.state = read.scope
                cursor = read.cursor
                started = Some(read.ticket)
                PC.Read
              case Left(action) => action
            }
          }
          begin match {
            case PC.Read =>
              val read = application(input match {
                case lane: HubLane[F, A] =>
                  val pull = new StreamRoutingMachine.Pull
                  laneExit = Some(lane.exited(pull, _))
                  lane.read(pull)
                case ordinary: Input[F, A] => ordinary.read()
              })
              f.map(read)(v => value = v)
            case PC.DeliverEnd(_) => f.unit
            case _ => f.fail(new StreamCanceled)
          }
        }
        rt.backend.inline(work, await(done)) { exit =>
          boundary.commit {
            val result = run.taskExit(exit)
            started match {
              case None =>
                val reply = if (result == Exit.Completed) Success(None) else scala.util.Failure(reason(result))
                batch += (() => { done.tryComplete(reply); () })
              case Some(ticket) =>
                val physical = result match {
                  case Exit.Completed if value.isDefined => ReadMachine.Result.Value
                  case Exit.Completed => ReadMachine.Result.End
                  case Exit.Canceled => ReadMachine.Result.Canceled
                  case Exit.Failed(c) => ReadMachine.Result.Failed(c)
                }
                val next = ReadMachine.finish(run.state, cursor, ticket, physical)
                // Preserve the actual outcome through a racing detach. Notify
                // the producer before waking the subscriber, never under its lock.
                laneExit.foreach { exited =>
                  val failure = physical match {
                    case ReadMachine.Result.Failed(c) => Some(error(c))
                    case _ => None
                  }
                  batch += (() => exited(failure))
                }
                run.state = next.scope
                cursor = next.cursor
                next.reply match {
                  case PC.Deliver(_) =>
                    val item = Item(value.get, Map(run -> Set(id)))
                    batch += (() => { done.trySuccess(Some(item)); () })
                  case _ if cursor.isInstanceOf[PullMachine.State.Ending] && run.accepting =>
                    run.waitRetired(id, () => {
                      boundary.commit { cursor = PullMachine.onScope(id, cursor, SC.Retired(id))._1 }
                      done.trySuccess(None)
                      ()
                    }, e => { done.tryFailure(e); () })
                  case _ =>
                    val why = ScopeMachine.exit(run.state).getOrElse(result)
                    batch += (() => { done.tryFailure(reason(why)); () })
                }
                run.dispatch(next.actions)
            }
          }
        }
      }
    }

    /** One independently interruptible worker for a manual pull or a whole
      * sequential loop. Inline steps inherit changes to fiber-local state.
      */
    private final class Reader[A](parent: Run, plan: Run, id: Id, initialNode: Opened[A]) extends LiveCursor[F, A] {
      import PullMachine.{Command as PC, Event as PE, State as ReaderState, *}
      private var cursor: ReaderState = ReaderState.Idle
      // Only an admitted worker dereferences the payload. Notify follows
      // its physical exit, even if a caller holds the cursor indefinitely.
      private var node: Option[Opened[A]] = Some(initialNode)
      def detach(): Unit = node = None

      private def move(event: PE): PC = {
        val (next, answer) = PullMachine.step(plan.state, id, cursor, event)
        cursor = next
        answer
      }

      private def take[B](turn: Turn, end: B)(consume: Item[A, Uses] => F[B]): F[B] =
        f.flatMap(node.get.next()) {
          case Some(item) => consume(item)
          case None =>
            if (boundary.commit(move(PE.Eof(turn))) != PC.Retire) f.fail(new StreamCanceled)
            else f.map(plan.retire(id)) { _ =>
              boundary.commit {
                cursor = PullMachine.onScope(id, cursor, SC.Retired(id))._1
              }
              end
            }
        }

      private def execute[B](first: Demand, end: B)(read: Turn => F[B]): F[B] = f.delayAsync {
        // This call can withdraw only until handoff. The job owns the
        // work ticket independently through its actual exit.
        var pending = Option.empty[Job[B]]
        // The enclosing bracket can close a handle used by this worker as
        // soon as we return. Stop the traversal and join it outside the lock.
        // Its caller is in the parent and is never part of this wait.
        def withdraw(): F[Unit] = f.delayAsync {
          if (pending.isEmpty) f.unit
          else {
            boundary.commit {
              plan.abandonResult()
              plan.stop()
            }
            f.recover(plan.awaitReleased()) { case _ => () }
          }
        }

        val turn = new Turn
        f.guarantee(f.delayAsync {
          val admission = boundary.commit {
            if (!parent.accepting) PC.Refuse
            else if (cursor == ReaderState.Exhausted) PC.DeliverEnd(first)
            else move(PE.Begin(first, turn)) match {
              case PC.Read =>
                pending = plan.admitJob[B](_ => nothing)
                PC.Read
              case other => other
            }
          }
          admission match {
            case PC.Busy => f.fail(new IllegalStateException("One read at a time"))
            case PC.DeliverEnd(_) => f.pure(end)
            case PC.Read =>
              f.flatMap(attempt(pending.get.perform(read(turn)))) { answer =>
                // A manual pull stays pending through backend delivery.
                // Only this turn can hand off the value and disarm withdrawal
                // together. A loop delivers each step inside its worker.
                val delivered = answer.isSuccess && boundary.commit {
                  if (cursor != ReaderState.Exhausted && move(PE.Value(turn)) == PC.Deliver(first)) {
                    pending = None
                    true
                  } else false
                }
                if (delivered) f.fromTry(answer)
                else {
                  val why = answer.fold(plan.abnormal, _ => Exit.Completed)
                  f.flatMap(plan.finish(why))(_ => plan.result(answer.get))
                }
              }
            case _ => f.fail(reason(boundary.commit(ScopeMachine.exit(plan.state)).getOrElse(Exit.Canceled)))
          }
        })(withdraw())
      }

      def pull(): F[Option[A]] = execute[Option[A]](new Demand, None) { turn =>
        take[Option[A]](turn, None)(item => f.pure(Some(item.value)))
      }

      def foreach(consume: A => F[Unit]): F[Unit] = foldEffect(())((_, a) => consume(a))
      def fold[B](zero: B)(combine: (B, A) => B): F[B] = foldEffect(zero)((b, a) => f.delay(combine(b, a)))

      private def foldEffect[B](zero: B)(combine: (B, A) => F[B]): F[B] = f.delayAsync {
        val turns = new StreamLoop
        val first = new StepDemand
        def loop(state: B, step: StepDemand, turn: Turn): F[B] = take(turn, state) { item =>
          // The loop worker already holds its own ticket. Only borrowed
          // resources require additional uses spanning the callback.
          val callback =
            if (boundary.commit(move(PE.Value(turn))) != PC.Deliver(step)) f.fail(new StreamCanceled)
            else if (item.uses.isEmpty) application(combine(state, item.value))
            else plan.callback(item.uses)(combine(state, item.value))
          f.flatMap(callback) { next =>
            val demand = new StepDemand
            val following = new Turn
            val more = boundary.commit {
              move(PE.StepExited(step)) == PC.Continue && move(PE.Begin(demand, following)) == PC.Read
            }
            if (!more) f.fail(new StreamCanceled)
            else turns.again(callback)(loop(next, demand, following))
          }
        }
        execute(first, zero)(turn => loop(zero, first, turn))
      }
    }
  }
}
