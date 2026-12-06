import SpoonbillCore.BrowserReplacement.Reservation
import SpoonbillCore.BrowserSlot.Invariants

/-!
# Session replacement: recovery

What each answer of `recover` means, and how a reservation and its slot agree.
-/

namespace SpoonbillCore.BrowserReplacement

open Deadlines
open BrowserSlot (CeremonyId Handoff Slot SlotReservation)
open BrowserCeremony (Record Phase Challenge CeremonyError)

/-! ## I6: recovery -/

/--
A foreign scope or binding, an unknown credential or a missing observation is
denied, and nothing else is: the refusal is `Denied` exactly in these cases.
-/
theorem recover_denied_iff {reservation : Reservation} {scope : Option RawScope}
    {bindingKey : Option Digest} {slot : Option Slot} {currentSuccessor : RawOption Principal}
    {supplied : RawOption Digest} {material : Bool} {deliveries : Int} {now : Option Time} :
    reservation.recover scope bindingKey slot currentSuccessor supplied material deliveries now =
        .error .denied ↔
      scope ≠ some reservation.scope.raw ∨ bindingKey ≠ some reservation.bindingKey ∨
        ¬(supplied = .none ∨ supplied = .some (some reservation.predecessorCredential) ∨
          supplied = .some (some reservation.successorCredential)) ∨
        ¬(slot ≠ none ∧ currentSuccessor ≠ .null) := by
  unfold Reservation.recover
  simp only
  split
  · rename_i denied
    exact ⟨fun _ => denied, fun _ => rfl⟩
  · rename_i accepted
    constructor
    · intro h; cases h
    · intro denied; exact absurd denied accepted

/-- `recover` has one refusal: whatever it refuses, it refuses as `Denied`. -/
theorem recover_refusal_is_denied {reservation : Reservation} {scope : Option RawScope}
    {bindingKey : Option Digest} {slot : Option Slot} {currentSuccessor : RawOption Principal}
    {supplied : RawOption Digest} {material : Bool} {deliveries : Int} {now : Option Time}
    {refusal : CeremonyError}
    (refused : reservation.recover scope bindingKey slot currentSuccessor supplied material deliveries now =
      .error refusal) : refusal = .denied := by
  unfold Reservation.recover at refused
  simp only at refused
  split at refused
  · cases refused; rfl
  · cases refused

/-- A supplied credential that is neither the predecessor's nor the successor's is always denied. -/
theorem unrelated_credential_denied (reservation : Reservation) {hash : Option Digest}
    (unrelated : hash ≠ some reservation.predecessorCredential ∧ hash ≠ some reservation.successorCredential)
    (scope : Option RawScope) (bindingKey : Option Digest) (slot : Option Slot)
    (currentSuccessor : RawOption Principal) (material : Bool) (deliveries : Int) (now : Option Time) :
    reservation.recover scope bindingKey slot currentSuccessor (.some hash) material deliveries now =
      .error .denied := by
  unfold Reservation.recover
  simp only
  rw [if_pos]
  refine .inr (.inr (.inl ?_))
  rintro (h | h | h)
  · cases h
  · cases h; exact unrelated.1 rfl
  · cases h; exact unrelated.2 rfl

/--
What each availability means. Anything but `Unavailable` needs the successor's
principal to be the current one and live at `now`. `AlreadyActive` needs the
successor's credential and a slot one generation above the captured one, with
the successor current and nothing pending. The two pending answers need the
slot as the reservation left it, strictly before the fixed deadline: the
predecessor current at the captured generation and this reservation's
ceremony, successor and deadline held.
-/
theorem recover_ok {reservation : Reservation} {scope : Option RawScope} {bindingKey : Option Digest}
    {slot : Option Slot} {currentSuccessor : RawOption Principal} {supplied : RawOption Digest} {material : Bool}
    {deliveries : Int} {now : Option Time} {availability : Availability}
    (ok : reservation.recover scope bindingKey slot currentSuccessor supplied material deliveries now =
      .ok availability)
    (available : availability ≠ .unavailable) :
    (currentSuccessor = .some (some reservation.successorPrincipal) ∧
        before now (some reservation.successorExpiresAt) = true ∧
        before now (some reservation.successorPrincipal.expiresAt) = true) ∧
      ((availability = .alreadyActive ∧ supplied = .some (some reservation.successorCredential) ∧
          slot = some (⟨ladd reservation.generation 1, some reservation.successorSession, none⟩ : Slot)) ∨
        ((slot = some (⟨reservation.generation, some reservation.predecessorSession, some reservation.held⟩ : Slot) ∧
            before now (some reservation.expiresAt) = true) ∧
          ((availability = .activationAvailable ∧
              supplied = .some (some reservation.successorCredential)) ∨
            (availability = .deliveryAvailable ∧
              supplied ≠ .some (some reservation.successorCredential) ∧ material = true ∧
              0 < deliveries)))) := by
  unfold Reservation.recover at ok
  simp only at ok
  split at ok
  · cases ok
  · simp only [Except.ok.injEq] at ok
    split at ok
    · exact absurd ok.symm available
    · rename_i live
      have live := Classical.byContradiction live
      refine ⟨live, ?_⟩
      split at ok
      · rename_i active
        exact .inl ⟨ok.symm, active.2, active.1⟩
      · split at ok
        · exact absurd ok.symm available
        · rename_i pending
          have pending := Classical.byContradiction pending
          refine .inr ⟨pending, ?_⟩
          split at ok
          · rename_i cookie
            exact .inl ⟨ok.symm, cookie⟩
          · rename_i noCookie
            split at ok
            · rename_i deliverable
              exact .inr ⟨ok.symm, noCookie, deliverable.1, deliverable.2⟩
            · exact absurd ok.symm available

