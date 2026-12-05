import SpoonbillCore.BrowserReplacement.Reservation
import SpoonbillCore.BrowserSlot.Invariants

/-!
# Session replacement: recovery

What each answer of `recover` means, and how a reservation and its slot agree.
-/

namespace SpoonbillCore.BrowserReplacement

open Deadlines
open BrowserSlot (CeremonyId RawCeremonyId Handoff Slot)
open BrowserCeremony (Record Phase Challenge CeremonyError)

/-! ## I6: recovery -/

/--
A foreign scope or binding, an unknown credential or a missing observation is
denied, and nothing else is: the refusal is `Denied` exactly in these cases.
-/
theorem recover_denied_iff {reservation : Reservation} {scope : Option RawScope}
    {bindingKey : Option Digest} {generation : Int} {currentSessionId : RawOption Uuid}
    {pendingAttempt : RawOption RawCeremonyId} {currentSuccessor : RawOption Host}
    {supplied : RawOption Digest} {material : Bool} {deliveries : Int} {now : Option Time} :
    reservation.recover scope bindingKey generation currentSessionId pendingAttempt
        currentSuccessor supplied material deliveries now = .error .denied ↔
      scope ≠ some reservation.scope.raw ∨ bindingKey ≠ some reservation.bindingKey ∨
        ¬(supplied = .none ∨ supplied = .some (some reservation.predecessorCredential) ∨
          supplied = .some (some reservation.successorCredential)) ∨
        ¬(currentSessionId ≠ .null ∧ pendingAttempt ≠ .null ∧ currentSuccessor ≠ .null) := by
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
    {bindingKey : Option Digest} {generation : Int} {currentSessionId : RawOption Uuid}
    {pendingAttempt : RawOption RawCeremonyId} {currentSuccessor : RawOption Host}
    {supplied : RawOption Digest} {material : Bool} {deliveries : Int} {now : Option Time}
    {refusal : CeremonyError}
    (refused : reservation.recover scope bindingKey generation currentSessionId pendingAttempt
      currentSuccessor supplied material deliveries now = .error refusal) : refusal = .denied := by
  unfold Reservation.recover at refused
  simp only at refused
  split at refused
  · cases refused; rfl
  · cases refused

