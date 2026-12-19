package spoonbill.state.ownership

import avocet.Id
import java.util.UUID
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import StateEditMachine.*
import StateEditMachine.Failure.*
import StorageProtocol.*
import ReadResult.Snapshot

class StateEditMachineSpec extends AnyFlatSpec with Matchers {
  private val store = StoreId(new UUID(1, 2))
  private val edit = Submission(OperationId(store, 1), 5)
  private val other = Submission(OperationId(store, 2), 5)
  private val row: Snapshot = Snapshot(5, Map(Id.TopLevel -> Vector[Byte](1)))
  private val idle = initial(5).observe(Read(5, None), row).state
  private val first = new Turn
  private val second = new Turn
  private val third = new Turn
  private val editing = idle.enter(first, finished = false, maxQueued = 0).state
  private val queued = editing.enter(second, false, 2).state.enter(third, false, 2).state
  private val submitted = queued.submit(first, edit).state
  private val retried = submitted.retry(first, edit).state
  private val blocked = retried.finish(first).state
  private val retired = queued.retire.state
  private val lost = Left(Refused(Rejection.Lost))
  private val uncertain = Left(Uncertain(edit.id))

  "Admission" should "skip a cancelled turn without granting or releasing a different turn" in {
    idle.enter(first, true, 0) shouldBe Step(idle, Left(Refused(Rejection.Cancelled)))
    queued.enter(new Turn, false, 2).answer shouldBe Left(Refused(Rejection.Capacity))
    queued.finish(first).wake shouldBe Vector(second -> Right(()))
    val cancel = queued.finish(second)
    cancel.wake shouldBe empty
    val grant = cancel.state.finish(first)
    grant.wake shouldBe Vector(third -> Right(()))
    grant.state.preparing(third) shouldBe Right(())
    grant.state.submit(first, edit).answer shouldBe Left(Refused(Rejection.Cancelled))
    grant.state.finish(first) shouldBe Step(grant.state, Right(()))
  }

  it should "reserve one place for the drain without consuming application capacity" in {
    val cleanup = new Turn(component = true)
    val otherCleanup = new Turn(component = true)
    val reserved = editing.enter(cleanup, false, 0).state
    reserved.waiting shouldBe Vector(cleanup)
    reserved.enter(second, false, 0).answer shouldBe Left(Refused(Rejection.Capacity))
    reserved.enter(otherCleanup, false, 2).answer shouldBe Left(Refused(Rejection.Capacity))
    reserved.enter(second, false, 1).state.waiting shouldBe Vector(cleanup, second)
    queued.enter(cleanup, false, 2).state.waiting shouldBe Vector(second, third, cleanup)
  }

  "Supervised reconciliation" should "grant only unsent turns and settle all of them on loss" in {
    val stop = submitted.finish(first, supervised = true)
    stop.wake shouldBe empty
    stop.state.cache shouldBe empty
    stop.state.beginRead shouldBe uncertain
    val drain = new Turn(component = true)
    val waiting = stop.state.enter(drain, false, 2, supervised = true).state.finish(second).state
    waiting.waiting shouldBe Vector(third, drain)
    waiting.reconcile(edit.id, Result.Pending) shouldBe Step(waiting, uncertain)
    waiting.reconcile(edit.id, Result.Changed(7)) shouldBe Step(waiting, uncertain)
    for (receipt <- List(Result.Changed(6), Result.Rejected(Rejection.Cancelled))) {
      val next = waiting.reconcile(edit.id, receipt)
      next.wake shouldBe Vector(third -> Right(()))
      next.state.preparing(third) shouldBe Right(())
      next.state.finish(third).wake shouldBe Vector(drain -> Right(()))
    }
    val retire = waiting.retire
    retire.wake shouldBe Vector(third -> lost, drain -> lost)
    for (receipt <- List(Result.Unknown, Result.Rejected(Rejection.Lost))) {
      val next = waiting.reconcile(edit.id, receipt)
      next.wake shouldBe retire.wake
      next.state shouldBe retired
    }
  }

