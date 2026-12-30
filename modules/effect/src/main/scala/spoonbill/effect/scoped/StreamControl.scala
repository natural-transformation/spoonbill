package spoonbill.effect.scoped

import scala.collection.mutable
import scala.concurrent.{ExecutionContext, Future, Promise}
import scala.util.control.NonFatal
import spoonbill.effect.Effect
import java.util.concurrent.atomic.AtomicReference

private[scoped] object StreamControl {
  type Batch = mutable.ArrayBuffer[() => Unit]
  type Action = Batch => Unit

  def await[F[_], A](p: Promise[A])(using f: Effect[F]): F[A] =
    p.future.value match {
      case Some(value) => f.fromTry(value)
      case None => f.promise(cb => p.future.onComplete(v => cb(v.toEither))(ExecutionContext.parasitic))
    }

  /** Only a transfer ever needs two otherwise independent root monitors. */
  final class Boundary {
    def commit[A](body: Batch ?=> A): A = {
      val actions = mutable.ArrayBuffer.empty[() => Unit]
      val result = synchronized(body(using actions))
      actions.foreach(_())
      result
    }
    def together[A](other: Boundary)(body: => A): A = {
      val left = System.identityHashCode(this)
      val right = System.identityHashCode(other)
      if (this eq other) synchronized(body)
      else if (left < right) synchronized(other.synchronized(body))
      else if (right < left) other.synchronized(synchronized(body))
      else Boundary.synchronized(synchronized(other.synchronized(body)))
    }
  }
  private object Boundary

  /** The consumer's caller drives cleanup so native tasks inherit the
    * context of the run. A strict Future has no fiber to wake.
    * The scope's outcome alone decides when draining is complete.
    */
  final class Driver[F[_]](executor: ExecutionContext)(using f: Effect[F]) {
    private val strict = f.unit.isInstanceOf[Future[?]]
    private val todo = mutable.Queue.empty[() => F[Unit]]
    private var bell = Promise[Unit]()

    def wake(): Unit = if (!strict) {
      val old = synchronized {
        val before = bell
        bell = Promise[Unit]()
        before
      }
      old.trySuccess(())
      ()
    }

    def submit(task: () => F[Unit]): Unit =
      if (strict) {
        // A Future producer or finalizer owns a ticket before dispatch.
        // Even an executor that enqueues and then throws must run it once.
        val once = new Entry(task)
        val run: Runnable = () => scala.concurrent.blocking { once.start(); () }
        try executor.execute(run)
        catch {
          case NonFatal(error) =>
            ExecutionContext.global.execute(run)
            guardReport(executor.reportFailure, error)
        }
      }
      else {
        synchronized(todo.enqueue(task))
        wake()
      }

    // A hook can throw after scheduling. The original and the fallback
    // contend for the same entry so only one can touch the handle.
    private final class Entry(task: () => F[Unit]) {
      import TaskMachine.State
      val entry = new AtomicReference(State.Starting)
      def start(): F[Unit] =
        if (entry.compareAndSet(State.Starting, State.Running)) task() else f.unit
    }

    private def launch(start: () => F[Unit]): F[Unit] = {
      val entry = new Entry(start)
      def once = f.delayAsync(entry.start())
      f.recoverF(f.map(f.delayAsync(f.start(once)(executor)))(_ => ())) { case error =>
        f.delay {
          f.runAsync(once)(_.left.foreach(executor.reportFailure))
          executor.reportFailure(error)
        }
      }
    }

    def drive(done: => Boolean): F[Unit] =
      if (strict) f.unit
      else f.flatMap(f.uncancelable(f.delayAsync {
        val (signal, queued) = synchronized((bell, todo.dequeueAll(_ => true).toList))
        val launched = queued.foldLeft(f.unit) { (before, start) =>
          f.flatMap(before)(_ => launch(start))
        }
        f.map(launched)(_ => signal)
      })) { signal =>
        if (done) f.unit else f.flatMap(await(signal))(_ => drive(done))
      }
  }

  final class Failure(val error: Throwable) extends ScopeMachine.Cause

  def error(cause: ScopeMachine.Cause): Throwable = cause.asInstanceOf[Failure].error

  def reason(exit: ScopeMachine.Exit): Throwable = exit match {
    case ScopeMachine.Exit.Failed(c) => error(c)
    case _ => new StreamCanceled
  }

  def guardReport(report: Throwable => Unit, error: Throwable): Unit =
    try report(error) catch { case NonFatal(_) => () }
}