/-- A supplied credential that is neither the predecessor's nor the successor's is always denied. -/
theorem unrelated_credential_denied (reservation : Reservation) {hash : Option Digest}
    (unrelated : hash ≠ some reservation.predecessorCredential ∧ hash ≠ some reservation.successorCredential)
    (scope : Option RawScope) (bindingKey : Option Digest) (generation : Int)
    (currentSessionId : RawOption Uuid) (pendingAttempt : RawOption RawCeremonyId)
    (currentSuccessor : RawOption Host) (material : Bool) (deliveries : Int) (now : Option Time) :
    reservation.recover scope bindingKey generation currentSessionId pendingAttempt currentSuccessor
      (.some hash) material deliveries now = .error .denied := by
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
slot as the reservation left it, strictly before the fixed deadline.
-/
theorem recover_ok {reservation : Reservation} {scope : Option RawScope} {bindingKey : Option Digest}
    {generation : Int} {currentSessionId : RawOption Uuid} {pendingAttempt : RawOption RawCeremonyId}
    {currentSuccessor : RawOption Host} {supplied : RawOption Digest} {material : Bool}
    {deliveries : Int} {now : Option Time} {availability : Availability}
    (ok : reservation.recover scope bindingKey generation currentSessionId pendingAttempt
      currentSuccessor supplied material deliveries now = .ok availability)
    (available : availability ≠ .unavailable) :
    (currentSuccessor = .some (some reservation.successorPrincipal.raw) ∧
        before now (some reservation.successorExpiresAt) = true ∧
        before now (some reservation.successorPrincipal.expiresAt) = true) ∧
      ((availability = .alreadyActive ∧ supplied = .some (some reservation.successorCredential) ∧
          reservation.generation < maxLong ∧ generation = ladd reservation.generation 1 ∧
          currentSessionId = .some (some reservation.successorSession) ∧ pendingAttempt = .none) ∨
        ((generation = reservation.generation ∧
            currentSessionId = .some (some reservation.predecessorSession) ∧
            pendingAttempt = .some reservation.ceremony.id.raw ∧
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
        exact .inl ⟨ok.symm, active.2, active.1.1, active.1.2.1, active.1.2.2.1, active.1.2.2.2⟩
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
    {bindingKey : Option Digest} {generation : Int} {currentSessionId : RawOption Uuid}
    {pendingAttempt : RawOption RawCeremonyId} {currentSuccessor : RawOption Host}
    {supplied : RawOption Digest} {material : Bool} {deliveries : Int} {availability : Availability}
    (ok : reservation.recover scope bindingKey generation currentSessionId pendingAttempt
      currentSuccessor supplied material deliveries none = .ok availability) :
    availability = .unavailable := by
  apply Classical.byContradiction
  intro available
  have live := (recover_ok ok available).1.2.1
  simp at live

/-- The generation that `AlreadyActive` compares with is the exact successor: the sum does not wrap. -/
theorem active_generation {reservation : Reservation} (valid : reservation.Valid)
    (below : reservation.generation < maxLong) :
    ladd reservation.generation 1 = reservation.generation + 1 :=
  ladd_one ⟨by have := minLong_neg; have := valid.1.1; omega, by omega⟩ (by omega)

/-- After the fixed deadline a pending handoff is never available, whatever is supplied. -/
theorem pending_ends_at_deadline {reservation : Reservation} {scope : Option RawScope}
    {bindingKey : Option Digest} {generation : Int} {currentSessionId : RawOption Uuid}
    {pendingAttempt : RawOption RawCeremonyId} {currentSuccessor : RawOption Host}
    {supplied : RawOption Digest} {material : Bool} {deliveries : Int} {now : Option Time}
    {availability : Availability}
    (ok : reservation.recover scope bindingKey generation currentSessionId pendingAttempt
      currentSuccessor supplied material deliveries now = .ok availability)
    (late : before now (some reservation.expiresAt) = false) :
    availability = .unavailable ∨ availability = .alreadyActive := by
  by_cases available : availability = .unavailable
  · exact .inl available
  · rcases (recover_ok ok available).2 with ⟨active, _⟩ | ⟨⟨_, _, _, live⟩, _⟩
    · exact .inr active
    · rw [late] at live; cases live

/-! ## I7: a reservation and its slot -/

/-- The successor of a valid reservation is never its predecessor, so the slot can tell them apart. -/
theorem handoff_sessions_differ {reservation : Reservation} (valid : reservation.Valid) :
    reservation.handoff.successor ≠ reservation.handoff.predecessor :=
  (successor_differs valid).1

/-- Reserving a slot leaves exactly the observation that recovery reads as pending. -/
theorem reserve_gives_pending {reservation : Reservation} {slot reserved : Slot}
    (ok : slot.reserve (some reservation.handoff) = .ok reserved) :
    reserved.generation = reservation.generation ∧
      reserved.current = some reservation.predecessorSession ∧
      reserved.replacement = some reservation.ceremony.id := by
  obtain ⟨handoff, same, _, generation, current, _, rfl⟩ := BrowserSlot.reserve_ok_iff.mp ok
  cases same
  exact ⟨generation, current, rfl⟩

/-- Activating the reservation leaves exactly the observation that recovery reads as active. -/
theorem activation_gives_active {reservation : Reservation} {slot activated : Slot} {now : Option Time}
    (valid : slot.Valid) (ok : slot.activateReplacement (some reservation.handoff) now = .ok activated) :
    activated.generation = reservation.generation + 1 ∧
      activated.current = some reservation.successorSession ∧ activated.replacement = none ∧
      reservation.generation < maxLong ∧ before now (some reservation.expiresAt) = true := by
  unfold Slot.activateReplacement at ok
  obtain ⟨live, _, _, _, _, generation, _, _, below, rfl⟩ :=
    (BrowserSlot.activateReplacementFields_ok_iff valid).mp ok
  simp only [Reservation.handoff] at generation live
  exact ⟨by simp only; omega, rfl, rfl, by omega, live⟩

/--
The whole handoff. Reserve a slot for a valid reservation and activate it.
Then a caller that presents the successor's credential, while the successor's
principal is current and live, is told `AlreadyActive`, also after the
handoff deadline has passed.
-/
theorem recover_after_activation {reservation : Reservation} {slot reserved activated : Slot}
    {activatedAt later : Option Time} {material : Bool} {deliveries : Int}
    (valid : reservation.Valid) (slotValid : slot.Valid)
    (reserve : slot.reserve (some reservation.handoff) = .ok reserved)
    (activate : reserved.activateReplacement (some reservation.handoff) activatedAt = .ok activated)
    (live : before later (some reservation.successorExpiresAt) = true ∧
      before later (some reservation.successorPrincipal.expiresAt) = true) :
    reservation.recover (some reservation.scope.raw) (some reservation.bindingKey) activated.generation
      (RawOption.ofOption activated.current) (BrowserSlot.rawReplacement activated.replacement)
      (.some (some reservation.successorPrincipal.raw)) (.some (some reservation.successorCredential))
      material deliveries later = .ok .alreadyActive := by
  have reservedValid := (BrowserSlot.Step.reserve _ reserve).valid slotValid
  obtain ⟨generation, current, replacement, below, _⟩ := activation_gives_active reservedValid activate
  unfold Reservation.recover
  simp only
  rw [if_neg (by simp [current, replacement, RawOption.ofOption, BrowserSlot.rawReplacement])]
  simp only [Except.ok.injEq]
  rw [if_neg (by simp [live.1, live.2])]
  rw [if_pos]
  refine ⟨⟨below, ?_, ?_, ?_⟩, trivial⟩
  · rw [active_generation valid below]; exact generation
  · rw [current]; rfl
  · rw [replacement]; rfl

/--
While the reservation holds the slot, before its deadline and with the
successor's principal live: the successor's credential may activate, and a
caller without it may be delivered the credential while material and
deliveries remain.
-/
theorem recover_while_pending {reservation : Reservation} {slot reserved : Slot} {now : Option Time}
    {supplied : RawOption Digest} {material : Bool} {deliveries : Int}
    (reserve : slot.reserve (some reservation.handoff) = .ok reserved)
    (known : supplied = .none ∨ supplied = .some (some reservation.predecessorCredential) ∨
      supplied = .some (some reservation.successorCredential))
    (live : before now (some reservation.successorExpiresAt) = true ∧
      before now (some reservation.successorPrincipal.expiresAt) = true)
    (ahead : before now (some reservation.expiresAt) = true) :
    reservation.recover (some reservation.scope.raw) (some reservation.bindingKey) reserved.generation
      (RawOption.ofOption reserved.current) (BrowserSlot.rawReplacement reserved.replacement)
      (.some (some reservation.successorPrincipal.raw)) supplied material deliveries now =
      .ok (if supplied = .some (some reservation.successorCredential) then .activationAvailable
        else if material = true ∧ 0 < deliveries then .deliveryAvailable else .unavailable) := by
  obtain ⟨generation, current, replacement⟩ := reserve_gives_pending reserve
  unfold Reservation.recover
  simp only
  rw [if_neg (by simp [known, current, replacement, RawOption.ofOption, BrowserSlot.rawReplacement])]
  simp only [Except.ok.injEq]
  rw [if_neg (by simp [live.1, live.2])]
  have notActive : ¬((reservation.generation < maxLong ∧
      reserved.generation = ladd reservation.generation 1 ∧
      RawOption.ofOption reserved.current = .some (some reservation.successorSession) ∧
      BrowserSlot.rawReplacement reserved.replacement = .none) ∧
      supplied = .some (some reservation.successorCredential)) := by
    rintro ⟨⟨_, _, _, free⟩, _⟩
    rw [replacement] at free
    simp [BrowserSlot.rawReplacement] at free
  rw [if_neg notActive]
  rw [if_neg]
  intro notPending
  apply notPending
  refine ⟨generation, ?_, ?_, ahead⟩
  · rw [current]; rfl
  · rw [replacement]; rfl

end SpoonbillCore.BrowserReplacement
