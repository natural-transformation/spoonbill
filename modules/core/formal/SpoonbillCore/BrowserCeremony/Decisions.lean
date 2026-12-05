import SpoonbillCore.BrowserCeremony

/-!
# Browser ceremony: what each transition does

For each transition of `BrowserCeremony.lean`: the exact condition under which
it succeeds, and what it then returns.
-/

namespace SpoonbillCore.BrowserCeremony

open Deadlines
open BrowserSlot (CeremonyId RawCeremonyId usable)
open Record

/-! ## H1: what a record holds -/

/--
A ceremony record that exists has a generation from 0 to the last one and a
purpose of 1 to 96 characters. While it is begun it has no challenge, and
while it is challenged it has one.
-/
theorem valid_fields {record : Record} (valid : record.Valid) :
    0 ≤ record.generation ∧ record.generation ≤ maxLong ∧ 0 < record.purpose.length ∧
      record.purpose.length ≤ 96 ∧ (record.phase = .begun → record.challenge = none) ∧
      (record.phase = .challenged → record.challenge ≠ none) :=
  valid

/-! ## What each transition does -/

/-- H7: a ceremony validates only for its binding, generation and purpose, strictly before its deadline. -/
theorem validate_ok_iff {record : Record} {binding : Option Digest} {currentGeneration : Int}
    {expectedPurpose : Option Text} {now : Option Time} :
    record.validate binding currentGeneration expectedPurpose now = .ok () ↔
      binding = some record.bindingKey ∧ currentGeneration = record.generation ∧
        expectedPurpose = some record.purpose ∧ before now (some record.expiresAt) = true := by
  unfold validate
  split
  · rename_i refused
    constructor
    · intro h; cases h
    · rintro ⟨sameBinding, sameGeneration, samePurpose, _⟩
      rcases refused with other | other | other
      · exact absurd sameBinding other
      · exact absurd sameGeneration other
      · exact absurd samePurpose other
  · rename_i accepted
    have sameBinding : binding = some record.bindingKey :=
      Classical.byContradiction fun other => accepted (.inl other)
    have sameGeneration : currentGeneration = record.generation :=
      Classical.byContradiction fun other => accepted (.inr (.inl other))
    have samePurpose : expectedPurpose = some record.purpose :=
      Classical.byContradiction fun other => accepted (.inr (.inr other))
    split
    · rename_i late
      constructor
      · intro h; cases h
      · rintro ⟨_, _, _, live⟩; rw [late] at live; cases live
    · rename_i live
      constructor
      · intro _
        refine ⟨sameBinding, sameGeneration, samePurpose, ?_⟩
        cases undecided : before now (some record.expiresAt) with
        | true => rfl
        | false => exact absurd undecided live
      · intro _; rfl

/-- A wrong binding, generation or purpose is denied before the deadline is read. -/
theorem validate_denied_first {record : Record} {binding : Option Digest} {currentGeneration : Int}
    {expectedPurpose : Option Text} (now : Option Time)
    (wrong : binding ≠ some record.bindingKey ∨ currentGeneration ≠ record.generation ∨
      expectedPurpose ≠ some record.purpose) :
    record.validate binding currentGeneration expectedPurpose now = .error .denied := by
  unfold validate
  rw [if_pos wrong]

/-- H4: a challenge is bound only to a begun ceremony that has none. -/
theorem bind_ok_iff {record result : Record} {value : Option Challenge} :
    record.bind value = .ok result ↔
      ∃ challenge, value = some challenge ∧ record.phase = .begun ∧ record.challenge = none ∧
        result = { record with challenge := some challenge, phase := .challenged } := by
  unfold Record.bind
  cases value with
  | none =>
    constructor
    · intro h; cases h
    · rintro ⟨_, h, _⟩; cases h
  | some challenge =>
    simp only
    split
    · rename_i refused
      constructor
      · intro h; cases h
      · rintro ⟨_, _, begun, free, _⟩
        rcases refused with other | bound
        · exact absurd begun other
        · exact absurd free bound
    · rename_i accepted
      constructor
      · intro h
        cases h
        exact ⟨challenge, rfl, Classical.byContradiction fun other => accepted (.inl other),
          Classical.byContradiction fun bound => accepted (.inr bound), rfl⟩
      · rintro ⟨other, same, _, _, rfl⟩
        cases same
        rfl

/-- A ceremony is admitted from `Begun` or `Challenged` only. -/
theorem admit_ok_iff {record result : Record} :
    record.admit = .ok result ↔
      (record.phase = .begun ∨ record.phase = .challenged) ∧ result = { record with phase := .admitted } := by
  unfold admit
  split
  · rename_i begun
    constructor
    · intro h; cases h; exact ⟨.inl begun, rfl⟩
    · rintro ⟨_, rfl⟩; rfl
  · rename_i challenged
    constructor
    · intro h; cases h; exact ⟨.inr challenged, rfl⟩
    · rintro ⟨_, rfl⟩; rfl
  · rename_i notBegun notChallenged
    constructor
    · intro h; cases h
    · rintro ⟨begun | challenged, _⟩
      · exact absurd begun notBegun
      · exact absurd challenged notChallenged

/-- H3: only an admitted ceremony commits. -/
theorem committed_ok_iff {record result : Record} :
    record.committed = .ok result ↔
      record.phase = .admitted ∧ result = { record with phase := .committed } := by
  unfold committed
  split
  · rename_i other
    constructor
    · intro h; cases h
    · rintro ⟨admitted, _⟩; exact absurd admitted other
  · rename_i admitted
    constructor
    · intro h; cases h; exact ⟨Classical.byContradiction admitted, rfl⟩
    · rintro ⟨_, rfl⟩; rfl

end SpoonbillCore.BrowserCeremony
