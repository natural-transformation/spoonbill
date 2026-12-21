package spoonbill.state.ownership

import java.util.concurrent.atomic.AtomicBoolean
import scala.collection.mutable
import scala.concurrent.{ExecutionContext, Promise}
import scala.util.control.{NoStackTrace, NonFatal}
import spoonbill.core.security.ViewKey
import spoonbill.effect.{Effect, Reporter}
import spoonbill.state.StateSerializer
import StorageProtocol.*
import RemoteRenderMachine.*

private[spoonbill] object RemoteRender {
  final case class Settings(maxRenders: Int, renderWithin: Millis, sweepLimit: Int) {
    require(maxRenders > 0 && sweepLimit > 0)
    require(renderWithin != null && renderWithin.value <= Long.MaxValue / 1000000)
  }

  private final class Refused(val reason: Rejection) extends RuntimeException with NoStackTrace
}

/** One render supervisor per epoch. Only storage calls run on the supplied
  * workers. The caller owns both the application effects and their cancellation.
  */
private[spoonbill] final class RemoteRender[F[_]](
  lease: RemoteLease,
  renders: RenderRepository,
  cleanup: StateRepository[[A] =>> A],
  renderWorker: ExecutionContext,
  cleanupWorker: ExecutionContext,
  settings: RemoteRender.Settings,
  reporter: Reporter
)(using F: Effect[F]) {
  import RemoteRender.*

  require(lease != null && renders != null && cleanup != null && settings != null && reporter != null)
  private val metrics = lease.metrics
  require((renderWorker ne cleanupWorker) && List(renderWorker, cleanupWorker).forall(w =>
    w != null && (w ne ExecutionContext.parasitic) && (w ne ExecutionContext.global)))
  require(renders.limits == cleanup.limits, "Render and cleanup must share the same limits")
  require(settings.renderWithin.value <= renders.limits.commitWithin.value + renders.limits.retryFor.value,
    "The render deadline must fit in the receipt window")

  private val primary = new RemoteDispatch(lease, renderWorker, settings.maxRenders)
  private val retiring = new RemoteDispatch(lease, cleanupWorker, settings.maxRenders)
  private val maintenance = new RemoteDispatch(lease, cleanupWorker, 1)
  private val sweeping = new AtomicBoolean()
  private val active = mutable.LinkedHashMap.empty[Slot, Long]
  private val budget = settings.renderWithin.value * 1000000

  lease.superviseRenders(new RemoteLease.Renders {
    def check(now: Long, tick: Boolean): List[() => Unit] = {
      // A render can expire without jeopardizing a view. Even an unknown
      // reserve or publish has a store deadline independent of renewal.
      def due: Boolean = active.headOption.exists { case (_, start) => now - start < 0 || now - start >= budget }
      if (!tick && !due) Nil
      else {
        val actions = List.newBuilder[() => Unit]
        while (due) actions += active.head._1.close(Rejection.Expired)
        if (tick && sweeping.compareAndSet(false, true)) actions += (() => sweep())
        actions.result()
      }
    }

    def stopped(): Unit = {
      // The terminal lease has excluded all further updates.
      while (active.nonEmpty) active.head._1.close(Rejection.Lost)()
    }
  }, renderWorker, cleanupWorker)

  /** The builder must buffer all output. No application callback or
    * serializer is repeated when a storage reply is lost.
    */
  def renderLoaded[S: StateSerializer, A](key: ViewKey, freshFor: Millis)(load: => F[S])(
    build: (PageRef, S) => F[A]
  ): F[Either[Rejection, A]] = F.delayAsync {
    require(key != null && freshFor != null)
    val slot = new Slot
    // Delivery can lose a race with shutdown, expiry or cancellation.
    // Count the original refusal where the worker or the slot decides it.
    def reject(reason: Rejection): F[Either[Rejection, A]] = F.pure(Left(reason))
    def after[B](call: F[Either[Rejection, B]])(next: B => F[Either[Rejection, A]]): F[Either[Rejection, A]] =
      F.flatMap(call) {
        case Left(reason) => reject(reason)
        case Right(value) => F.delayAsync(slot.refusal.fold(next(value))(reject))
      }
    def prepare(token: RenderToken, state: S): F[Either[Rejection, A]] = after(slot.check(token)) { _ =>
      val encoded = summon[StateSerializer[S]].serialize(state)
      if (encoded.length > renders.limits.bytesPerPage) reject(metrics.rejected(Rejection.Capacity))
      else {
        val bytes = encoded.toVector
        after(slot.check(token)) { _ =>
          F.flatMap(build(token.page, state)) { response =>
            after(slot.publish(token, bytes, freshFor))(_ => F.pure(Right(response)))
          }
        }
      }
    }
    F.guarantee(F.delayAsync {
      after(slot.reserve(key))(token => F.flatMap(load)(state => prepare(token, state)))
    })(F.delay(slot.finish()))
  }

  private def invalid(): Nothing = {
    val error = new IllegalStateException("Invalid remote render reply")
    lease.invalidate(error)
    throw error
  }

  private def refuse(reason: Rejection): Nothing = {
    if (reason == null) invalid()
    if (reason == Rejection.Lost) lease.invalidate(new StateRepository.Rejected(reason))
    throw new Refused(reason)
  }

  // A transient read or admission may retry once. A submitted commit or
  // cancellation retries only its own id. Never retry a broken authority.
  private def attempt[A](before: => Unit, submitted: Boolean = false)(call: => A): A = {
    def retry(error: Throwable): Boolean = error match {
      case _: Refused => false
      case failure: StateRepository.CallFailure =>
        !failure.invalidatesLease && (submitted || failure.retryableBeforeSubmission)
      case _ => submitted
    }

    def once(): A = {
      before
      try call
      catch {
        case error: StateRepository.CallFailure if error.invalidatesLease =>
          lease.invalidate(error)
          throw error
      }
    }
    try once()
    catch {
      case NonFatal(first) if retry(first) =>
        try once()
        catch {
          case NonFatal(last) =>
            if (first ne last) last.addSuppressed(first)
            throw last
        }
    }
  }

  private final class Slot {
    // All transitions and the pending storage waiter share the lease lock.
    private var state: State = State.Empty
    private var waiting = Option.empty[Rejection => Unit]

    // A refused reserve never reaches publish, so at most one refused
    // receipt can race its cancellation. Either worker can see it first.
    private val refusalCounted = new AtomicBoolean()
    private def observe(answer: Result): Result = {
      answer match {
        case Result.Rejected(reason) if refusalCounted.compareAndSet(false, true) => metrics.rejected(reason)
        case _ => ()
      }
      answer
    }

    private def cancel(id: OperationId): Result = {
      val answer = observe(attempt((), submitted = true)(metrics.submitted(cleanup.cancel(id))))
      if (answer == Result.Rejected(Rejection.Lost)) lease.invalidate(new StateRepository.Rejected(Rejection.Lost))
      answer
    }

    def close(reason: Rejection): () => Unit = {
      val (closed, work) = state.close(reason)
      state = closed
      active.remove(this)
      val wake = waiting
      waiting = None
      () => { wake.foreach(_(reason)); work.foreach(retire(_, cancel)) }
    }

    def finish(): Unit = lease.within((_, _) => close(Rejection.Cancelled)).foreach(_())

    def refusal: Option[Rejection] =
      lease.within((_, _) => state.refusal).getOrElse(Some(Rejection.Lost))

    private def ensure(): Unit = refusal.foreach(reason => throw new Refused(reason))

    private def change(f: State => Option[State]): State = {
      val next = lease.within { (_, _) =>
        if (state.refusal.isDefined) Some(state)
        else f(state).map { updated => state = updated; updated }
      }.getOrElse(throw new Refused(Rejection.Lost)).getOrElse(invalid())
      next.refusal.foreach(reason => throw new Refused(reason))
      next
    }

    private def submit[A](body: => A): F[Either[Rejection, A]] = F.promise { resume =>
      val result = Promise[Either[Rejection, A]]()
      result.future.onComplete(answer => resume(answer.toEither))(ExecutionContext.global)
      def stop(reason: Rejection): Unit = { result.trySuccess(Left(reason)); () }
      val stopped = lease.within { (_, _) =>
        if (state.refusal.isEmpty) waiting = Some(stop)
        state.refusal
      }.getOrElse(Some(metrics.rejected(Rejection.Lost)))
      stopped match {
        case Some(reason) => stop(reason)
        case None =>
          val refused = primary.submit {
            try result.trySuccess(Right(body))
            catch {
              case reason: Refused => stop(reason.reason)
              case error: InterruptedException =>
                Thread.currentThread().interrupt()
                lease.invalidate(error)
              case NonFatal(error) => result.tryFailure(error)
            }
          }
          if (refused.isDefined) stop(metrics.rejected(Rejection.Capacity))
      }
    }

    private def commit(command: Command.Reserve | Command.Publish): State = {
      val id = attempt(ensure())(metrics.admitted(renders.admit(command))).fold(refuse, identity)
      change(_.submit(id))
      val result = observe(attempt(ensure(), submitted = true)(metrics.submitted(renders.commit(id))))
      result match {
        // Even a cancelled request may discover loss for every other view.
        case Result.Rejected(Rejection.Lost) => refuse(Rejection.Lost)
        case Result.Pending | Result.Unknown =>
          throw new IllegalStateException("Unresolved remote render commit")
        case _ =>
          val next = change(_.answer(result))
          result match {
            case Result.Rejected(reason) => refuse(reason)
            case _ => next
          }
      }
    }

    private def verify(token: RenderToken, published: Boolean): Unit =
      attempt(ensure())(renders.renderRejection(token, published)) match {
        case None => ()
        case Some(reason @ (Rejection.Lost | Rejection.Stale | Rejection.Expired)) => refuse(metrics.rejected(reason))
        case _ => invalid()
      }

    def reserve(key: ViewKey): F[Either[Rejection, RenderToken]] = F.delayAsync {
      val started = lease.within { (epoch, now) =>
        state = state.start(epoch, key, active.size >= settings.maxRenders)
        if (state.isInstanceOf[State.Started]) active.update(this, now)
        else if (state == State.Closed(Rejection.Capacity)) metrics.capacityRefused()
        epoch
      }
      started match {
        case None => F.pure(Left(metrics.rejected(Rejection.Lost)))
        case Some(epoch) => submit {
          commit(Command.Reserve(epoch, key)) match {
            case State.Held(token) => verify(token, published = false); token
            case _ => invalid()
          }
        }
      }
    }

    def check(token: RenderToken): F[Either[Rejection, Unit]] = submit(verify(token, published = false))

    def publish(token: RenderToken, bytes: Vector[Byte], freshFor: Millis): F[Either[Rejection, Unit]] = submit {
      commit(Command.Publish(token, bytes, freshFor))
      verify(token, published = true)
    }
  }

  private def report(error: Throwable): Unit = ExecutionContext.global.execute(() =>
    try reporter.error("Remote page cleanup failed", error)
    catch { case NonFatal(_) => () }
  )

  private def background(run: => Unit): Unit =
    try run
    catch {
      case _: Refused => () // The lease stopped during a sweep.
      case error: InterruptedException =>
        Thread.currentThread().interrupt()
        lease.invalidate(error)
      case NonFatal(error) => report(error)
    }

  // Cleanup is independent of the original request, even after shutdown.
  // An exact abort cannot remove a fresh page or a successor. If the
  // worker or receipts are full, expiry remains the final backstop.
  private def retire(work: Cleanup, cancel: OperationId => Result): Unit =
    retiring.submit(background {
      work match {
        case Cleanup.Abort(token) => abort(token)
        case Cleanup.CancelReserve(epoch, key, id) =>
          cancel(id) match {
            case Result.Reserved(token) if matches(token, epoch, key, id) => abort(token)
            case Result.Rejected(_) => ()
            case Result.Pending | Result.Unknown => throw new IllegalStateException("Unresolved render reservation")
            case _ => invalid()
          }
        case Cleanup.CancelPublish(token, id) =>
          // A lost cancellation reply does not prevent an exact abort.
          // Abort and publish serialize on the same reservation at the store.
          val answer = try Some(cancel(id))
          catch { case NonFatal(error) => report(error); None }
          if (!answer.contains(Result.Published(token.page))) abort(token)
      }
    }).foreach { error =>
      metrics.capacityRefused()
      report(error)
    }

  private def abort(token: RenderToken): Unit = remove(Command.Abort(token), token.page.store)

  private def checkSweep(): Unit = if (lease.current.isEmpty) throw new Refused(Rejection.Lost)

  private def remove(command: Command.Abort | Command.Expire, store: StoreId): Unit = {
    def check(): Unit = if (command.isInstanceOf[Command.Expire]) checkSweep()
    val id = attempt(check())(metrics.admitted(cleanup.admit(command)))
      .fold(reason => throw new StateRepository.Rejected(reason), identity)
    if (id == null || id.store != store) invalid()
    attempt(check(), submitted = true)(metrics.submitted(cleanup.commit(id))) match {
      case Result.Released if command.isInstanceOf[Command.Expire] => metrics.swept(1)
      // Another sweep or an earlier abort may already have removed the row.
      case Result.Released | Result.Rejected(Rejection.Stale) => ()
      case Result.Rejected(reason) => throw new StateRepository.Rejected(metrics.rejected(reason))
      case _ => throw new IllegalStateException("Unresolved remote page cleanup")
    }
  }

  private def sweep(): Unit = {
    // At most one queued or running sweep. Keep its permit separate from
    // cancelled renders so a sweep cannot take the last abort queue place.
    maintenance.submit {
      try background {
        lease.current.foreach { epoch =>
          val candidates = attempt(checkSweep())(cleanup.expiredCandidates(settings.sweepLimit))
          candidates.iterator.take(settings.sweepLimit).foreach { hint =>
            if (hint.ref.store != epoch.store) invalid()
            remove(Command.Expire(hint), epoch.store)
          }
        }
      } finally sweeping.set(false)
    }.foreach { error =>
      sweeping.set(false)
      metrics.capacityRefused()
      report(error)
    }
  }
}
