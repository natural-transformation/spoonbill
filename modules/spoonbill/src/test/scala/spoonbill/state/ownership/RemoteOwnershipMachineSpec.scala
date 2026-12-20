package spoonbill.state.ownership

import java.util.UUID
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import spoonbill.Qsid
import RemoteOwnershipMachine.*
import RemoteOwnershipMachine.Reply.*
import StorageProtocol.*

final class RemoteOwnershipMachineSpec extends AnyFlatSpec with Matchers {
  private val store = StoreId(new UUID(1, 2))
  private val lease = Lease(store, InstanceId(new UUID(3, 4)), 5)
  private val page = PageRef(store, Qsid.of("device", "page").viewKey, 1)
  private val keep = Retention.KeepFor(Millis(30))
  private val command: Command.Recover = Command.Recover(lease, page, keep, RecoveryScope.RootOnly)
  private val id = OperationId(store, 7)
  private val owner = Owner(page, lease, id.value)
  private val claim: Result.Claimed = Result.Claimed(owner, 2)

  extension (prior: Step) {
    private def work: Request = prior.action match {
      case Action.Run(request) => request
      case _ => fail(s"Expected work, got ${prior.action}")
    }
    private def answer(reply: Reply): Step = prior.state.accept(prior.work, reply)
    private def finish: Step = prior.state.finish(keep)
  }

  private val open = State.Empty.begin(command, full = false, occupied = false)
  private val admitted = open.answer(Admitted(Right(id)))
  private val commit = admitted.state.start(admitted.work, roomForRetry = true)
  private val cancel = commit.finish
  private val check = commit.answer(Answered(claim))
  private val offer = check.answer(Checked(ReadResult.Unchanged(2)))
  private val release = offer.finish
  private val submitted = release.answer(Admitted(Right(OperationId(store, 8))))

  "An acquisition deadline" should "distinguish unsubmitted, uncertain and known outcomes" in {
    val refused = Step(State.Closed, Action.Refuse(Rejection.Capacity))
    for (prior <- List(open, admitted)) prior.state.expire(keep) shouldBe refused
    admitted.finish.action shouldBe Action.Refuse(Rejection.Cancelled)
    admitted.state.start(admitted.work, roomForRetry = false) shouldBe refused
    admitted.state.start(admitted.work.copy(), roomForRetry = true) shouldBe Step(admitted.state)
    val missed = commit.answer(Failed(false)).answer(Failed(false))
    for (prior <- List(commit, cancel, missed, missed.state.retry))
      prior.state.expire(keep).action shouldBe Action.Fence
    for (known <- List(check, offer)) known.state.expire(keep) shouldBe release
  }

  "Recovery" should "prevent an early finalizer or a late admission from starting a claim" in {
    val early = State.Empty.finish(keep)
    early.state.begin(command, false, false).action shouldBe Action.Refuse(Rejection.Cancelled)
    open.finish.state.accept(open.work, Admitted(Right(id))).action shouldBe Action.Ignore
    open.answer(Failed(true)).action shouldBe Action.Fail
    commit.state.accept(commit.work.copy(), Answered(claim)).action shouldBe Action.Ignore
  }

  for ((source, revision) <- List(GuardedSource.Initial -> 1L, GuardedSource.Recovery(4) -> 5L)) {
    "A guarded acquisition" should s"keep its observed source and verify revision $revision on both commit paths" in {
      val request: Command.AcquireGuarded = Command.AcquireGuarded(lease, page, source, keep, provisional = true)
      val first = State.Empty.begin(request, full = false, occupied = false)
      val retried = first.answer(Failed(true))
      retried.work.call shouldBe Call.Admit(request)
      retried.answer(Failed(true)).action shouldBe Action.Fail
      val queued = retried.answer(Admitted(Right(id)))
      val sent = queued.state.start(queued.work, roomForRetry = true)
      val correct: Result.Claimed = Result.Claimed(owner, revision)
      val verify = sent.answer(Answered(correct))
      verify.work.call shouldBe Call.Verify(correct, keep)
      verify.answer(Checked(ReadResult.Unchanged(revision))).action shouldBe Action.Offer(correct)
      val cancelled = sent.finish
      cancelled.work.call shouldBe Call.Cancel(request, id)
      cancelled.answer(Answered(correct)).work.call shouldBe Call.Admit(Command.Release(owner, keep))
      for (step <- List(sent, cancelled)) {
        step.answer(Answered(claim.copy(revision = revision + 1))).action shouldBe Action.Fence
        step.answer(Answered(Result.Rejected(Rejection.Stale))).action shouldBe Action.Refuse(Rejection.Stale)
      }
    }
  }

