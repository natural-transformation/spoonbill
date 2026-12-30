package spoonbill.effect.proposal

import org.scalatest.flatspec.AnyFlatSpec

final class FileReadSpec extends AnyFlatSpec {
  import FileReadMachine.*, State.*, Event.*, Command.*

  "A file worker" should "refuse a queued read if interruption or release won before entry" in {
    val queued = Begin(new Ticket)
    assert(step(Idle, Interrupt) == (Interrupted, Fenced))
    assert(step(Interrupted, queued) == (Interrupted, Reject))
    for (state <- List(Idle, Interrupted)) assert(step(state, Release) == (Closing, Close))
    for (state <- List(Closing, Closed)) assert(step(state, queued) == (state, Reject))
  }

  it should "keep the file open after a read until the scope requests release" in {
    val read = new Ticket
    assert(step(Idle, Begin(read)) == (Reading(read), Read))
    assert(step(Reading(read), Exited(read)) == (Idle, Ignore))
    assert(step(Reading(read), Interrupt) == (InterruptRequested(read), Fenced))
    assert(step(InterruptRequested(read), Exited(read)) == (Interrupted, Ignore))
    assert(step(Interrupted, Release) == (Closing, Close))
  }

  it should "defer a requested close until the matching physical read exits" in {
    val old = new Ticket
    val current = new Ticket
    val active = Reading(current)
    val interrupted = InterruptRequested(current)
    val waiting = ReleaseRequested(current)
    for (state <- List(active, interrupted, waiting)) {
      assert(step(state, Begin(new Ticket)) == (state, Reject))
      assert(step(state, Exited(old)) == (state, Ignore))
      assert(step(state, Release) == (waiting, Ignore))
    }
    assert(step(waiting, Interrupt) == (waiting, Ignore))
    assert(step(waiting, Exited(current)) == (Closing, Close))
    assert(step(Closing, Exited(current)) == (Closing, Ignore))
  }

  it should "acknowledge a successful or failed close exactly once" in {
    for (error <- List(None, Some(new ScopeMachine.Cause))) {
      assert(step(Idle, CloseSettled(error)) == (Idle, Ignore))
      assert(step(Closing, Release) == (Closing, Ignore))
      assert(step(Closing, CloseSettled(error)) == (Closed, Acknowledge(error)))
      assert(step(Closed, CloseSettled(error)) == (Closed, Ignore))
      assert(step(Closed, Release) == (Closed, Ignore))
    }
  }

  it should "keep the owning scope open until the physical close answers" in {
    import ScopeMachine as S
    val (opening, actions) = S.step(S.initial(new S.Owner), S.Event.Reserve)
    val id = actions.collectFirst { case S.Command.Acquire(k) => k }.get
    val (scope, _) = S.step(opening, S.Event.Acquired(id))
    val ticket = new Ticket
    val (reading, _) = step(Idle, Begin(ticket))
    val (stopping, signals) = S.step(scope, S.Event.Finish(S.Exit.Canceled))
    assert(signals.contains(S.Command.Interrupt(id)))
    val (fenced, confirmation) = step(reading, Interrupt)
    assert(confirmation == Fenced)
    val (waiting, close) = S.step(stopping, S.Event.Interrupted(id))
    assert(close == Set(S.Command.Release(id)) && S.outcome(waiting).isEmpty)
    val (blocked, deferred) = step(fenced, Release)
    assert(deferred == Ignore)
    val (disposing, start) = step(blocked, Exited(ticket))
    assert(start == Close)
    val error = new S.Cause
    val acknowledged = step(disposing, CloseSettled(Some(error)))._2 match {
      case Acknowledge(result) => S.Event.Released(id, result)
      case _                   => fail("Missing file close acknowledgment")
    }
    val (finished, _) = S.step(waiting, acknowledged)
    assert(S.outcome(finished).contains(S.Outcome(S.Exit.Canceled, Some(error))))
  }
}
