package spoonbill.state.ownership

import avocet.Id
import scala.concurrent.ExecutionContext
import spoonbill.effect.Effect
import spoonbill.state.{StateDeserializer, StateManager, StateSerializer}
import StorageProtocol.*
import StateRepository.{Rejected, decode, historical}

private[spoonbill] object RemoteStateManager {
  final class Uncertain(val operation: OperationId, cause: Throwable = null)
      extends IllegalStateException("The state edit needs reconciliation", cause)
}

/** One cell per acquisition, shared by every handle for that view. The supervisor
  * owns release and the lease budget. It can retire this cell immediately even
  * while a repository call or application codec is still running.
  */
private[spoonbill] final class RemoteStateManager[F[_]] private[ownership] (
  repository: StateRepository[F],
  claim: Result.Claimed,
  maxQueued: Int,
  supervision: Option[RemoteLease]
)(using F: Effect[F]) {
  import RemoteStateManager.Uncertain
  import ReadResult.Snapshot

  require(repository != null && claim != null && claim.owner != null && claim.revision > 0 && maxQueued >= 0)
  val owner: Owner = claim.owner

  import StateEditMachine.{Admission, Answer, Failure, State, Step, Submission, Turn}

  private val lock = new Object
  private var state = StateEditMachine.initial(claim.revision)
  private val callbacks = scala.collection.mutable.Map.empty[Turn, Effect.Promise[Unit]]

  def uncertain: Option[OperationId] = lock.synchronized(state.uncertain)

  private def error(failure: Failure, cause: Throwable = null): Throwable = failure match {
    case Failure.Refused(reason) => new Rejected(reason)
    case Failure.Uncertain(id)   => new Uncertain(id, cause)
    case Failure.InvalidSnapshot => new IllegalStateException("Invalid repository snapshot")
  }

  // A paused timer cannot extend local access. Check on the caller as well
  // as retiring all registered cells when the supervisor stops.
  private def checkLease(): Unit =
    if (supervision.exists(handle => !handle.current.contains(owner.lease))) retire()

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

  private def update[A](decide: State => Step[A], cause: Throwable, firstFailure: Option[Throwable]): A = {
    val (answer, wake, retired) = lock.synchronized {
      val step = decide(state)
      state = step.state
      val pending = step.wake.map { case (turn, result) => (callbacks.remove(turn).get, result) }
      (step.answer, pending, state.phase == StateEditMachine.Phase.Retired)
    }
    if (retired) supervision.foreach(_.forget(this))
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
  def retire(): Unit = update(_.retire, null, None)

  // A CE2 or Monix finalizer may run even before registration. Keep its
  // one-shot marker on the caller so the cell needn't retain cancelled turns.
  private final class Registration {
    val turn = new Turn
    private var finished = false

    def enter: F[Unit] = F.promise { resume =>
      checkLease()
      val answer = lock.synchronized {
        val step = state.enter(turn, finished, maxQueued)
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

    def finish(): Unit = advance { current =>
      finished = true
      callbacks.remove(turn)
      current.finish(turn)
    }
  }

  // Recover only the first call. Even if the second attempt fails in a
  // different way, it cannot re-enter the retry handler.
  private def beforeSubmission[A](call: => F[A]): F[A] = {
    val first = F.recover(F.map(F.delayAsync(call))(value => Some(value): Option[A])) {
      case error: StateRepository.CallFailure if error.retryableBeforeSubmission => None
    }
    F.flatMap(first) {
      case Some(value) => F.pure(value)
      case None        => F.delayAsync(call)
    }
  }

  private def load(turn: Option[Turn] = None): F[Snapshot] =
    F.flatMap(beforeSubmission {
      val request = inspect { current =>
        turn.fold(current.beginRead)(t => current.preparing(t).flatMap(_ => current.beginRead))
      }
      F.map(repository.read(owner, request.cached.map(_.revision)))(request -> _)
    }) { case (request, result) => F.delay(advance(_.observe(request, result))) }

  private def handle(requireRoot: Boolean): StateManager[F] = new StateManager[F] {
    def snapshot: F[StateManager.Snapshot] = F.flatMap(load()) { row =>
      F.delay {
        inspect(_.access)
        historical(row.nodes, requireRoot)
      }
    }

    def read[T: StateDeserializer](node: Id): F[Option[T]] = F.flatMap(load()) { row =>
      F.delay {
        inspect(_.access)
        val result = decode[T](row.nodes, node, requireRoot)
        inspect(_.access)
        result
      }
    }

    def write[T: StateSerializer](node: Id, value: T): F[Unit] = edit(node) {
      val bytes = summon[StateSerializer[T]].serialize(value)
      if (bytes.length > repository.limits.bytesPerPage) throw new Rejected(Rejection.Capacity)
      Some(bytes.toVector)
    }

    def delete(node: Id): F[Unit] = edit(node)(None)
  }

  val manager: StateManager[F] = handle(requireRoot = false)
  val attachedManager: StateManager[F] = handle(requireRoot = true)

  private def edit(node: Id)(encode: => Option[Vector[Byte]]): F[Unit] = F.delayAsync {
    require(node != null)
    val registration = new Registration
    val turn = registration.turn
    F.guarantee(F.flatMap(registration.enter) { _ =>
      F.flatMap(load(Some(turn))) { before =>
        F.delayAsync {
          inspect(_.preparing(turn))
          val bytes = encode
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
            case Left(reason) => F.fail(new Rejected(reason))
            case Right(id)    => submit(turn, id, before, node, bytes)
          }
        }
      }
    })(F.delay(registration.finish()))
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
      val attempt = F.recover(F.map(F.delayAsync(repository.commit(id)))(r => Right(r): Either[Throwable, Result])) {
        case cause => Left(cause)
      }
      F.flatMap(attempt) {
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
  def reconcile(id: OperationId): F[Result] = F.delayAsync {
    inspect(_.reconciling(id))
    F.flatMap(repository.cancel(id)) { result =>
      F.delay(advance(_.reconcile(id, result)))
    }
  }

  supervision.foreach(_.track(this))
}
