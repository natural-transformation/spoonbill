package spoonbill.state.ownership

import avocet.Id
import scala.concurrent.{ExecutionContext, Promise}
import spoonbill.effect.Effect
import spoonbill.state.{StateDeserializer, StateManager, StateSerializer}
import StorageProtocol.*
import StateRepository.{Rejected, decode, historical}

private[spoonbill] object RemoteStateManager {
  private[ownership] final class RetryComponent private[RemoteStateManager] (val refusal: Rejected)
      extends RuntimeException(refusal)

  final class Uncertain(val operation: OperationId, cause: Throwable = null)
      extends IllegalStateException("The state edit needs reconciliation", cause)

  private[ownership] trait Supervisor[F[_]] extends StateManager.ComponentEdits[F] {
    // The per-view queue can refuse a component edit before it reaches
    // the cell. Both must identify the same owner to the waiting loader.
    final val refusals = new StateRepository.OwnerRefusals
    def resolve(pending: () => Boolean, attempt: () => F[Result]): Unit
    def refresh(): Unit
    def failed(error: Throwable): Unit
  }
}

/** One cell per acquisition, shared by every handle for that view. The supervisor
  * owns release and the lease budget. It can retire this cell immediately even
  * while a repository call or application codec is still running.
  */
private[spoonbill] final class RemoteStateManager[F[_]] private[ownership] (
  repository: StateRepository[F],
  claim: Result.Claimed,
  maxQueued: Int,
  supervision: Option[RemoteLease],
  edits: Option[RemoteStateManager.Supervisor[F]] = None
)(using F: Effect[F]) {
  import RemoteStateManager.Uncertain
  import ReadResult.Snapshot

  require(repository != null && claim != null && claim.owner != null && claim.revision > 0 && maxQueued >= 0)
  val owner: Owner = claim.owner
  private[ownership] val refusals = edits.fold(new StateRepository.OwnerRefusals)(_.refusals)
  private val metrics = supervision.fold(spoonbill.Metrics.storage)(_.metrics)

  import StateEditMachine.{Admission, Answer, Failure, State, Step, Submission, Turn}

  private val lock = new Object
  private var state = StateEditMachine.initial(claim.revision)
  private val callbacks = scala.collection.mutable.Map.empty[Turn, Effect.Promise[Unit]]
  private final class Receipt(val id: OperationId) {
    val result = Promise[Result]()
    def await: F[Result] = F.promise { resume =>
      result.future.onComplete(answer => resume(answer.toEither))(ExecutionContext.global)
    }
  }
  private var pendingReceipt = Option.empty[Receipt]

  def uncertain: Option[OperationId] = lock.synchronized(state.uncertain)

  private def error(failure: Failure, cause: Throwable = null, recorded: Boolean = false): Throwable = {
    def refusal(reason: Rejection) = refusals.reject(if (recorded) reason else metrics.rejected(reason))
    failure match {
      case Failure.Refused(reason) => refusal(reason)
      case Failure.RetryComponent(reason) => new RemoteStateManager.RetryComponent(refusal(reason))
      case Failure.Uncertain(id)   => new Uncertain(id, cause)
      case Failure.InvalidSnapshot => new IllegalStateException("Invalid repository snapshot")
    }
  }

  // A paused timer cannot extend local access. Check on the caller as well
  // as retiring all registered cells when the supervisor stops.
  private def checkLease(): Unit =
    if (supervision.exists(handle => !handle.tracks(this))) retire()

  private def inspect[A](read: State => Answer[A]): A = {
    checkLease()
    lock.synchronized(read(state)).fold(reason => throw error(reason), identity)
  }

  // Publish decisions and detach callbacks together. A strict continuation
  // can run a slow codec inline, so wake it off the completing writer's thread.
  private def advance[A](
    decide: State => Step[A], cause: Throwable = null, firstFailure: Option[Throwable] = None
  ): A = {
    checkLease()
    update(decide, cause, firstFailure)
  }

  private def update[A](
    decide: State => Step[A], cause: Throwable, firstFailure: Option[Throwable], explicit: Boolean = false
  ): A = {
    val (answer, wake, retired, abandoned) = lock.synchronized {
      val active = state.phase != StateEditMachine.Phase.Retired
      val step = decide(state)
      state = step.state
      val pending = step.wake.map { case (turn, result) => (callbacks.remove(turn).get, result) }
      val closed = state.phase == StateEditMachine.Phase.Retired
      val abandoned = if (closed) pendingReceipt else None
      if (closed) pendingReceipt = None
      (step.answer, pending, active && closed, abandoned)
    }
    if (retired) {
      supervision.foreach(_.forget(this))
      if (!explicit) edits.foreach(_.failed(refusals.reject(Rejection.Lost)))
    }
    abandoned.foreach(_.result.tryFailure(refusals.reject(metrics.rejected(Rejection.Lost))))
    wake.foreach { case (resume, result) =>
      ExecutionContext.global.execute(() => resume(result.left.map(reason => error(reason))))
    }
    answer.fold({ reason =>
      val failure = error(reason, cause)
      firstFailure.filterNot(_ eq cause).foreach(failure.addSuppressed)
      throw failure
    }, identity)
  }

  /** Stop local use before submitting Release directly to the repository. */
  def retire(): Unit = update(_.retire, null, None, explicit = true)

  // A CE2 or Monix finalizer may run even before registration. Keep its
  // one-shot marker on the caller so the cell needn't retain cancelled turns.
  private final class Registration(component: Boolean) {
    val turn = new Turn(component)
    private var finished = false
    private var submitted = Option.empty[Receipt]

    def enter: F[Unit] = F.promise { resume =>
      checkLease()
      val answer = lock.synchronized {
        val step = state.enter(turn, finished, maxQueued, edits.isDefined)
        state = step.state
        step.answer match {
          case Right(Admission.Queued) =>
            callbacks.update(turn, resume)
            None
          case Right(Admission.Granted) => Some(Right(()))
          case Left(reason) => Some(Left(error(reason)))
        }
      }
      answer.foreach(resume)
    }

    // Install the receipt before exposing Blocked. Cancellation can be
    // the only signal the supervisor gets, including during a retry.
    private def finish(): Unit = {
      var start = Option.empty[Receipt]
      advance { current =>
        finished = true
        callbacks.remove(turn)
        val step = current.finish(turn, edits.isDefined)
        if (current.uncertain.isEmpty && step.state.uncertain.isDefined) {
          metrics.unresolved()
          if (edits.isDefined) {
            start = step.state.uncertain.map(new Receipt(_))
            submitted = start
            pendingReceipt = start
          }
        }
        step
      }
      start.foreach { receipt =>
        edits.foreach(_.resolve(() => lock.synchronized(pendingReceipt.contains(receipt)), () => lookup(receipt.id)))
      }
    }

    def settle(unclear: Uncertain): F[Unit] = F.delayAsync {
      finish()
      lock.synchronized(submitted.filter(_.id == unclear.operation)) match {
        case None => F.fail(unclear)
        case Some(receipt) => F.flatMap(receipt.await) {
          case Result.Changed(_) => F.delay {
            checkLease()
            lock.synchronized {
              if (state.phase == StateEditMachine.Phase.Retired) throw refusals.reject(metrics.rejected(Rejection.Lost))
              // A CE2/Monix finalizer may already have taken this receipt
              // for refresh. A late continuation cannot also claim success.
              if (!submitted.contains(receipt)) throw new Rejected(Rejection.Cancelled)
              submitted = None
            }
          }
          case Result.Rejected(reason) => F.fail(error(StateEditMachine.rejected(turn, reason), recorded = true))
          case _ => F.fail(unclear)
        }
      }
    }

    def end(): Unit = {
      finish()
      // The writer may have disappeared before it could request a render.
      val abandoned = lock.synchronized {
        val remaining = submitted
        submitted = None
        remaining
      }
      abandoned.filter(_ => !component).foreach { receipt =>
        receipt.result.future.foreach {
          case Result.Changed(_) => edits.foreach(_.refresh())
          case _ => ()
        }(ExecutionContext.global)
      }
    }
  }

  // Only a repository call can invalidate the epoch. Keep codecs and
  // application callbacks outside this boundary, even on a retry.
  private def repositoryCall[A](call: => F[A]): F[Either[Throwable, A]] =
    F.recoverF(F.map(F.delayAsync(call))(value => Right(value): Either[Throwable, A])) {
      case error: StateRepository.CallFailure if supervision.isDefined && error.invalidatesLease =>
        supervision.foreach(_.invalidate(error))
        F.fail(error)
      case error => F.pure(Left(error))
    }

  private def beforeSubmission[A](call: => F[A]): F[A] = {
    def run(retry: Boolean): F[A] = F.flatMap(repositoryCall(call)) {
      case Left(error: StateRepository.CallFailure) if retry && error.retryableBeforeSubmission => run(false)
      case Left(error) => F.fail(error)
      case Right(value) => F.pure(value)
    }
    run(true)
  }

  private def load(turn: Option[Turn] = None): F[Snapshot] =
    F.flatMap(beforeSubmission {
      val request = inspect { current =>
        turn.fold(current.beginRead)(t => current.preparing(t).flatMap(_ => current.beginRead))
      }
      F.map(repository.read(owner, request.cached.map(_.revision)))(request -> _)
    }) { case (request, result) => F.delay(advance(_.observe(request, result))) }

  // Suspend only storage and access checks. In particular a render keeps
  // its original completion callbacks and never replays a user decoder.
  private def afterReceipt[A](operation: => F[A]): F[A] =
    if (edits.isEmpty) operation
    else F.recoverF(F.delayAsync(operation)) {
      case _: Uncertain =>
        val pending = lock.synchronized(pendingReceipt)
        val ready = pending.fold(F.unit)(receipt => F.map(receipt.await)(_ => ()))
        F.flatMap(ready)(_ => afterReceipt(operation))
    }

  private def handle(requireRoot: Boolean): StateManager[F] = new StateManager[F] {
    override private[spoonbill] def lostOwner(error: Throwable): Boolean = refusals.lost(error)
    override private[spoonbill] def componentEdits = edits

    def snapshot: F[StateManager.Snapshot] = afterReceipt {
      F.flatMap(load()) { row =>
        F.delay {
          inspect(_.access)
          historical(row.nodes, requireRoot)
        }
      }
    }

    def read[T: StateDeserializer](node: Id): F[Option[T]] = F.flatMap(afterReceipt {
      F.flatMap(load())(row => F.delay { inspect(_.access); row })
    }) { row =>
      F.flatMap(F.delay(decode[T](row.nodes, node, requireRoot))) { result =>
        afterReceipt(F.delay { inspect(_.access); result })
      }
    }

    private def store[T: StateSerializer](node: Id, value: T, component: Boolean): F[Unit] =
      edit(node, component)(Some(() => {
        val bytes = summon[StateSerializer[T]].serialize(value)
        if (bytes.length > repository.limits.bytesPerPage) throw new Rejected(metrics.rejected(Rejection.Capacity))
        bytes.toVector
      }))

    def write[T: StateSerializer](node: Id, value: T): F[Unit] = store(node, value, component = false)
    def delete(node: Id): F[Unit] = edit(node, component = false)(None)
    override private[spoonbill] def writeComponent[T: StateSerializer](node: Id, value: T): F[Unit] =
      store(node, value, component = true)
    override private[spoonbill] def deleteComponent(node: Id): F[Unit] = edit(node, component = true)(None)
  }

  val manager: StateManager[F] = handle(requireRoot = false)
  val attachedManager: StateManager[F] = handle(requireRoot = true)

  private def edit(node: Id, component: Boolean)(encode: Option[() => Vector[Byte]]): F[Unit] = F.delayAsync {
    require(node != null)
    val registration = new Registration(component)
    val turn = registration.turn
    F.guarantee(F.flatMap(registration.enter) { _ =>
      F.flatMap(load(Some(turn))) { before => F.delayAsync {
        inspect(_.preparing(turn))
        // A writer may have initialized this address during the wait for
        // a turn or retry tick. The loader's render reads the stored value.
        if (component && encode.isDefined && before.nodes.contains(node)) F.unit
        else {
          val bytes = encode.map(_())
          val command = bytes match {
            case Some(value) => Command.Write(owner, before.revision, node, value)
            case None        => Command.Delete(owner, before.revision, node)
          }
          // A lost admission can consume a receipt, but only the id we
          // actually receive can be submitted. Never encode the edit twice.
          F.flatMap(beforeSubmission {
            inspect(_.preparing(turn))
            repository.admit(command)
          }) {
            case Left(reason) => F.fail(error(StateEditMachine.unsent(turn, reason)))
            case Right(id) =>
              val attempt = submit(turn, id, before, node, bytes)
              if (edits.isEmpty) attempt
              else F.recoverF(attempt) { case error: Uncertain => registration.settle(error) }
          }
        }
      }}
    })(F.delay(registration.end()))
  }

  private def submit(
    turn: Turn, id: OperationId, before: Snapshot, node: Id, bytes: Option[Vector[Byte]]
  ): F[Unit] = F.delayAsync {
    require(id != null && id.store == owner.page.store)
    val edit = Submission(id, before.revision)
    advance(_.submit(turn, edit))
    // The machine permits one further attempt on a failed call, with the
    // same turn, immutable command, operation id and admission deadline.
    def commit(firstFailure: Option[Throwable]): F[Unit] = {
      F.flatMap(repositoryCall(repository.commit(id))) {
        case Left(cause) => F.delayAsync {
          advance(_.retry(turn, edit, cause.isInstanceOf[StateRepository.DispatchRejected]), cause, firstFailure)
          commit(Some(cause))
        }
        case Right(result) => F.delay {
          val nodes = bytes.fold(before.nodes - node)(value => before.nodes.updated(node, value))
          advance(_.answer(turn, edit, result, nodes), firstFailure = firstFailure)
        }
      }
    }
    commit(None)
  }

  /** Settle only this uncertain edit. Cancel atomically wins against a pending
    * commit or returns its recorded outcome. Never replay application code.
    * A failed/interrupted lookup leaves the same id available for another try.
    */
  def reconcile(id: OperationId): F[Result] =
    if (edits.nonEmpty) F.delayAsync(F.fail(new Rejected(metrics.rejected(Rejection.Stale)))) else lookup(id)

  private def lookup(id: OperationId): F[Result] = F.delayAsync {
    inspect(_.reconciling(id))
    F.flatMap(repositoryCall(repository.cancel(id))) {
      case Left(error) => F.fail(error)
      case Right(result) => F.delay {
        var settled = Option.empty[Receipt]
        val answer = advance { current =>
          val step = current.reconcile(id, result)
          if (step.answer.isRight && step.state.phase != StateEditMachine.Phase.Retired) {
            settled = pendingReceipt
            pendingReceipt = None
          }
          // Record the decision even if the writer was cancelled. A receipt
          // left pending on retirement is counted as Lost by update instead.
          if (pendingReceipt.isEmpty) step.answer.foreach(metrics.result)
          step
        }
        settled.foreach(_.result.trySuccess(answer))
        answer
      }
    }
  }

  supervision.foreach(_.track(this))
}
