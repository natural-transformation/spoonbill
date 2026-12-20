package spoonbill.state.ownership

import java.util.concurrent.TimeoutException
import scala.collection.mutable
import scala.concurrent.ExecutionContext
import scala.util.control.NonFatal
import spoonbill.effect.Effect
import StorageProtocol.*

/** Per-epoch deadlines, sampled under the same lock as ownership. A
  * component drain and one receipt lookup can overlap on each view.
  * Neither uses a worker reserved for renewal or exact owner release.
  */
private[ownership] final class RemoteEdits[F[_]](
  lease: RemoteLease, budget: Millis, maximum: Int, notifications: ExecutionContext
)(using F: Effect[F]) {
  private val deadlines = mutable.LinkedHashMap.empty[Watch, Long]
  private val retries = mutable.LinkedHashSet.empty[Watch]

  private sealed abstract class Watch(val drain: Drain) {
    var failure = Option.empty[Throwable]
  }
  private final class Job(
    view: Drain, val run: () => F[Unit], val deleting: Boolean, val complete: Effect.Promise[Unit]
  ) extends Watch(view) {
    // A delayed callback from an earlier attempt cannot finish a retry.
    var running = Option.empty[AnyRef]
  }
  private final class Lookup(
    view: Drain, val pending: () => Boolean, val run: () => F[Result]
  ) extends Watch(view)

  def check(now: Long, tick: Boolean): List[() => Unit] = {
    def due(start: Long): Boolean = now - start < 0 || now - start >= budget.value * 1000000
    val actions = List.newBuilder[() => Unit]
    while (deadlines.headOption.exists(pair => due(pair._2))) {
      val watch = deadlines.head._1
      watch match {
        // The cell publishes a receipt before the effect runtime invokes
        // the observer. That delivery gap cannot expire a settled edit.
        case lookup: Lookup if !lookup.pending() => lookup.drain.forgetLookup()
        // A baseline still awaiting a retry has no unanswered submission.
        // Return its last refusal and allow a later render to load it.
        case job: Job if !job.deleting && job.running.isEmpty && job.failure.isDefined =>
          val finish = job.drain.finish(job, now, Left(job.failure.get))
          actions += (() => async(finish()))
        case _ =>
          val error = new TimeoutException(s"Remote view edit unresolved after ${budget.value} ms")
          watch.failure.foreach(error.initCause)
          // Fencing detaches both watches and every queued component.
          actions += watch.drain.fence(now, error)
      }
    }
    if (tick && retries.nonEmpty) {
      retries.foreach {
        case lookup: Lookup => actions += (() => lookup.drain.attempt(lookup))
        case job: Job => actions += (() => job.drain.dispatch(job))
      }
      retries.clear()
    }
    actions.result()
  }

  private def async(body: => Unit): Unit = ExecutionContext.global.execute(() => body)

  final class Drain(val fence: (Long, Throwable) => () => Unit) extends RemoteStateManager.Supervisor[F] {
    private val jobs = mutable.Queue.empty[Job]
    private var lookup = Option.empty[Lookup]
    private var closed = Option.empty[Throwable]
    private var onFailure = Option.empty[Throwable => Unit]
    private var onRefresh = Option.empty[() => Unit]

    def observe(refresh: () => Unit, failed: Throwable => Unit): Unit = {
      val error = lease.within { (_, _) =>
        if (closed.isEmpty) {
          require(onFailure.isEmpty, "One application per live view")
          onRefresh = Some(refresh)
          onFailure = Some(failed)
        }
        closed
      }.getOrElse(Some(new StateRepository.Rejected(Rejection.Lost)))
      error.foreach(cause => notifications.execute(() => failed(cause)))
    }

    def refresh(): Unit =
      lease.within((_, _) => onRefresh).flatten.foreach(run => async(run()))

    def failed(error: Throwable): Unit =
      lease.within((_, now) => Option.when(closed.isEmpty)(fence(now, error))).flatten.foreach(_())

    // The limit counts the running head. Arm its budget before dispatch.
    // The tail holds thunks, with no futures, workers or edit turns.
    def enqueue(operation: => F[Unit], deleting: Boolean)(complete: Effect.Promise[Unit]): Unit = {
      val job = new Job(this, () => operation, deleting, complete)
      def refuse(error: Throwable): Unit = async(complete(Left(error)))
      val action = lease.within { (_, now) =>
        closed match {
          case Some(lost: StateRepository.Rejected) if lost.reason == Rejection.Lost =>
            lease.metrics.rejected(lost.reason)
            () => refuse(lost)
          case Some(error) => () => refuse(error)
          case None if jobs.size >= maximum =>
            val full = new StateRepository.Rejected(lease.metrics.rejected(Rejection.Capacity))
            val stop = if (deleting) fence(now, full) else () => ()
            () => { stop(); refuse(full) }
          case None =>
            jobs.enqueue(job)
            if (jobs.size == 1) schedule(job, now) else () => ()
        }
      }
      action.fold(refuse(new StateRepository.Rejected(lease.metrics.rejected(Rejection.Lost))))(_())
    }

    private def schedule(job: Job, now: Long): () => Unit = {
      deadlines.update(job, now)
      () => dispatch(job)
    }

    private[RemoteEdits] def dispatch(job: Job): Unit = async {
      val attempt = new Object
      val start = lease.within { (_, _) =>
        val ready = jobs.headOption.contains(job) && job.running.isEmpty
        if (ready) job.running = Some(attempt)
        ready
      }
      if (start.contains(true)) {
        try F.runAsync(F.delayAsync(job.run()))(result => completed(job, attempt, result))
        catch { case NonFatal(error) => completed(job, attempt, Left(error)) }
      }
    }

    private def completed(job: Job, attempt: AnyRef, answer: Either[Throwable, Unit]): Unit =
      lease.within { (_, now) =>
        Option.when(jobs.headOption.contains(job) && job.running.contains(attempt)) {
          job.running = None
          answer match {
            // Only the cell knows that this edit did not apply. A guard
            // or serializer can throw a Rejected of its own.
            case Left(retry: RemoteStateManager.RetryComponent) =>
              job.failure = Some(retry.refusal)
              retries.add(job)
              () => ()
            case Left(error) if job.deleting => fence(now, error)
            case _ => finish(job, now, answer)
          }
        }
      }.flatten.foreach(_())

    private[RemoteEdits] def finish(job: Job, now: Long, answer: Either[Throwable, Unit]): () => Unit = {
      deadlines.remove(job)
      retries.remove(job)
      jobs.dequeue()
      val next = jobs.headOption.map(schedule(_, now))
      () => {
        next.foreach(_())
        job.complete(answer)
      }
    }

    def resolve(pending: () => Boolean, run: () => F[Result]): Unit = {
      val work = new Lookup(this, pending, run)
      val start = lease.within { (_, now) =>
        if (closed.nonEmpty) false
        else {
          // A receipt can grant the next turn before its observer returns.
          // An old callback must never disarm the next lookup.
          forgetLookup()
          lookup = Some(work)
          deadlines.update(work, now)
          true
        }
      }
      if (start.contains(true)) attempt(work)
    }

    private[RemoteEdits] def attempt(work: Lookup): Unit = async {
      if (lease.within((_, _) => lookup.contains(work)).contains(true)) {
        try F.runAsync(F.delayAsync(work.run()))(answer => resolved(work, answer))
        catch { case NonFatal(error) => resolved(work, Left(error)) }
      }
    }

    private def resolved(work: Lookup, answer: Either[Throwable, Result]): Unit =
      lease.within { (_, now) =>
        Option.when(lookup.contains(work)) {
          answer match {
            case Right(Result.Unknown | Result.Rejected(Rejection.Lost)) =>
              fence(now, new StateRepository.Rejected(Rejection.Lost))
            case Right(_) =>
              forgetLookup()
              () => ()
            case Left(error: StateRepository.CallFailure) if error.invalidatesLease =>
              forgetLookup()
              () => lease.invalidate(error)
            case Left(error) =>
              work.failure = Some(error)
              retries.add(work)
              () => ()
          }
        }
      }.flatten.foreach(_())

    private[RemoteEdits] def forgetLookup(): Unit = {
      lookup.foreach { work => deadlines.remove(work); retries.remove(work) }
      lookup = None
    }

    /** Detach under the epoch lock. No user or storage work runs here. */
    def detach(failure: Option[Throwable]): () => Unit = {
      val error = failure.getOrElse(new StateRepository.Rejected(Rejection.Lost))
      closed = Some(error)
      forgetLookup()
      jobs.headOption.foreach { job => deadlines.remove(job); retries.remove(job) }
      val pending = jobs.dequeueAll(_ => true)
      val report = onFailure
      onFailure = None
      onRefresh = None
      () => {
        failure.foreach(cause => report.foreach(callback => notifications.execute(() => callback(cause))))
        pending.foreach(job => async(job.complete(Left(error))))
      }
    }
  }
}