/-- At a missing time nothing is available. -/
theorem recover_missing_time {reservation : Reservation} {scope : Option RawScope}
    {bindingKey : Option Digest} {slot : Option Slot} {currentSuccessor : RawOption Principal}
    {supplied : RawOption Digest} {material : Bool} {deliveries : Int} {availability : Availability}
    (ok : reservation.recover scope bindingKey slot currentSuccessor supplied material deliveries none =
      .ok availability) :
    availability = .unavailable := by
  apply Classical.byContradiction
  intro available
  have live := (recover_ok ok available).1.2.1
  simp at live

/-- The generation that `AlreadyActive` compares with is the exact successor: the sum does not wrap. -/
theorem active_generation {reservation : Reservation} (valid : reservation.Valid)
    (below : reservation.generation < maxLong) :
    ladd reservation.generation 1 = reservation.generation + 1 :=
  ladd_one ⟨by have := minLong_neg; have : 0 ≤ reservation.generation := valid.1; omega, by omega⟩ (by omega)

/--
The generation that `AlreadyActive` compares with never wraps for a valid slot:
at the last captured generation the sum wraps to `Long.MinValue`, which no
valid slot holds. So a slot that `AlreadyActive` reads is one generation above
the captured one, below the last.
-/
theorem alreadyActive_generation {reservation : Reservation} {observed : Slot}
    (valid : reservation.Valid) (long : reservation.generation ≤ maxLong) (slotValid : observed.Valid)
    (same : observed.generation = ladd reservation.generation 1) :
    reservation.generation < maxLong ∧ observed.generation = reservation.generation + 1 := by
  by_cases last : reservation.generation = maxLong
  · have wrapped : ladd reservation.generation 1 = minLong := by rw [last]; decide
    have nonNegative := slotValid.1
    rw [same, wrapped] at nonNegative
    have := minLong_neg
    omega
  · have below : reservation.generation < maxLong := by omega
    exact ⟨below, by rw [same, active_generation valid below]⟩

/-- After the fixed deadline a pending handoff is never available, whatever is supplied. -/
theorem pending_ends_at_deadline {reservation : Reservation} {scope : Option RawScope}
    {bindingKey : Option Digest} {slot : Option Slot} {currentSuccessor : RawOption Principal}
    {supplied : RawOption Digest} {material : Bool} {deliveries : Int} {now : Option Time}
    {availability : Availability}
    (ok : reservation.recover scope bindingKey slot currentSuccessor supplied material deliveries now =
      .ok availability)
    (late : before now (some reservation.expiresAt) = false) :
    availability = .unavailable ∨ availability = .alreadyActive := by
  by_cases available : availability = .unavailable
  · exact .inl available
  · rcases (recover_ok ok available).2 with ⟨active, _⟩ | ⟨⟨_, live⟩, _⟩
    · exact .inr active
    · rw [late] at live; cases live

/-! ## I7: a reservation and its slot -/

/--
The five values that a slot reads of a valid reservation. Its successor is not
its predecessor (`successor_differs`). Defined here, after that theorem, so
that a change of what a valid reservation holds breaks the theorem, not this
definition.
-/
def Reservation.handoff (reservation : Reservation) (valid : reservation.Valid) : Handoff :=
  { ceremony := reservation.ceremony.id, generation := reservation.generation,
    predecessor := reservation.predecessorSession, successor := reservation.successorSession,
    expiresAt := reservation.expiresAt, differs := (successor_differs valid).1 }

/-- The successor of a valid reservation is never its predecessor, so the slot can tell them apart. -/
theorem handoff_sessions_differ {reservation : Reservation} (valid : reservation.Valid) :
    (reservation.handoff valid).successor ≠ (reservation.handoff valid).predecessor :=
  (successor_differs valid).1

/-- What the slot keeps of a reservation's handoff is what recovery compares it with. -/
theorem handoff_held {reservation : Reservation} (valid : reservation.Valid) :
    (reservation.handoff valid).held = reservation.held := rfl

