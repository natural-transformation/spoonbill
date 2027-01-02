/-!
# Ownership of cleanup at the end of a ZIO HTTP write

`zio.http.netty.server.ServerResponseScope` receives two different kinds of
release registration. An unread response may be offered to its live request
for withdrawal. A handler that outlived its request still owns any new
offer. A failing writer already owes cleanup and must always hand it off
or perform it now. Cleanup may wait for the connection to close.

A token names one callback. A transition is the atomic update of the
request's state. Its output lists the callbacks to run, in order. Effects
run outside the update. The theorems count the instructions, independent
of a callback's termination, failure or reentry.
-/

namespace SpoonbillCore.ResponseScope

inductive State where
  | running (pending : List Nat)
  | over
  deriving DecidableEq

inductive Event where
  | offer (id : Nat)
  | owe (id : Nat)
  | finish
  deriving DecidableEq

open State Event

def pending : State → List Nat
  | .running ids => ids
  | .over => []

/-- A late offer remains with the caller. A late debt cannot be dropped. -/
def admitted : State → Event → List Nat
  | .running _, .offer id => [id]
  | .over, .offer _ => []
  | _, .owe id => [id]
  | _, .finish => []

def step : State → Event → State × List Nat
  | .running ids, .offer id => (.running (id :: ids), [])
  | .running ids, .owe id => (.running (id :: ids), [])
  | .running ids, .finish => (.over, ids)
  | .over, .owe id => (.over, [id])
  | .over, _ => (.over, [])

theorem late_offer (id : Nat) : step over (offer id) = (over, []) := rfl
theorem late_debt (id : Nat) : step over (owe id) = (over, [id]) := rfl

theorem no_cleanup_during_write (ids : List Nat) (e : Event) (h : e ≠ finish) :
    (step (running ids) e).2 = [] := by
  cases e <;> first | rfl | contradiction

theorem finish_detaches (s : State) : step s finish = (over, pending s) := by
  cases s <;> rfl

theorem ended_stays_ended (e : Event) : (step over e).1 = over := by
  cases e <;> rfl

theorem conservation (s : State) (e : Event) :
    (step s e).2 ++ pending (step s e).1 = admitted s e ++ pending s := by
  cases s <;> cases e <;> simp [step, pending, admitted]

def run (s : State) : List Event → State × List Nat
  | [] => (s, [])
  | e :: es =>
    let (next, commands) := step s e
    let (last, more) := run next es
    (last, commands ++ more)

def obligations (s : State) : List Event → List Nat
  | [] => []
  | e :: es => admitted s e ++ obligations (step s e).1 es

/-- At every prefix, each accepted release is accounted for exactly once.
    With a single registration of a token it is either still pending or
    has been dispatched once. No other instruction can introduce it. -/
theorem history_balance (s : State) (es : List Event) (id : Nat) :
    (run s es).2.count id + (pending (run s es).1).count id =
      (obligations s es).count id + (pending s).count id := by
  induction es generalizing s with
  | nil => simp [run, obligations]
  | cons e es ih =>
    have balance := congrArg (List.count id) (conservation s e)
    have rest := ih (step s e).1
    simp only [run, obligations, List.count_append] at balance ⊢
    omega

theorem closed_history (s : State) (es : List Event) :
    (run s (es ++ [finish])).1 = over := by
  induction es generalizing s with
  | nil => simp [run, finish_detaches]
  | cons e es ih => simp [run, ih]

theorem drain_exactly_once (es : List Event) (id : Nat) :
    (run (running []) (es ++ [finish])).2.count id =
      (obligations (running []) (es ++ [finish])).count id := by
  have h := history_balance (running []) (es ++ [finish]) id
  simpa [closed_history, pending] using h

end SpoonbillCore.ResponseScope
