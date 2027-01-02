/-!
# Listener admission

The number of sockets and the number of outstanding peers differ.
A closed peer waiting for a late route or a finalizer occupies one place
in the backlog but has returned its socket. Admission must satisfy both
bounds. A pending accept must recheck the phase when it gets a socket.
-/

namespace SpoonbillCore.Listener

inductive Phase where
  | listening | unbound | draining
  deriving DecidableEq

inductive Permit where
  | accept | wait | stop
  deriving DecidableEq

def unbind : Phase → Phase
  | .listening => .unbound
  | p => p

def permit (phase : Phase) (limit connected settling : Nat) : Permit :=
  match phase with
  | .listening =>
    if connected < limit ∧ connected + settling < limit + limit then .accept else .wait
  | _ => .stop

def finished (phase : Phase) (connected settling : Nat) : Bool :=
  match phase with
  | .listening => false
  | _ => decide (connected = 0 ∧ settling = 0)

theorem admission_iff (p : Phase) (limit connected settling : Nat) :
    permit p limit connected settling = .accept ↔
      p = .listening ∧ connected + 1 ≤ limit ∧ connected + 1 + settling ≤ 2 * limit := by
  cases p <;> simp [permit]
  omega

theorem wait_iff (p : Phase) (limit connected settling : Nat) :
    permit p limit connected settling = .wait ↔
      p = .listening ∧ (limit ≤ connected ∨ 2 * limit ≤ connected + settling) := by
  cases p <;> simp [permit]
  omega

theorem shutdown (p : Phase) (limit connected settling : Nat) :
    permit (unbind p) limit connected settling = .stop ∧
    permit .draining limit connected settling = .stop ∧
    unbind .draining = .draining ∧ unbind (unbind p) = unbind p := by
  cases p <;> exact ⟨rfl, rfl, rfl, rfl⟩

theorem finished_iff (p : Phase) (connected settling : Nat) :
    finished p connected settling = true ↔ p ≠ .listening ∧ connected + settling = 0 := by
  cases p <;> simp [finished]

/-- Every legal step preserves both limits. A peer can finish before
    its independent socket-close notification reaches the listener. -/
inductive Reachable (limit : Nat) : Nat → Nat → Prop where
  | start : Reachable limit 0 0
  | add {c s p} : Reachable limit c s → permit p limit c s = .accept → Reachable limit (c+1) s
  | disconnect {c s} : Reachable limit (c+1) s → Reachable limit c (s+1)
  | finishOpen {c s} : Reachable limit (c+1) s → Reachable limit c s
  | finishClosed {c s} : Reachable limit c (s+1) → Reachable limit c s

theorem bounded {limit c s : Nat} (history : Reachable limit c s) :
    c ≤ limit ∧ c + s ≤ 2 * limit := by
  induction history with
  | start => omega
  | add _ decision _ => exact ((admission_iff _ _ _ _).mp decision).2
  | disconnect | finishOpen | finishClosed => omega

end SpoonbillCore.Listener
