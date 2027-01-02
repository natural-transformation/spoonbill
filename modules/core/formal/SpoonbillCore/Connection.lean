/-!
# HTTP/1 connection lifetime

One fresh slot for each admitted call. The connection maps slots to releases.
The slot model erases the release thunk and models removal as `done`.
Only completion of the socket writer (or an actual close) means `closed`.
Neither an input FIN, a complete request, a demand signal nor a body byte
count is evidence that the peer has gone away.
-/

namespace SpoonbillCore.Connection

inductive Phase where
  | serving | draining | closed
  deriving DecidableEq, BEq

inductive Slot where
  | running | offered | claimed | releasing | done
  deriving DecidableEq, BEq

inductive Event where
  | offer | finish | claim | settle | disconnect
  deriving DecidableEq, BEq

inductive Command where
  | none | transfer | release | refuse
  deriving DecidableEq, BEq

/-- All changes for one invocation. Closing also visits every earlier offer. -/
def step (phase : Phase) : Slot → Event → Slot × Command
  | .running, .offer =>
    if phase = .closed then (.releasing, .release) else (.offered, .none)
  | s, .offer => (s, .refuse)
  | .running, .finish => (.done, .none)
  | .offered, .claim =>
    if phase = .closed then (.offered, .none) else (.claimed, .transfer)
  | .offered, .disconnect => (.releasing, .release)
  | .releasing, .settle | .claimed, .settle => (.done, .none)
  | s, _ => (s, .none)

/-- A route can wrap a managed service. A second result or a result from
    an invocation that has ended still belongs to the offering route. -/
theorem refuse_iff (p : Phase) (s : Slot) (e : Event) :
    (step p s e).2 = .refuse ↔ s ≠ .running ∧ e = .offer := by
  cases s <;> cases e <;> cases p <;> decide

theorem refusal_preserves_owner (p : Phase) (s : Slot) (e : Event)
    (refused : (step p s e).2 = .refuse) : (step p s e).1 = s := by
  obtain ⟨prior, rfl⟩ := (refuse_iff p s e).mp refused
  cases s <;> first | rfl | contradiction

/-- Claim has one precise predecessor. Draining accepts existing offers. -/
theorem claim_iff (p : Phase) (s : Slot) (e : Event) :
    (step p s e).2 = .transfer ↔ s = .offered ∧ e = .claim ∧ p ≠ .closed := by
  cases s <;> cases e <;> cases p <;> decide

/-- A close reaps every pending offer. A late offer earns the same obligation. -/
theorem release_iff (p : Phase) (s : Slot) (e : Event) :
    (step p s e).2 = .release ↔
      (s = .offered ∧ e = .disconnect) ∨ (s = .running ∧ e = .offer ∧ p = .closed) := by
  cases s <;> cases e <;> cases p <;> decide

/-- Even a repeated disconnect cannot reclaim a transferred body. -/
theorem disconnect_claimed (p : Phase) : step p .claimed .disconnect = (.claimed, .none) := by
  rfl

/-- The disconnect transition is applied pointwise to every outstanding slot. -/
theorem no_offers_after_close (s : Slot) : (step .closed s .disconnect).1 ≠ .offered := by
  cases s <;> decide

/-- Count only ownership commands. Refusal leaves the second result
    with its caller, with no transfer or release from this slot. -/
@[simp] def ownership : Command → Nat
  | .release | .transfer => 1
  | .none | .refuse => 0

def countCommands : Slot → List (Phase × Event) → Nat
  | _, [] => 0
  | s, (p, e) :: tail =>
    let decision := step p s e
    ownership decision.2 + countCommands decision.1 tail

theorem one_command (s : Slot) (p : Phase) (e : Event) :
    countCommands s [(p, e)] = 1 ↔ (step p s e).2 = .release ∨ (step p s e).2 = .transfer := by
  cases s <;> cases p <;> cases e <;> decide

private def remaining : Slot → Nat
  | .running | .offered => 1
  | _ => 0

/-- Claim and release are mutually exclusive, including under duplicate events,
    arbitrary phase observations and an arbitrary number of later events. -/
theorem single_owner (trace : List (Phase × Event)) (s : Slot) :
    countCommands s trace ≤ remaining s := by
  induction trace generalizing s with
  | nil => exact Nat.zero_le _
  | cons pair tail ih =>
    obtain ⟨p, e⟩ := pair
    have budget : ownership (step p s e).2 + remaining (step p s e).1 ≤ remaining s := by
      cases s <;> cases e <;> cases p <;> decide
    exact Nat.le_trans (Nat.add_le_add_left (ih _) _) budget

/-- Close does not remove a pending call, transmission or release.
    These remain in the ledger until the respective finish or settle event. -/
theorem disconnect_keeps_work (s : Slot) :
    (step .closed s .disconnect).1 = .done ↔ s = .done := by
  cases s <;> decide

def admit (p : Phase) (upgraded : Bool) : Bool := p == .serving && !upgraded

/-- The HTTP reader can be asked to end only in this state. The upgrade bit
    is set in the same decision that finishes or offers the upgrade. -/
