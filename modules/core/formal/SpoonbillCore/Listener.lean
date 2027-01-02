import SpoonbillCore.Prelude

/-!
# Listener admission, accept failures and socket progress

Only open sockets count toward admission. Late work no longer holds the
socket or prevents new accepts. It remains a debt until its receipt arrives.
A pending accept must recheck the phase before handing over its socket.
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

def permit (phase : Phase) (limit connected : Nat) : Permit :=
  match phase with
  | .listening => if connected < limit then .accept else .wait
  | _ => .stop

def finished (phase : Phase) (connected settling : Nat) : Bool :=
  match phase with
  | .listening => false
  | _ => decide (connected = 0 ∧ settling = 0)

theorem admission_iff (p : Phase) (limit connected : Nat) :
    permit p limit connected = .accept ↔ p = .listening ∧ connected + 1 ≤ limit := by
  cases p <;> simp [permit]
  omega

theorem wait_iff (p : Phase) (limit connected : Nat) :
    permit p limit connected = .wait ↔ p = .listening ∧ limit ≤ connected := by
  cases p <;> simp [permit]

theorem shutdown (p : Phase) (limit connected : Nat) :
    permit (unbind p) limit connected = .stop ∧ permit .draining limit connected = .stop ∧
    unbind .draining = .draining ∧ unbind (unbind p) = unbind p := by
  cases p <;> exact ⟨rfl, rfl, rfl, rfl⟩

theorem finished_iff (p : Phase) (connected settling : Nat) :
    finished p connected settling = true ↔ p ≠ .listening ∧ connected + settling = 0 := by
  cases p <;> simp [finished]

/-- Every close returns a socket. Only the end of the last obligation makes
    that peer settled. The receipts may arrive in any order. -/
inductive Reachable (limit : Nat) : Nat → Nat → Nat → Nat → Prop where
  | start : Reachable limit 0 0 0 0
  | add {c s a d p} : Reachable limit c s a d → permit p limit c = .accept →
      Reachable limit (c+1) s (a+1) d
  | disconnect {c s a d} : Reachable limit (c+1) s a d → Reachable limit c (s+1) a d
  | finishOpen {c s a d} : Reachable limit (c+1) s a d → Reachable limit c s a (d+1)
  | finishClosed {c s a d} : Reachable limit c (s+1) a d → Reachable limit c s a (d+1)

theorem bounded {limit c s a d : Nat} (history : Reachable limit c s a d) :
    c ≤ limit ∧ c + s + d = a := by
  induction history with
  | start => omega
  | add _ decision _ =>
    have := ((admission_iff _ _ _).mp decision).2
    omega
  | disconnect | finishOpen | finishClosed => omega

theorem all_settled {limit c s a d : Nat} (history : Reachable limit c s a d)
    (p : Phase) (done : finished p c s = true) : a = d := by
  have := bounded history
  have := (finished_iff p c s).mp done
  omega

inductive Retry where
  | immediate | delayed | stop
  deriving DecidableEq

/-- Only the operation that obtains a new socket can request a retry.
    A successful accept clears the consecutive failure observation. -/
def failedAccept : Phase → Bool → Retry
  | .listening, false => .immediate
  | .listening, true => .delayed
  | _, _ => .stop

theorem retry_iff (p : Phase) (previous : Bool) :
    (failedAccept p previous = .stop ↔ p ≠ .listening) ∧
    (failedAccept p previous = .delayed ↔ p = .listening ∧ previous = true) ∧
    (failedAccept p previous = .immediate ↔ p = .listening ∧ previous = false) := by
  cases p <;> cases previous <;> decide

/-- The socket owns both directions from accept until the final write ends.
    Ticks are JVM nanoTime samples. A stale event cannot move time backwards.
    Signed subtraction also works across clock rollover for intervals that
    fit in a positive Long. -/
inductive Activity where
  | live (last : Int)
  | closed
  deriving DecidableEq

inductive Event where
  | moved (now bytes : Int)
  | check (now limit : Int)
  | close

def step : Activity → Event → Activity
  | .closed, _ => .closed
  | .live last, .moved now bytes =>
    if 0 < bytes ∧ 0 ≤ wrapLong (now - last) then .live now else .live last
  | .live last, .check now limit =>
    if limit ≤ wrapLong (now - last) then .closed else .live last
  | .live _, .close => .closed

theorem progress (last now bytes : Int) :
    step (.live last) (.moved now bytes) =
      if bytes > 0 ∧ wrapLong (now - last) ≥ 0 then .live now else .live last := rfl

theorem timeout_iff (last now limit : Int) :
    step (.live last) (.check now limit) = .closed ↔ wrapLong (now - last) ≥ limit := by
  simp [step]

theorem live_before_limit (last now next limit bytes : Int) (positive : 0 < bytes)
    (fresh : 0 ≤ wrapLong (now - last)) (soon : wrapLong (next - now) < limit) :
    step (step (.live last) (.moved now bytes)) (.check next limit) = .live now := by
  simp [step, positive, fresh, Int.not_le.mpr soon]

theorem stays_closed (events : List Event) :
    events.foldl step .closed = .closed := by
  induction events with
  | nil => rfl
  | cons e _ ih => exact ih

end SpoonbillCore.Listener