/-- Reserving a slot leaves exactly the observation that recovery reads as pending. -/
theorem reserve_gives_pending {reservation : Reservation} {valid : reservation.Valid} {slot reserved : Slot}
    (ok : slot.reserve (some (reservation.handoff valid)) = .ok reserved) :
    reserved = (⟨reservation.generation, some reservation.predecessorSession, some reservation.held⟩ : Slot) := by
  obtain ⟨handoff, same, _, generation, current, _, rfl⟩ := BrowserSlot.reserve_ok_iff.mp ok
  cases same
  show { slot with reservation := some reservation.held } = _
  obtain ⟨g, c, r⟩ := slot
  simp only at generation current
  subst generation current
  rfl

/-- Activating the reservation leaves exactly the observation that recovery reads as active. -/
theorem activation_gives_active {reservation : Reservation} {valid : reservation.Valid} {slot activated : Slot}
    {now : Option Time} (slotValid : slot.Valid)
    (ok : slot.activateReplacement (some (reservation.handoff valid)) now = .ok activated) :
    activated = (⟨reservation.generation + 1, some reservation.successorSession, none⟩ : Slot) ∧
      reservation.generation < maxLong ∧ before now (some reservation.expiresAt) = true := by
  obtain ⟨handoff, same, _, _, generation, live, below, rfl⟩ :=
    (BrowserSlot.activateReplacement_ok_iff slotValid).mp ok
  cases same
  simp only [Reservation.handoff] at generation live
  refine ⟨?_, by omega, live⟩
  rw [generation]
  rfl

/--
The whole handoff. Reserve a slot for a valid reservation and activate it.
Then a caller that presents the successor's credential, while the successor's
principal is current and live, is told `AlreadyActive`, also after the
handoff deadline has passed.
-/
theorem recover_after_activation {reservation : Reservation} {slot reserved activated : Slot}
    {activatedAt later : Option Time} {material : Bool} {deliveries : Int}
    (valid : reservation.Valid) (slotValid : slot.Valid)
    (reserve : slot.reserve (some (reservation.handoff valid)) = .ok reserved)
    (activate : reserved.activateReplacement (some (reservation.handoff valid)) activatedAt = .ok activated)
    (live : before later (some reservation.successorExpiresAt) = true ∧
      before later (some reservation.successorPrincipal.expiresAt) = true) :
    reservation.recover (some reservation.scope.raw) (some reservation.bindingKey) (some activated)
      (.some (some reservation.successorPrincipal)) (.some (some reservation.successorCredential))
      material deliveries later = .ok .alreadyActive := by
  have reservedValid := (BrowserSlot.Step.reserve _ reserve).valid slotValid
  obtain ⟨same, below, _⟩ := activation_gives_active reservedValid activate
  unfold Reservation.recover
  simp only
  rw [if_neg (by simp)]
  simp only [Except.ok.injEq]
  rw [if_neg (by simp [live.1, live.2])]
  rw [if_pos]
  refine ⟨?_, trivial⟩
  rw [same, active_generation valid below]

/--
While the reservation holds the slot, before its deadline and with the
successor's principal live: the successor's credential may activate, and a
caller without it may be delivered the credential while material and
deliveries remain.
-/
theorem recover_while_pending {reservation : Reservation} {valid : reservation.Valid} {slot reserved : Slot}
    {now : Option Time} {supplied : RawOption Digest} {material : Bool} {deliveries : Int}
    (reserve : slot.reserve (some (reservation.handoff valid)) = .ok reserved)
    (known : supplied = .none ∨ supplied = .some (some reservation.predecessorCredential) ∨
      supplied = .some (some reservation.successorCredential))
    (live : before now (some reservation.successorExpiresAt) = true ∧
      before now (some reservation.successorPrincipal.expiresAt) = true)
    (ahead : before now (some reservation.expiresAt) = true) :
    reservation.recover (some reservation.scope.raw) (some reservation.bindingKey) (some reserved)
      (.some (some reservation.successorPrincipal)) supplied material deliveries now =
      .ok (if supplied = .some (some reservation.successorCredential) then .activationAvailable
        else if material = true ∧ 0 < deliveries then .deliveryAvailable else .unavailable) := by
  have same := reserve_gives_pending reserve
  unfold Reservation.recover
  simp only
  rw [if_neg (by simp [known])]
  simp only [Except.ok.injEq]
  rw [if_neg (by simp [live.1, live.2])]
  have notActive : ¬(some reserved = some (⟨ladd reservation.generation 1, some reservation.successorSession, none⟩ : Slot) ∧
      supplied = .some (some reservation.successorCredential)) := by
    rintro ⟨other, _⟩
    rw [same] at other
    simp at other
  rw [if_neg notActive]
  rw [if_neg]
  intro notPending
  apply notPending
  exact ⟨by rw [same], ahead⟩

end SpoonbillCore.BrowserReplacement
