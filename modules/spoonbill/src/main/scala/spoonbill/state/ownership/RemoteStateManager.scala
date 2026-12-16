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
  maxQueued: Int
)(using F: Effect[F]) {
  import RemoteStateManager.Uncertain
  import ReadResult.Snapshot

  require(repository != null && claim != null && claim.owner != null && claim.revision > 0 && maxQueued >= 0)
  val owner: Owner = claim.owner

  private final case class Submission(id: OperationId, revision: Long)
  private final class Turn {
    var finished = false
    var submitted = Option.empty[Submission]
  }
  private final case class Waiter(turn: Turn, resume: Effect.Promise[Unit])

  // Serialize only bookkeeping. Codecs, callbacks and repository calls run outside this lock.
  private val lock = new Object
  private var retired = false
  private var blocked = Option.empty[Submission]
  private var active = Option.empty[Turn]
  private var waiting = Vector.empty[Waiter]
  private var minimum = claim.revision
  private var cache = Option.empty[Snapshot]

  def uncertain: Option[OperationId] = lock.synchronized(blocked.map(_.id))

  private def check(): Unit = {
    if (retired) throw new Rejected(Rejection.Lost)
    blocked.foreach(edit => throw new Uncertain(edit.id))
  }

  private def check(turn: Turn): Unit = {
    check()
    if (!active.contains(turn)) throw new Rejected(Rejection.Cancelled)
  }

  private def drain(): Vector[Waiter] = {
    val pending = waiting
    waiting = Vector.empty
    pending
  }

  // Future continuations can run inline. Keep the next caller's codec off
  // the thread completing the previous edit or retiring the view.
  private def signal(waiter: Waiter, answer: => Either[Throwable, Unit]): Unit =
    ExecutionContext.global.execute(() => waiter.resume(answer))

  /** Stop local use before submitting Release directly to the repository. */
  def retire(): Unit = {
    val pending = lock.synchronized {
      retired = true
      cache = None
      blocked = None
      active = None
      drain()
    }
    pending.foreach(signal(_, Left(new Rejected(Rejection.Lost))))
  }

  // Only the grant crosses the async boundary. Continue the operation on
  // the waiting caller's effect so its request context survives the wait.
  private def enter(turn: Turn): F[Unit] = F.promise { resume =>
    val answer = lock.synchronized {
      if (turn.finished) Some(Left(new Rejected(Rejection.Cancelled)))
      else if (retired) Some(Left(new Rejected(Rejection.Lost)))
      else if (blocked.isDefined) Some(Left(new Uncertain(blocked.get.id)))
      else if (active.isEmpty) {
        active = Some(turn)
        Some(Right(()))
      } else if (waiting.size >= maxQueued) Some(Left(new Rejected(Rejection.Capacity)))
      else {
        waiting = waiting :+ Waiter(turn, resume)
        None
      }
    }
    answer.foreach(resume)
  }

  // On CE2 and Monix this finalizer can win before registration or race a late
  // continuation. Only the exact turn can submit or acknowledge its receipt.
  private def finish(turn: Turn): Unit = {
    val next = lock.synchronized {
      turn.finished = true
      if (!active.contains(turn)) {
        waiting = waiting.filterNot(_.turn eq turn)
        None
      } else {
        active = None
        turn.submitted match {
          case Some(edit) =>
            blocked = Some(edit)
            cache = None
            Some(Left((edit, drain())))
          case None =>
            waiting.headOption.map { head =>
              waiting = waiting.tail
              active = Some(head.turn)
              Right(head)
            }
        }
      }
    }
    next.foreach {
      case Left((edit, pending)) => pending.foreach(signal(_, Left(new Uncertain(edit.id))))
      case Right(head)           => signal(head, Right(()))
    }
  }

  private def remember(row: Snapshot): Unit =
    if (row.revision >= minimum) {
      minimum = row.revision
      cache = Some(row)
    }

  // Pin the exact bytes that go with the revision sent to read. A slower
  // reply may answer that caller but cannot roll back a later observation.
  private def load(): F[Snapshot] = F.delayAsync {
    val (floor, prior) = lock.synchronized {
      check()
      (minimum, cache)
    }
    F.flatMap(repository.read(owner, prior.map(_.revision))) {
      case ReadResult.Lost => F.delay {
        retire()
        throw new Rejected(Rejection.Lost)
      }
      case answer => F.delay {
        val row = answer match {
          case snapshot: Snapshot if snapshot.revision >= floor && snapshot.nodes != null => snapshot
          case ReadResult.Unchanged(revision) if prior.exists(_.revision == revision) => prior.get
          case _ => throw new IllegalStateException("Invalid repository snapshot")
        }
        lock.synchronized {
          check()
          remember(row)
        }
        row
      }
    }
  }

  private def handle(requireRoot: Boolean): StateManager[F] = new StateManager[F] {
    def snapshot: F[StateManager.Snapshot] =
      F.map(load())(row => historical(row.nodes, requireRoot))

    def read[T: StateDeserializer](node: Id): F[Option[T]] = F.flatMap(load()) { row =>
      F.delay {
        val result = decode[T](row.nodes, node, requireRoot)
        lock.synchronized(check())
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
    val turn = new Turn
    F.guarantee(F.flatMap(enter(turn)) { _ =>
      F.flatMap(load()) { before =>
        F.delayAsync {
          lock.synchronized(check(turn))
          val bytes = encode
          val command = bytes match {
            case Some(value) => Command.Write(owner, before.revision, node, value)
            case None        => Command.Delete(owner, before.revision, node)
          }
          lock.synchronized(check(turn))
          F.flatMap(repository.admit(command)) {
            case Left(reason) => F.fail(new Rejected(reason))
            case Right(id)    => submit(turn, id, before, node, bytes)
          }
        }
      }
    })(F.delay(finish(turn)))
  }

  private def submit(
    turn: Turn, id: OperationId, before: Snapshot, node: Id, bytes: Option[Vector[Byte]]
  ): F[Unit] = F.delayAsync {
    require(id != null && id.store == owner.page.store)
    val edit = Submission(id, before.revision)
    lock.synchronized {
      check(turn)
      turn.submitted = Some(edit)
    }
    val commit = F.recoverF(F.delayAsync(repository.commit(id))) {
      case cause => F.fail[Result](new Uncertain(id, cause))
    }
    F.flatMap(commit) { answer =>
      F.delay {
        lock.synchronized {
          check(turn)
          answer match {
            case Result.Changed(revision) if successor(edit, revision) =>
              val nodes = bytes.fold(before.nodes - node)(value => before.nodes.updated(node, value))
              remember(Snapshot(revision, nodes))
              turn.submitted = None
            case Result.Rejected(reason) =>
              turn.submitted = None
              if (reason == Rejection.Lost) retire()
              throw new Rejected(reason)
            case _ => throw new Uncertain(id)
          }
        }
      }
    }
  }

  private def successor(edit: Submission, revision: Long): Boolean =
    edit.revision < Long.MaxValue && revision == edit.revision + 1

  /** Settle only this uncertain edit. Cancel atomically wins against a pending
    * commit or returns its recorded outcome. Never replay application code.
    * A failed/interrupted lookup leaves the same id available for another try.
    */
  def reconcile(id: OperationId): F[Result] = F.delayAsync {
    val edit = lock.synchronized {
      if (retired) throw new Rejected(Rejection.Lost)
      blocked.filter(_.id == id).getOrElse(throw new Rejected(Rejection.Stale))
    }
    F.flatMap(repository.cancel(id)) { answer =>
      F.delay {
        lock.synchronized {
          if (retired) throw new Rejected(Rejection.Lost)
          if (!blocked.contains(edit)) throw new Rejected(Rejection.Stale)
          answer match {
            case Result.Changed(revision) if successor(edit, revision) => minimum = math.max(minimum, revision)
            case Result.Rejected(Rejection.Lost) | Result.Unknown => retire()
            case Result.Rejected(_) => ()
            case _ => throw new Uncertain(id)
          }
          blocked = None
          answer
        }
      }
    }
  }
}
