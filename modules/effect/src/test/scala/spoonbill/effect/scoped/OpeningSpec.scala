package spoonbill.effect.scoped

import org.scalatest.flatspec.AnyFlatSpec

final class OpeningSpec extends AnyFlatSpec {
  import OpeningMachine.*, State.*, Event.*, Command.*
  import ScopeMachine as S
  import S.{Cause, Exit, Outcome, Command as SC, Event as SE}

  private val invalid = new Cause
  private val (scope, commands) = S.step(S.initial(new S.Owner), SE.Reserve)
  private val id = commands.collectFirst { case SC.Acquire(i) => i }.get
  private def open(state: State, event: Event) = step(scope, id, invalid, state, event)
  private def resolve(state: State, event: Event, owner: S.State = scope): S.Decision =
    step(owner, id, invalid, state, event) match {
      case (Done, Resolve(e, None)) => S.step(owner, e)
      case other              => fail(s"Expected the factory result, got $other")
    }

  "An opening" should "publish exactly one completed handoff after the factory succeeds" in {
    assert(open(Ready, Begin) == (Creating, Create))
    assert(open(Creating, Begin) == (Creating, Refuse))
    assert(open(Creating, Deposited) == (Held, Hold))
    assert(open(Held, Begin) == (Held, Refuse))
    assert(!S.permits(scope, id))
    val (live, admitted) = resolve(Held, Returned(Exit.Completed))
    assert(admitted == Set(SC.Admit(id)) && S.permits(live, id))
    assert(open(Done, Returned(Exit.Completed)) == (Done, Ignore))
    assert(step(live, id, invalid, Ready, Begin) == (Ready, Refuse))
  }

  it should "release a provisional handle once with zero reads when the factory fails after handoff" in {
    val why: Exit.Failed = Exit.Failed(new Cause)
    val (closing, issued) = resolve(Held, Returned(why))
    assert(issued == Set(SC.Stopped(why), SC.Release(id)))
    assert(!S.permits(closing, id))
    val (closed, _) = S.step(closing, SE.Released(id, None))
    assert(S.outcome(closed).contains(Outcome(why)))
    assert(S.step(closed, SE.RejectedHandle(id, why)) == (closed, Set.empty))
  }

  it should "reject a missing handoff and account for a detached creation that finishes late" in {
    val (failed, _) = resolve(Ready, Returned(Exit.Completed))
    assert(S.outcome(failed).contains(Outcome(Exit.Failed(invalid))))
    val (waiting, command) = open(Creating, Returned(Exit.Completed))
    assert(command == Wait)
    assert(resolve(waiting, Deposited)._2 == Set(SC.Stopped(Exit.Failed(invalid)), SC.Release(id)))
    val rollback = new Cause
    val (ended, _) = resolve(waiting, Failed(Exit.Canceled, Some(rollback)))
    assert(S.outcome(ended).contains(Outcome(Exit.Failed(invalid), Some(rollback))))
  }

  it should "honor a failed creation even if the factory recovers without a handle" in {
    val why: Exit.Failed = Exit.Failed(new Cause)
    val cleanup = new Cause
    val (rolledBack, _) = open(Creating, Failed(why, Some(cleanup)))
    val (closed, _) = resolve(rolledBack, Returned(Exit.Completed))
    assert(S.outcome(closed).contains(Outcome(why, Some(cleanup))))
  }

  it should "fence a late create and hold a deposited handle through the stop hook" in {
    val (stopping, _) = S.step(scope, SE.Finish(Exit.Canceled))
    assert(step(stopping, id, invalid, Ready, Begin) == (Ready, Refuse))
    val cause = new Cause
    val (waiting, commands) = resolve(Held, Returned(Exit.Failed(cause)), stopping)
    assert(commands == Set(SC.Report(cause)) && !S.permits(waiting, id))
    assert(S.step(waiting, SE.Interrupted(id))._2 == Set(SC.Release(id)))
  }

  it should "not call an interrupted opening a failure" in {
    val (stopping, _) = S.step(scope, SE.Finish(Exit.Canceled))
    val (signaled, _) = S.step(stopping, SE.Interrupted(id))
    // TaskMachine tells Completed for a worker that was fenced or interrupted as expected.
    val (closed, commands) = resolve(Ready, Returned(Exit.Completed), signaled)
    assert(commands == Set(SC.Notify(Outcome(Exit.Canceled))) && S.outcome(closed).nonEmpty)
  }

  it should "close a handle whose factory fails after the stop hook has already settled" in {
    val (stopping, _) = S.step(scope, SE.Finish(Exit.Canceled))
    val (signaled, _) = S.step(stopping, SE.Interrupted(id))
    val cause = new Cause
    val (_, commands) = resolve(Held, Returned(Exit.Failed(cause)), signaled)
    assert(commands == Set(SC.Report(cause), SC.Release(id)))
  }

  it should "preserve a separate factory failure beside the creation and rollback failures" in {
    val first: Exit.Failed = Exit.Failed(new Cause)
    val cleanup = Some(new Cause)
    val second: Exit.Failed = Exit.Failed(new Cause)
    val state = RolledBack(first, cleanup)
    val abort = SE.Aborted(id, first, cleanup)
    assert(open(state, Returned(first)) == (Done, Resolve(abort, None)))
    assert(open(state, Returned(second)) == (Done, Resolve(abort, Some(second.cause))))
    assert(open(ReturnedEarly(first), Failed(second, cleanup)) == (Done, Resolve(abort, Some(second.cause))))
  }
}