def endInput (p : Phase) (upgraded uploading running : Bool) : Bool :=
  p == .draining && !upgraded && !uploading && !running

def drained (p : Phase) (busy : Bool) : Bool := p == .closed && !busy

theorem end_input_iff (p : Phase) (ws up run : Bool) :
    endInput p ws up run = true ↔ p = .draining ∧ ws = false ∧ up = false ∧ run = false := by
  cases p <;> cases ws <;> cases up <;> cases run <;> decide

theorem no_admission_after_stop (p : Phase) (ws : Bool) :
    admit p ws = true ↔ p = .serving ∧ ws = false := by
  cases p <;> cases ws <;> decide

/-- Include an unfinished upload once, even if its response slot is gone.
    A fresh invocation consumes exactly one credit, with or without a body. -/
def permit (p : Phase) (ws : Bool) (slots uploadsOnly limit : Nat) : Bool :=
  admit p ws && decide (slots + uploadsOnly < limit)

theorem permit_iff (p : Phase) (ws : Bool) (slots uploadsOnly limit : Nat) :
    permit p ws slots uploadsOnly limit = true ↔
      p = .serving ∧ ws = false ∧ slots + uploadsOnly + 1 ≤ limit := by
  simp only [permit, Bool.and_eq_true, no_admission_after_stop, decide_eq_true_eq, and_assoc]
  rfl

/-- An outstanding upload moving out of the slot set cannot create
    space for another request. -/
theorem upload_still_counts (p : Phase) (ws : Bool) (slots uploadsOnly limit : Nat) :
    permit p ws (slots + 1) uploadsOnly limit = permit p ws slots (uploadsOnly + 1) limit := by
  unfold permit
  rw [show slots + 1 + uploadsOnly = slots + (uploadsOnly + 1) by omega]

theorem drained_iff (p : Phase) (busy : Bool) :
    drained p busy = true ↔ p = .closed ∧ busy = false := by
  cases p <;> cases busy <;> decide

/-! ## TLS setup

A stop that arrives before authentication closes the unestablished
transport. A completed handshake may still have output to flush.
Only the first decision matters, also when a callback is delayed. -/

inductive Handshake where
  | pending | verified | abandoned
  deriving DecidableEq

inductive Signal where
  | verify | stop

def negotiate : Handshake → Signal → Handshake
  | .pending, .verify => .verified
  | .pending, .stop => .abandoned
  | s, _ => s

theorem unverified_stop (tail : List Signal) :
    List.foldl negotiate .pending (.stop :: tail) = .abandoned := by
  induction tail with
  | nil => rfl
  | cons event rest ih => cases event <;> exact ih

theorem verified_drain (tail : List Signal) :
    List.foldl negotiate .pending (.verify :: tail) = .verified := by
  induction tail with
  | nil => rfl
  | cons event rest ih => cases event <;> exact ih

/-! Full finite tables of decisions and capacity boundary cases. The Scala check uses case names rather
    than constructor numbers, so reordering either language is harmless. -/

private def phaseText : Phase → String
  | .serving => "Serving" | .draining => "Draining" | .closed => "Closed"

private def slotText : Slot → String
  | .running => "Running" | .offered => "Offered" | .claimed => "Claimed"
  | .releasing => "Releasing" | .done => "Done"

private def eventText : Event → String
  | .offer => "Offer" | .finish => "Finish" | .claim => "Claim"
  | .settle => "Settle" | .disconnect => "Disconnect"

private def commandText : Command → String
  | .none => "None" | .transfer => "Transfer" | .release => "Release" | .refuse => "Refuse"

private def handshakeText : Handshake → String
  | .pending => "Pending" | .verified => "Verified" | .abandoned => "Abandoned"

def rows : Array String := Id.run do
  let mut result := #[]
  for h in [Handshake.pending, .verified, .abandoned] do
    result := result.push ("\t".intercalate
      ["tls", handshakeText h, handshakeText (negotiate h .verify), handshakeText (negotiate h .stop)])
  let counts := [0, 1, 2, 63, 64, 2147483646, 2147483647]
  for p in [Phase.serving, .draining, .closed] do
    for s in [Slot.running, .offered, .claimed, .releasing, .done] do
      for e in [Event.offer, .finish, .claim, .settle, .disconnect] do
        let (next, command) := step p s e
        result := result.push ("\t".intercalate
          ["slot", phaseText p, slotText s, eventText e, slotText next, commandText command])
    for ws in [true, false] do
      for slots in counts do
        for uploadsOnly in counts do
          for limit in [1, 2, 64, 2147483647] do
            result := result.push ("\t".intercalate
              ["permit", phaseText p, toString ws, toString slots, toString uploadsOnly, toString limit,
                toString (permit p ws slots uploadsOnly limit)])
      for up in [true, false] do
        for run in [true, false] do
          result := result.push ("\t".intercalate
            ["input", phaseText p, toString ws, toString up, toString run, toString (admit p ws),
              toString (endInput p ws up run)])
    for busy in [true, false] do
      result := result.push ("\t".intercalate ["drain", phaseText p, toString busy, toString (drained p busy)])
  return result

end SpoonbillCore.Connection
