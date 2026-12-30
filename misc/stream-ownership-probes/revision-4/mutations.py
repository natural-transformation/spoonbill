"""The 16 supplemental faults planted in revision 4."""
P = [
('ScopeMachine','repeat end','case End(id) if permits(a, id) =>','case End(id) if a.phase == Open && a.members.contains(id) =>'),
('ScopeMachine','discard late work failure','val secondary = reportFailure(result.exit) -- result.cleanupError.map(Report.apply)','val secondary = Set.empty[Command]'),
('ScopeMachine','clean success despite cleanup error','result.cleanupError.fold[Exit](Exit.Completed)(Exit.Failed.apply)','Exit.Completed'),
('PullMachine','accept stale skip','Skip(k, next)) if t eq k =>','Skip(k, next)) =>'),
('PullMachine','read retired member','case (_, Begin(_, _)) if !ScopeMachine.permits(scope, id) => (state, Refuse)\n      case _ if !ScopeMachine.permits(scope, id) => (state, Ignore)\n',''),
('ScopeMachine','stop on any child failure','case Role.Child =>','case Role.Child if result.succeeded =>'),
('ScopeMachine','release session during child stop','admit(a, uses, Role.Child, Linked)','admit(a, Set.empty, Role.Child, Linked)'),
('ScopeMachine','forget primary suppression','all -- reportFailure(exit) -- first.map(Report.apply)','all'),
('ScopeMachine','omit releases on work exit','settle(remaining, touched = w.uses)','settle(remaining)'),
('OpeningMachine','publish rejected handle','case (Held, Returned(exit)) => resolve(ScopeEvent.RejectedHandle(id, failure(exit)))','case (Held, Returned(exit)) => resolve(ScopeEvent.Acquired(id))'),
('OpeningMachine','lose factory failure','case Exit.Failed(c) if last != first && !cleanup.contains(c) => Some(c)','case Exit.Failed(c) if last != first && !cleanup.contains(c) => None'),
('ReadMachine','release under read','SE.Enter(Set(id)))\n        commands.collectFirst','SE.Enter(Set.empty))\n        commands.collectFirst'),
('ReadMachine','miss eof retirement','case PC.Retire => S.step(scope, SE.End(id))','case PC.Retire => (scope, Set.empty[SC])'),
('PullMachine','reentrant loop','=> (Stepping(d), Deliver(d))','=> (Idle, Deliver(d))'),
('TaskMachine','silent self-cancel','=> (Done, Set(Settle(why), Finished(why)))\n\n    // The requested','=> (Done, Set(Finished(why)))\n\n    // The requested'),
('TaskMachine','treat interrupt as completion','=> (AwaitingExit, Set(Settle(result), Interrupt))','=> (Done, Set(Settle(result), Finished(result)))'),
]