  "A submission" should "allow one retry by exactly its holder and keep the queue until finish" in {
    submitted.retry(first, edit).answer shouldBe Right(())
    retried.retry(first, edit) shouldBe Step(retried, uncertain)
    for (state <- List(submitted, retried)) {
      for ((turn, command) <- List(first -> other, second -> edit)) {
        state.retry(turn, command) shouldBe Step(state, Left(Refused(Rejection.Cancelled)))
        state.answer(turn, command, Result.Changed(6), Map.empty) shouldBe
          Step(state, Left(Refused(Rejection.Cancelled)))
      }
      val changed = state.answer(first, edit, Result.Changed(6), Map.empty)
      changed.answer shouldBe Right(())
      changed.state.cache shouldBe Some(Snapshot(6, Map.empty))
      val stale = state.answer(first, edit, Result.Rejected(Rejection.Stale), Map.empty)
      stale.answer shouldBe Left(Refused(Rejection.Stale))
      for (settled <- List(changed, stale)) {
        settled.wake shouldBe empty
        settled.state.finish(first).wake shouldBe Vector(second -> Right(()))
      }
    }
  }

  it should "reject a late retry or reply after reconciliation even while the next edit prepares" in {
    val settled = blocked.reconcile(edit.id, Result.Rejected(Rejection.Cancelled)).state
    val next = settled.enter(second, false, 1).state
    for (state <- List(settled, next)) {
      val cancelled = Step(state, Left(Refused(Rejection.Cancelled)))
      state.retry(first, edit) shouldBe cancelled
      state.answer(first, edit, Result.Changed(6), row.nodes) shouldBe cancelled
    }
  }

  it should "release a refused first dispatch but keep a refused retry uncertain" in {
    val unsent = submitted.retry(first, edit, dispatchRejected = true)
    unsent.answer shouldBe Left(Refused(Rejection.Capacity))
    unsent.state.finish(first).wake shouldBe Vector(second -> Right(()))
    retried.retry(first, edit, dispatchRejected = true) shouldBe Step(retried, uncertain)
    blocked.retry(first, edit, dispatchRejected = true) shouldBe Step(blocked, uncertain)
    retired.retry(first, edit, dispatchRejected = true) shouldBe Step(retired, lost)
  }

  "Component retries" should "distinguish an unsent edit from a receipt, local cancellation or page limit" in {
    val child = new Turn(component = true)
    val active = idle.enter(child, false, 0).state.submit(child, edit).state
    val capacity = Rejection.Capacity
    unsent(child, capacity) shouldBe RetryComponent(capacity)
    unsent(first, capacity) shouldBe Refused(capacity)
    active.retry(child, edit, dispatchRejected = true).answer shouldBe Left(RetryComponent(capacity))
    active.retry(child, edit).state.retry(child, edit, dispatchRejected = true).answer shouldBe uncertain
    for (reason <- List(Rejection.Cancelled, Rejection.Expired)) {
      val answer = Result.Rejected(reason)
      active.answer(child, edit, answer, Map.empty).answer shouldBe Left(RetryComponent(reason))
      active.answer(child, other, answer, Map.empty).answer shouldBe Left(Refused(Rejection.Cancelled))
      submitted.answer(first, edit, answer, Map.empty).answer shouldBe Left(Refused(reason))
    }
    for (reason <- List(capacity, Rejection.Stale, Rejection.Lost))
      active.answer(child, edit, Result.Rejected(reason), Map.empty).answer shouldBe Left(Refused(reason))
  }

  it should "reject a wrapped successor both on commit and on reconciliation" in {
    val last = Submission(edit.id, Long.MaxValue)
    val active = initial(Long.MaxValue).enter(first, false, 0).state.submit(first, last).state
    val wrapped = Result.Changed(Long.MinValue)
    active.answer(first, last, wrapped, row.nodes) shouldBe Step(active, uncertain)
    val unresolved = active.finish(first).state
    unresolved.reconcile(last.id, wrapped) shouldBe Step(unresolved, uncertain)
  }

