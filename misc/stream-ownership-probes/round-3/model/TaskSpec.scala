package spoonbill.effect.proposal

import org.scalatest.flatspec.AnyFlatSpec

final class TaskSpec extends AnyFlatSpec {
  import ScopeMachine as S
  import S.Exit
  import TaskMachine.*, State.*, Event.*, Command.*

  private val failed: Exit.Failed = Exit.Failed(new S.Cause)
  private val abnormal = List[S.Abnormal](Exit.Canceled, failed)

  private def admitted(): (S.State, S.Id, S.Work) = {
    val (opening, acquire) = S.step(S.initial(new S.Owner), S.Event.Reserve)
    val id = acquire.collectFirst { case S.Command.Acquire(id) => id }.get
    val live = S.step(opening, S.Event.Acquired(id))._1
    val (admitted, run) = S.step(live, S.Event.Enter(Set(id)))
    val work = run.collectFirst { case S.Command.Run(w) => w }.get
    (S.step(admitted, S.Event.Attached(work))._1, id, work)
  }

  "A backend task" should "fence a queued worker after rejection or a decision before entry" in {
    for (why <- abnormal)
      assert(step(Starting, Rejected(why)) == (Done, Set(Settle(why), Finished(why))))
    for (event <- List(Stop, Answer(Exit.Canceled)))
      assert(step(Starting, event) == (Done, Set(Settle(Exit.Canceled), Finished(Exit.Completed))))
    assert(step(Done, Enter) == (Done, Set.empty))
    assert(step(Starting, Enter) == (Running, Set(Run)))
    assert(step(Running, Enter) == (Running, Set.empty))
    assert(step(Running, Rejected(failed)) == (Running, Set.empty))
  }

  it should "unblock foreach if the worker fails or cancels itself without producing an answer" in {
    for (why <- abnormal) {
      assert(step(Running, Exited(why)) == (Done, Set(Settle(why), Finished(why))))
      assert(step(Done, Answer(Exit.Completed)) == (Done, Set.empty))
    }
  }

  it should "free a completed read so retirement can supply its delayed EOF answer" in {
    val (busy, id, work) = admitted()
    val (ending, withheld) = S.step(busy, S.Event.End(id))
    assert(withheld.isEmpty)
    val (pending, actions) = step(Running, Exited(Exit.Completed))
    assert(pending == AwaitingAnswer && actions == Set(Finished(Exit.Completed)))
    val (closing, start) = S.step(ending, S.Event.Exited(work, S.Outcome(Exit.Completed)))
    assert(start == Set(S.Command.Release(id)))
    val (_, answer) = S.step(closing, S.Event.Released(id, None))
    assert(answer == Set(S.Command.Retired(id)))
    assert(step(pending, Answer(Exit.Completed)) == (Done, Set(Settle(Exit.Completed))))
    assert(step(pending, Stop) == (Done, Set(Settle(Exit.Canceled))))
  }

  it should "deliver an answer without treating interruption as worker exit" in {
    for (answer <- List(Exit.Completed, failed)) {
      val (waiting, commands) = step(Running, Answer(answer))
      assert(waiting == AwaitingExit && commands == Set(Settle(answer), Interrupt))
      assert(step(waiting, Stop) == (waiting, Set.empty))
      assert(step(waiting, Exited(Exit.Canceled)) == (Done, Set(Finished(Exit.Completed))))
      assert(step(waiting, Exited(Exit.Completed)) == (Done, Set(Finished(Exit.Completed))))
    }
  }

  it should "leave release and secondary failure reporting to the scope after caller stop" in {
    val (busy, id, work) = admitted()
    val (stopping, signals) = S.step(busy, S.Event.Finish(Exit.Canceled))
    assert(signals.contains(S.Command.Cancel(work)))
    val (waiting, commands) = step(Running, Stop)
    assert(waiting == AwaitingExit && commands == Set(Settle(Exit.Canceled), Interrupt))
    val (held, withheld) = S.step(stopping, S.Event.Interrupted(id))
    assert(withheld.isEmpty && S.outcome(held).isEmpty)
    val (_, exit) = step(waiting, Exited(failed))
    assert(exit == Set(Finished(failed)))
    val (_, released) = S.step(held, S.Event.Exited(work, S.Outcome(failed)))
    assert(released == Set(S.Command.Release(id), S.Command.Report(failed.cause)))
  }

  it should "settle once and account for one exit in every order, including repeated notifications" in {
    for {
      result <- List(Exit.Completed, Exit.Canceled, failed)
      events <- List[Event](Answer(Exit.Completed), Stop, Exited(result)).permutations
    } {
      val (state, log) = events.foldLeft((Running: State, List.empty[Command])) { case ((before, seen), event) =>
        val (after, commands) = step(before, event)
        assert(step(after, event) == (after, Set.empty))
        (after, seen ++ commands)
      }
      assert(state == Done)
      assert(log.count(_.isInstanceOf[Settle]) == 1)
      assert(log.count(_.isInstanceOf[Finished]) == 1)
      assert(log.count(_ == Interrupt) == (if (events.head == Exited(result)) 0 else 1))
    }
  }
}
