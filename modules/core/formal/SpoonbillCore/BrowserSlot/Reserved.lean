import SpoonbillCore.BrowserSlot.Invariants

/-!
# Browser slot: what a reservation fences

A slot keeps the ceremony, the successor and the deadline of the reservation
that reserved it, and the predecessor stays current at the captured
generation. At activation it compares what is presented with what it holds,
and reads the deadline from its own reservation.

So the slot alone decides which successor activates and until when: a second
reservation for the same ceremony, generation and predecessor activates
nothing, whatever deadline it carries.
-/

namespace SpoonbillCore.BrowserSlot

open Deadlines
open Slot

/-- Two handoffs that hold the same values are the same handoff. -/
theorem Handoff.ext' {first second : Handoff} (held : first.held = second.held)
    (generation : first.generation = second.generation) (predecessor : first.predecessor = second.predecessor) :
    first = second := by
  obtain ⟨ceremony, generation₁, predecessor₁, successor, expiresAt, _⟩ := first
  obtain ⟨ceremony₂, generation₂, predecessor₂, successor₂, expiresAt₂, _⟩ := second
  simp only [Handoff.held, SlotReservation.mk.injEq] at held generation predecessor
  obtain ⟨rfl, rfl, rfl⟩ := held
  subst generation predecessor
  rfl

/--
G5: after a reservation, the slot activates exactly the reservation that
reserved it, before that reservation's deadline. Its successor becomes current.
-/
theorem reserved_activates_iff {slot reserved result : Slot} {first presented : Handoff}
    {now : Option Time} (valid : slot.Valid) (ok : slot.reserve (some first) = .ok reserved) :
    reserved.activateReplacement (some presented) now = .ok result ↔
      presented = first ∧ before now (some first.expiresAt) = true ∧
        result =
          { generation := first.generation + 1, current := some first.successor, reservation := none } := by
  have reservedValid := (Step.reserve _ ok).valid valid
  obtain ⟨_, same, _, generation, current, _, rfl⟩ := reserve_ok_iff.mp ok
  cases same
  rw [activateReplacement_ok_iff reservedValid]
  constructor
  · rintro ⟨handoff, other, predecessor, held, _, live, _, rfl⟩
    cases other
    rw [current] at predecessor
    have sameHandoff : presented = first :=
      Handoff.ext' (Option.some.inj held).symm (by simp only at *; omega) (Option.some.inj predecessor).symm
    subst sameHandoff
    exact ⟨rfl, live, by rw [generation]⟩
  · rintro ⟨rfl, live, rfl⟩
    have below : slot.generation < maxLong := (reservedValid.2.2.2.1 (by simp)).2
    exact ⟨presented, rfl, current, rfl, generation, live, below, by rw [generation]⟩

/--
G5, for the fields of a stored row: after a reservation, the slot activates
only the reserved ceremony, generation, predecessor and successor, before the
reserved deadline.
-/
theorem reserved_fields_activate_iff {slot reserved result : Slot} {first : Handoff}
    {ceremony : Option RawCeremonyId} {expected : Int} {predecessor successor : Option Uuid}
    {now : Option Time} (valid : slot.Valid) (ok : slot.reserve (some first) = .ok reserved) :
    reserved.activateReplacementFields ceremony expected predecessor successor now = .ok result ↔
      usable ceremony = some first.ceremony ∧ expected = first.generation ∧
        predecessor = some first.predecessor ∧ successor = some first.successor ∧
        before now (some first.expiresAt) = true ∧
        result =
          { generation := first.generation + 1, current := some first.successor, reservation := none } := by
  have reservedValid := (Step.reserve _ ok).valid valid
  obtain ⟨_, same, _, generation, current, _, rfl⟩ := reserve_ok_iff.mp ok
  cases same
  rw [activateReplacementFields_ok_iff reservedValid]
  constructor
  · rintro ⟨session, held, sameCurrent, sameHeld, expectedEq, presented, named, succeeding, live, _, rfl⟩
    cases sameHeld
    rw [current] at sameCurrent
    cases sameCurrent
    refine ⟨named, ?_, presented, succeeding, live, ?_⟩
    · rw [← expectedEq]; exact generation
    · simp [generation, Handoff.held]
  · rintro ⟨named, expectedEq, presented, succeeding, live, rfl⟩
    have below : slot.generation < maxLong := (reservedValid.2.2.2.1 (by simp)).2
    refine ⟨first.predecessor, first.held, current, rfl, ?_, presented, named, succeeding, live, below, ?_⟩
    · show slot.generation = expected
      rw [expectedEq]; exact generation
    · simp [generation, Handoff.held]

/--
G5 across every step: once a reservation holds the slot, the only session that
any activation makes current is the reserved successor, whatever a caller
presents. The other way out is a retirement.
-/
theorem reserved_activates_only_exact_successor {slot reserved result : Slot} {first : Handoff}
    (valid : slot.Valid) (ok : slot.reserve (some first) = .ok reserved) (step : Step reserved result) :
    result.current = none ∨ result.current = some first.successor := by
  have reservedValid := (Step.reserve _ ok).valid valid
  obtain ⟨_, same, _, _, _, _, rfl⟩ := reserve_ok_iff.mp ok
  cases same
  rcases pending_step_is_handoff_or_retire reservedValid rfl step with anonymous | ⟨successor, _⟩
  · exact .inl anonymous
  · exact .inr successor

/--
G5: the deadline is the reserved one. At or after it, presenting the reserved
handoff, or its fields, is `Expired`, whatever another reservation carries.
-/
theorem reserved_uses_own_deadline {slot reserved : Slot} {first : Handoff} {now : Option Time}
    (ok : slot.reserve (some first) = .ok reserved) (late : before now (some first.expiresAt) = false) :
    reserved.activateReplacement (some first) now = .error .expired ∧
      reserved.activateReplacementFields first.ceremony.raw first.generation (some first.predecessor)
        (some first.successor) now = .error .expired := by
  obtain ⟨_, same, _, generation, current, _, rfl⟩ := reserve_ok_iff.mp ok
  cases same
  constructor
  · unfold activateReplacement
    simp only [current]
    rw [if_pos (by simp [generation])]
    exact handOff_late late
  · unfold activateReplacementFields
    simp only [current]
    rw [if_pos (by simp [generation, Handoff.held])]
    exact handOff_late late

end SpoonbillCore.BrowserSlot