  it should "block both handles and wake all waiters if interrupted on either attempt" in {
    for (state <- List(submitted, retried)) {
      val stop = state.finish(first)
      stop.wake shouldBe Vector(second -> uncertain, third -> uncertain)
      stop.state shouldBe blocked
    }
    blocked.cache shouldBe None
    blocked.reconcile(other.id, Result.Unknown).answer shouldBe Left(Refused(Rejection.Stale))
    blocked.reconcile(edit.id, Result.Pending) shouldBe Step(blocked, uncertain)
    blocked.reconcile(edit.id, Result.Unknown).state shouldBe retired
    val rejected = Result.Rejected(Rejection.Lost)
    blocked.reconcile(edit.id, rejected) shouldBe Step(retired, Right(rejected))
    val confirmed = blocked.reconcile(edit.id, Result.Changed(6)).state
    confirmed.beginRead shouldBe Right(Read(6, None))
    confirmed.observe(Read(6, None), row).answer shouldBe Left(InvalidSnapshot)
    confirmed.reconcile(edit.id, Result.Unknown).answer shouldBe Left(Refused(Rejection.Stale))
  }

  "Closed phases" should "refuse new work and late continuations without moving the cache or the queue" in {
    for ((state, refusal) <- List(blocked -> uncertain, retired -> lost)) {
      state.beginRead shouldBe refusal
      state.enter(second, false, 1) shouldBe Step(state, refusal)
      state.submit(first, edit) shouldBe Step(state, refusal)
      state.retry(first, edit) shouldBe Step(state, refusal)
      state.answer(first, edit, Result.Changed(6), Map.empty) shouldBe Step(state, refusal)
      state.observe(Read(5, Some(row)), ReadResult.Unchanged(5)) shouldBe Step(state, refusal)
      state.finish(first) shouldBe Step(state, Right(()))
      state.retire shouldBe Step(retired, Right(()))
    }
    retired.reconcile(edit.id, Result.Changed(6)) shouldBe Step(retired, lost)
  }

  "Ownership loss" should "permanently retire the cell and fail the whole queue from any active phase" in {
    for (state <- List(queued, submitted, retried)) {
      val pending = Vector(second -> lost, third -> lost)
      state.retire shouldBe Step(retired, Right(()), pending)
      state.observe(Read(5, None), ReadResult.Lost) shouldBe Step(retired, lost, pending)
    }
    submitted.answer(first, edit, Result.Rejected(Rejection.Lost), Map.empty) shouldBe
      Step(retired, lost, Vector(second -> lost, third -> lost))
  }

  "An overlapping read" should "return the pinned bytes without rolling back a newer observation" in {
    val later: Snapshot = Snapshot(7, Map.empty)
    val advanced = submitted.observe(Read(5, Some(row)), later).state
    val confirmed = advanced.answer(first, edit, Result.Changed(6), row.nodes).state
    val slow = confirmed.observe(Read(5, Some(row)), ReadResult.Unchanged(5))
    slow.answer shouldBe Right(row)
    slow.state.beginRead shouldBe Right(Read(7, Some(later)))
    val unresolved = advanced.finish(first).state
    unresolved.reconcile(edit.id, Result.Changed(6)).state.beginRead shouldBe Right(Read(7, None))
  }

  it should "validate a first snapshot against the requested revision even when an edit finishes first" in {
    val request = Read(5, None)
    val updated = submitted.answer(first, edit, Result.Changed(6), Map.empty).state
    updated.observe(request, row) shouldBe Step(updated, Right(row))
    updated.observe(request, Snapshot(5, null)) shouldBe Step(updated, Left(InvalidSnapshot))
    updated.observe(request, null) shouldBe Step(updated, Left(InvalidSnapshot))
  }
}