  "Recovery" should "require the admitted owner and a current revision before offering the view" in {
    val foreign = StoreId(new UUID(5, 6))
    for (bad <- List(id.copy(store = foreign), id.copy(value = lease.epoch)))
      open.answer(Admitted(Right(bad))).action shouldBe Action.Fence
    for (bad <- List(owner.copy(acquisition = 6), owner.copy(lease = lease.copy(epoch = 4)),
      owner.copy(page = page.copy(generation = 2))))
      commit.answer(Answered(claim.copy(owner = bad))).action shouldBe Action.Fence
    commit.answer(Answered(claim.copy(revision = 0))).action shouldBe Action.Fence
    check.answer(Checked(ReadResult.Unchanged(1))).action shouldBe Action.Fence
    check.answer(Checked(ReadResult.Lost)).action shouldBe Action.Refuse(Rejection.Lost)
    offer.action shouldBe Action.Offer(claim)
    offer.state.accept(check.work, Checked(ReadResult.Unchanged(2))).action shouldBe Action.Ignore
  }

  "Cancellation" should "let either original answer win and release the acquired token exactly once" in {
    cancel.work.call shouldBe Call.Cancel(command, id)
    val deferred = cancel.answer(Failed(false))
    val retry = deferred.state.retry
    for (waiting <- List(cancel, retry)) {
      for ((winner, late) <- List((commit.work, waiting.work), (waiting.work, commit.work))) {
        val cleanup = waiting.state.accept(winner, Answered(claim))
        cleanup.work.call shouldBe Call.Admit(Command.Release(owner, keep))
        cleanup.state.accept(late, Answered(claim)) shouldBe Step(cleanup.state)
        cleanup.state.finish(Retention.Discard) shouldBe Step(cleanup.state)
      }
    }
    check.finish shouldBe release
    val cancelled = cancel.answer(Answered(Result.Rejected(Rejection.Cancelled)))
    cancelled.state shouldBe State.Closed
    cancelled.state.accept(commit.work, Answered(claim)) shouldBe Step(State.Closed)
  }

  "Receipt resolution" should "never re-admit a submitted change with an uncertain result" in {
    for (step <- List(commit, submitted, cancel)) {
      for (unknown <- List(Result.Pending, Result.Unknown)) {
        val waiting = step.answer(Answered(unknown))
        waiting.action shouldBe Action.Ignore
        waiting.state.retry.work.call shouldBe step.work.call
        waiting.state.accept(step.work, Answered(Result.Released)) shouldBe Step(waiting.state)
      }
    }
    val replay = submitted.answer(Failed(false))
    replay.work.call shouldBe submitted.work.call
    replay.answer(Failed(false)).state.retry.work.call shouldBe submitted.work.call
  }

  it should "keep deferred commits on cleanup and send known owners back for verification" in {
    val immediate = commit.answer(Failed(false))
    immediate.work.cleanup shouldBe false
    for (answer <- List(Failed(false), Answered(Result.Pending), Answered(Result.Unknown))) {
      val deferred = immediate.answer(answer)
      val replay = deferred.state.retry
      replay.work.cleanup shouldBe true
      replay.work.call shouldBe commit.work.call
      replay.answer(Failed(false)).work.cleanup shouldBe true
      val verify = replay.answer(Answered(claim))
      verify.work.cleanup shouldBe false
      verify.work.call shouldBe check.work.call
      verify.state.expire(keep) shouldBe release
      val cancelling = replay.finish
      cancelling.work.call shouldBe Call.Cancel(command, id)
      val won = cancelling.state.accept(replay.work, Answered(claim))
      won shouldBe release
      won.state.accept(cancelling.work, Answered(claim)) shouldBe Step(won.state)
    }
  }

  it should "let returning workers take only refused cleanup tasks" in {
    val replay = commit.answer(Answered(Result.Pending)).state.retry
    for (step <- List(replay, cancel, release, submitted)) {
      val waiting = step.answer(Refused)
      waiting.state.asInstanceOf[State.Waiting].schedule shouldBe Schedule.CleanupWorker
      waiting.state.retry.work.cleanup shouldBe true
    }
    val tickOnly = List(
      check.answer(Refused),
      release.answer(Admitted(Left(Rejection.Capacity))),
      replay.answer(Answered(Result.Pending)),
      replay.answer(Answered(Result.Unknown)),
      replay.answer(Failed(false)).answer(Failed(false))
    )
    for (step <- tickOnly) step.state.asInstanceOf[State.Waiting].schedule shouldBe Schedule.Tick
  }

  it should "keep the release obligation after a known refusal and settle only on exact evidence" in {
    for (reason <- List(Rejection.Expired, Rejection.Cancelled, Rejection.Capacity)) {
      val retry = submitted.answer(Answered(Result.Rejected(reason))).state.retry
      retry.work.call shouldBe release.work.call
    }
    for (result <- List(Result.Released, Result.Rejected(Rejection.Lost)))
      submitted.answer(Answered(result)) shouldBe Step(State.Closed, Action.Settled)
    submitted.answer(Answered(Result.Rejected(Rejection.Stale))).action shouldBe Action.Fence
  }
}
