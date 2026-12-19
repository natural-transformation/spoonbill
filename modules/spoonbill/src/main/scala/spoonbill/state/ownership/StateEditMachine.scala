package spoonbill.state.ownership

import StorageProtocol.*
import ReadResult.Snapshot

/** Decisions for one acquisition. Turn identities are local to the caller.
  * Only an admitted operation id can cross the repository boundary.
  */
private[ownership] object StateEditMachine {
  final class Turn(val component: Boolean = false)
  final case class Submission(id: OperationId, revision: Long) {
    def successor(next: Long): Boolean = revision < Long.MaxValue && next == revision + 1
  }
  final case class Read(minimum: Long, cached: Option[Snapshot])

  enum Phase {
    case Idle
    case Editing(turn: Turn)
    case Committing(turn: Turn, edit: Submission, retried: Boolean)
    case Blocked(edit: Submission)
    case Retired
  }
  enum Failure {
    case Refused(reason: Rejection)
    case RetryComponent(reason: Rejection)
    case Uncertain(id: OperationId)
    case InvalidSnapshot
  }
  enum Admission { case Granted, Queued }
  type Answer[+A] = Either[Failure, A]
  final case class Step[+A](state: State, answer: Answer[A], wake: Vector[(Turn, Answer[Unit])] = Vector.empty)

  import Phase.*
  import Failure.*

  // Admission and first dispatch can hit a busy queue. Capacity at
  // commit can mean that the page itself exceeds its configured limits.
  def unsent(turn: Turn, reason: Rejection): Failure =
    if (turn.component && reason == Rejection.Capacity) RetryComponent(reason) else Refused(reason)

  // Cancelled here is a store receipt. A local finalizer can also report
  // Cancelled after a successful commit and must never trigger resubmission.
  def rejected(turn: Turn, reason: Rejection): Failure = reason match {
    case Rejection.Expired | Rejection.Cancelled if turn.component => RetryComponent(reason)
    case _ => Refused(reason)
  }

  def initial(revision: Long): State = State(Idle, Vector.empty, revision, None)

  final case class State private[StateEditMachine] (
    phase: Phase, waiting: Vector[Turn], minimum: Long, cache: Option[Snapshot]
  ) {
    def uncertain: Option[OperationId] = phase match {
      case Blocked(edit) => Some(edit.id)
      case _             => None
    }

    def access: Answer[Unit] = phase match {
      case Retired       => Left(Refused(Rejection.Lost))
      case Blocked(edit) => Left(Uncertain(edit.id))
      case _             => Right(())
    }

    def preparing(turn: Turn): Answer[Unit] =
      access.flatMap(_ => Either.cond(phase == Editing(turn), (), Refused(Rejection.Cancelled)))

    def enter(turn: Turn, finished: Boolean, maxQueued: Int, supervised: Boolean = false): Step[Admission] =
      if (finished) Step(this, Left(Refused(Rejection.Cancelled)))
      else phase match {
        case Retired => Step(this, Left(Refused(Rejection.Lost)))
        case Blocked(edit) if !supervised => Step(this, Left(Uncertain(edit.id)))
        case Idle => Step(copy(phase = Editing(turn)), Right(Admission.Granted))
        // The component drain can wait behind a full application queue.
        // Only its head may compete for a turn, even with maxQueued = 0.
        case _ =>
          val full = if (turn.component) waiting.exists(_.component)
            else waiting.size >= maxQueued && waiting.count(!_.component) >= maxQueued
          if (full) Step(this, Left(Refused(Rejection.Capacity)))
          else Step(copy(waiting = waiting :+ turn), Right(Admission.Queued))
      }

    private def close[A](next: Phase, reason: Failure, answer: Answer[A]): Step[A] =
      Step(copy(phase = next, waiting = Vector.empty, cache = None), answer, waiting.map(_ -> Left(reason)))

    def retire: Step[Unit] = close(Retired, Refused(Rejection.Lost), Right(()))

    private def grant[A](answer: A): Step[A] = waiting.headOption match {
      case Some(next) =>
        Step(copy(phase = Editing(next), waiting = waiting.tail), Right(answer), Vector(next -> Right(())))
      case None => Step(copy(phase = Idle), Right(answer))
    }

    /** A supervised queue has a deadline and can wait for the receipt.
      * An isolated cell must release its callers to request reconciliation.
      */
    def finish(turn: Turn, supervised: Boolean = false): Step[Unit] = phase match {
      case Committing(`turn`, edit, _) if supervised => Step(copy(phase = Blocked(edit), cache = None), Right(()))
      case Committing(`turn`, edit, _) => close(Blocked(edit), Uncertain(edit.id), Right(()))
      case Editing(`turn`) => grant(())
      case _ => Step(copy(waiting = waiting.filterNot(_ eq turn)), Right(()))
    }

    private def remember(row: Snapshot): State =
      if (row.revision < minimum) this else copy(minimum = row.revision, cache = Some(row))

    // Validate against what the caller sent. A slower read may return its
    // own earlier snapshot, but cannot overwrite a more recent observation.
    def beginRead: Answer[Read] = access.map(_ => Read(minimum, cache))

    def observe(request: Read, result: ReadResult): Step[Snapshot] = {
      val lost = Refused(Rejection.Lost)
      if (result == ReadResult.Lost) close(Retired, lost, Left(lost))
      else access match {
        case Left(reason) => Step(this, Left(reason))
        case Right(_) =>
          val row = result match {
            case s: Snapshot if s.revision >= request.minimum && s.nodes != null => Some(s)
            case ReadResult.Unchanged(revision) => request.cached.filter(_.revision == revision)
            case _ => None
          }
          row match {
            case Some(snapshot) => Step(remember(snapshot), Right(snapshot))
            case None           => Step(this, Left(InvalidSnapshot))
          }
      }
    }

    def submit(turn: Turn, edit: Submission): Step[Unit] = preparing(turn) match {
      case Left(reason) => Step(this, Left(reason))
      case Right(_)     => Step(copy(phase = Committing(turn, edit, retried = false)), Right(()))
    }

    // Only a failed call can take this path. A result, even a malformed
    // one, is handled by answer. Neither path admits a new operation.
    def retry(turn: Turn, edit: Submission, dispatchRejected: Boolean = false): Step[Unit] = phase match {
      // Only a refused first dispatch proves there was no commit to reconcile.
      case Committing(`turn`, `edit`, false) if dispatchRejected =>
        Step(copy(phase = Editing(turn)), Left(unsent(turn, Rejection.Capacity)))
      case Committing(`turn`, `edit`, false) =>
        Step(copy(phase = Committing(turn, edit, retried = true)), Right(()))
      case Committing(`turn`, `edit`, true) => Step(this, Left(Uncertain(edit.id)))
      case _ => Step(this, access.flatMap(_ => Left(Refused(Rejection.Cancelled))))
    }

    def answer(turn: Turn, edit: Submission, result: Result, nodes: Nodes): Step[Unit] = phase match {
      case Committing(`turn`, `edit`, _) =>
        val settled = copy(phase = Editing(turn))
        result match {
          case Result.Changed(revision) if edit.successor(revision) =>
            Step(settled.remember(Snapshot(revision, nodes)), Right(()))
          case Result.Rejected(Rejection.Lost) =>
            val lost = Refused(Rejection.Lost)
            close(Retired, lost, Left(lost))
          case Result.Rejected(reason) if reason != null => Step(settled, Left(rejected(turn, reason)))
          case _ => Step(this, Left(Uncertain(edit.id)))
        }
      case _ => Step(this, access.flatMap(_ => Left(Refused(Rejection.Cancelled))))
    }

    def reconciling(id: OperationId): Answer[Submission] = phase match {
      case Retired => Left(Refused(Rejection.Lost))
      case Blocked(edit) if edit.id == id => Right(edit)
      case _ => Left(Refused(Rejection.Stale))
    }

    def reconcile(id: OperationId, result: Result): Step[Result] = reconciling(id) match {
      case Left(reason) => Step(this, Left(reason))
      case Right(edit) => result match {
        case Result.Changed(revision) if edit.successor(revision) =>
          copy(minimum = math.max(minimum, revision)).grant(result)
        case Result.Rejected(Rejection.Lost) | Result.Unknown => close(Retired, Refused(Rejection.Lost), Right(result))
        case Result.Rejected(reason) if reason != null => grant(result)
        case _ => Step(this, Left(Uncertain(id)))
      }
    }
  }
}
