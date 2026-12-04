import SpoonbillCore.BrowserSlot

/-!
# Browser slot: what each transition does

For each transition of `BrowserSlot.lean`: the exact condition under which it
succeeds, and what it then returns.
-/

namespace SpoonbillCore.BrowserSlot

open Deadlines

/-! ## What each transition does -/

open Slot

theorem advance_ok_iff {slot result : Slot} {session : Option Uuid} (valid : slot.Valid) :
    slot.advance session = .ok result ↔
      slot.generation < maxLong ∧
        result = { generation := slot.generation + 1, current := session, replacement := none } := by
  have long : IsLong slot.generation := ⟨by have := minLong_neg; have := valid.1; omega, valid.2.1⟩
  unfold advance
  split
  · rename_i last
    constructor
    · intro h; cases h
    · intro h; omega
  · rename_i below
    rw [ladd_one long below]
    constructor
    · intro h
      cases h
      exact ⟨by have := valid.2.1; omega, rfl⟩
    · intro h; rw [h.2]

theorem advance_error_iff {slot : Slot} {session : Option Uuid} {error : SlotError} :
    slot.advance session = .error error ↔ slot.generation = maxLong ∧ error = .exhausted := by
  unfold advance
  split
  · rename_i last
    constructor
    · intro h; cases h; exact ⟨last, rfl⟩
    · intro h; rw [h.2]
  · rename_i below
    constructor
    · intro h; cases h
    · intro h; exact absurd h.1 below

/-- G8: an ordinary activation needs a session, no pending replacement and the exact generation. -/
theorem activate_ok_iff {slot result : Slot} {session : Option Uuid} {expected : Int} (valid : slot.Valid) :
    slot.activate session expected = .ok result ↔
      session ≠ none ∧ slot.replacement = none ∧ slot.generation = expected ∧
        slot.generation < maxLong ∧
        result = { generation := slot.generation + 1, current := session, replacement := none } := by
  unfold activate
  split
  · rename_i refused
    constructor
    · intro h; cases h
    · intro h
      rcases refused with missing | pending | stale
      · exact absurd missing h.1
      · exact absurd h.2.1 pending
      · exact absurd h.2.2.1 stale
  · rename_i admitted
    rw [advance_ok_iff valid]
    constructor
    · intro h
      refine ⟨fun missing => admitted (.inl missing), ?_, ?_, h.1, h.2⟩
      · exact Classical.byContradiction fun pending => admitted (.inr (.inl pending))
      · exact Classical.byContradiction fun stale => admitted (.inr (.inr stale))
    · intro h; exact ⟨h.2.2.2.1, h.2.2.2.2⟩

/-- A reservation keeps the generation and the current session, and records the ceremony. -/
theorem reserve_ok_iff {slot result : Slot} {value : Option Handoff} :
    slot.reserve value = .ok result ↔
      ∃ handoff, value = some handoff ∧ slot.replacement = none ∧
        slot.generation = handoff.generation ∧ slot.current = some handoff.predecessor ∧
        slot.generation ≠ maxLong ∧ result = { slot with replacement := some handoff.ceremony } := by
  unfold reserve
  cases value with
  | none =>
    constructor
    · intro h; cases h
    · rintro ⟨_, h, _⟩; cases h
  | some handoff =>
    simp only
    split
    · rename_i refused
      constructor
      · intro h; cases h
      · rintro ⟨other, same, free, generation, current, _, _⟩
        cases same
        rcases refused with pending | mismatch
        · exact absurd free pending
        · exact absurd ⟨generation, current⟩ mismatch
    · rename_i admitted
      split
      · rename_i last
        constructor
        · intro h; cases h
        · rintro ⟨other, same, _, _, _, below, _⟩; exact absurd last below
      · rename_i below
        constructor
        · intro h
          cases h
          refine ⟨handoff, rfl, ?_, ?_, ?_, below, rfl⟩
          · exact Classical.byContradiction fun pending => admitted (.inl pending)
          · exact (Classical.byContradiction fun mismatch => admitted (.inr mismatch)).1
          · exact (Classical.byContradiction fun mismatch => admitted (.inr mismatch)).2
        · rintro ⟨other, same, _, _, _, _, rfl⟩
          cases same
          rfl

/--
A replacement activates only before its deadline, for the pending ceremony, at
the captured generation, for the current predecessor and another successor.
-/
theorem activateReplacementFields_ok_iff {slot result : Slot} {ceremony : Option RawCeremonyId}
    {expected : Int} {predecessor successor : Option Uuid} {expiresAt now : Option Time}
    (valid : slot.Valid) :
    slot.activateReplacementFields ceremony expected predecessor successor expiresAt now = .ok result ↔
      before now expiresAt = true ∧ successor ≠ none ∧ successor ≠ predecessor ∧
        slot.replacement ≠ none ∧ slot.replacement = usable ceremony ∧
        slot.generation = expected ∧ predecessor ≠ none ∧ slot.current = predecessor ∧
        slot.generation < maxLong ∧
        result = { generation := slot.generation + 1, current := successor, replacement := none } := by
  unfold activateReplacementFields
  split
  · rename_i late
    constructor
    · intro h; cases h
    · intro h; rw [h.1] at late; cases late
  · rename_i live
    split
    · rename_i refused
      constructor
      · intro h; cases h
      · intro h
        rcases refused with missing | same | other | stale
        · exact absurd missing h.2.1
        · exact absurd same h.2.2.1
        · exact absurd ⟨h.2.2.2.1, h.2.2.2.2.1⟩ other
        · exact absurd ⟨h.2.2.2.2.2.1, h.2.2.2.2.2.2.1, h.2.2.2.2.2.2.2.1⟩ stale
    · rename_i admitted
      rw [advance_ok_iff valid]
      have notRefused : ∀ {p : Prop}, (p → successor = none ∨ successor = predecessor ∨
          ¬(slot.replacement ≠ none ∧ slot.replacement = usable ceremony) ∨
          ¬(slot.generation = expected ∧ predecessor ≠ none ∧ slot.current = predecessor)) → ¬p :=
        fun imp holds => admitted (imp holds)
      have pending : slot.replacement ≠ none ∧ slot.replacement = usable ceremony :=
        Classical.byContradiction fun other => admitted (.inr (.inr (.inl other)))
      have captured : slot.generation = expected ∧ predecessor ≠ none ∧ slot.current = predecessor :=
        Classical.byContradiction fun stale => admitted (.inr (.inr (.inr stale)))
      constructor
      · intro h
        refine ⟨?_, notRefused .inl, notRefused (fun same => .inr (.inl same)), pending.1, pending.2,
          captured.1, captured.2.1, captured.2.2, h.1, h.2⟩
        cases undecided : before now expiresAt with
        | true => rfl
        | false => exact absurd undecided live
      · intro h
        exact ⟨h.2.2.2.2.2.2.2.2.1, h.2.2.2.2.2.2.2.2.2⟩

theorem retire_ok_iff {slot result : Slot} (valid : slot.Valid) :
    slot.retire = .ok result ↔
      slot.generation < maxLong ∧
        result = { generation := slot.generation + 1, current := none, replacement := none } :=
  advance_ok_iff valid

end SpoonbillCore.BrowserSlot
