import SpoonbillCore.SensitivePresentation

/-!
# Sensitive presentation: what each transition does

For `prepare` and each transition of `SensitivePresentation.lean`: the exact
condition under which it succeeds, and what it then returns.
-/

namespace SpoonbillCore.SensitivePresentation

open Deadlines
open Presentation

/-! ## J8: a new presentation -/

/-- A presentation is valid whatever its phase is. -/
theorem valid_of_phase {presentation : Presentation} (phase : Phase) :
    ({ presentation with phase } : Presentation).Valid ↔ presentation.Valid := Iff.rfl

/--
A valid presentation has a complete binding: its connection, region,
presentation id and audience are present. Its deadline is after its issue
time, and at most five minutes after it.
-/
theorem valid_fields {presentation : Presentation} (valid : presentation.Valid) :
    presentation.binding.connectionId ≠ none ∧ presentation.binding.regionId ≠ none ∧
      presentation.binding.presentationId ≠ none ∧ presentation.binding.audience ≠ none ∧
      presentation.issuedAt < presentation.expiresAt ∧
      presentation.expiresAt - presentation.issuedAt ≤ maximumLifetime :=
  ⟨valid.1.1, valid.1.2.1, valid.1.2.2.1, valid.1.2.2.2, valid.2.1, valid.2.2⟩

/-- A presentation is prepared only for a complete binding, a purpose and a lifetime of at most five minutes. -/
theorem prepare_ok_iff {binding : Option Binding} {purpose : Option Uuid} {issuedAt expiresAt : Option Time}
    {result : Presentation} :
    prepare binding purpose issuedAt expiresAt = .ok result ↔
      binding = some result.binding ∧ purpose = some result.purpose ∧ issuedAt = some result.issuedAt ∧
        expiresAt = some result.expiresAt ∧ result.phase = .prepared ∧ result.Valid := by
  unfold prepare
  cases binding with
  | none =>
    constructor
    · intro h; cases h
    · rintro ⟨h, _⟩; cases h
  | some binding =>
    simp only
    split
    · rename_i incomplete
      constructor
      · intro h; cases h
      · rintro ⟨same, _, _, _, _, valid⟩
        cases same
        exact absurd valid.1 incomplete
    · rename_i complete
      have complete : binding.Complete := Classical.byContradiction complete
      cases purpose with
      | none =>
        constructor
        · intro h; cases h
        · rintro ⟨_, h, _⟩; cases h
      | some purpose =>
        simp only
        split
        · rename_i issued expires
          split
          · rename_i wrong
            constructor
            · intro h; cases h
            · rintro ⟨_, _, sameIssued, sameExpires, _, valid⟩
              cases sameIssued
              cases sameExpires
              have := valid.2.1
              have := valid.2.2
              omega
          · rename_i right
            constructor
            · intro h
              cases h
              exact ⟨rfl, rfl, rfl, rfl, rfl, complete, by simp only; omega, by simp only; omega⟩
            · rintro ⟨sameBinding, samePurpose, sameIssued, sameExpires, phase, _⟩
              cases sameBinding
              cases samePurpose
              cases sameIssued
              cases sameExpires
              obtain ⟨_, _, _, _, resultPhase⟩ := result
              simp only at phase
              rw [phase]
        · rename_i missing
          constructor
          · intro h; cases h
          · rintro ⟨_, _, sameIssued, sameExpires, _⟩
            exact (missing _ _ sameIssued sameExpires).elim

/-! ## What each transition does -/

/-- J4: the check passes only for the presentation's binding, while it is open, inside its window. -/
theorem check_ok_iff {presentation : Presentation} {presented : Option Binding} {now : Option Time} :
    presentation.check presented now = .ok () ↔
      presented = some presentation.binding ∧
        (∀ reason outcome, presentation.phase ≠ .closed reason outcome) ∧
        ∃ time, now = some time ∧ presentation.issuedAt ≤ time ∧ time < presentation.expiresAt := by
  unfold check
  split
  · rename_i wrong
    constructor
    · intro h; cases h
    · rintro ⟨same, _⟩; exact absurd same wrong
  · rename_i same
    have same : presented = some presentation.binding := Classical.byContradiction same
    split
    · rename_i reason outcome closed
      constructor
      · intro h; cases h
      · rintro ⟨_, open_, _⟩; exact absurd closed (open_ reason outcome)
    · rename_i open_
      split
      · rename_i outside
        constructor
        · intro h; cases h
        · rintro ⟨_, _, time, rfl, issued, expires⟩
          simp at outside
          omega
      · rename_i inside
        constructor
        · intro _
          refine ⟨same, fun reason outcome closed => open_ reason outcome closed, ?_⟩
          cases now with
          | none => simp at inside
          | some time =>
            simp at inside
            exact ⟨time, rfl, by omega, by omega⟩
        · intro _; rfl

theorem emitted_ok_iff {presentation result : Presentation} {presented : Option Binding} {now : Option Time} :
    presentation.emitted presented now = .ok result ↔
      presentation.check presented now = .ok () ∧ presentation.phase = .prepared ∧
        result = { presentation with phase := .emitted } := by
  unfold emitted
  cases checked : presentation.check presented now with
  | error refusal =>
    constructor
    · intro h; cases h
    · rintro ⟨h, _⟩; cases h
  | ok _ =>
    simp only
    split
    · rename_i prepared
      constructor
      · intro h; cases h; exact ⟨trivial, prepared, rfl⟩
      · rintro ⟨_, _, rfl⟩; rfl
    · rename_i other
      constructor
      · intro h; cases h
      · rintro ⟨_, prepared, _⟩; exact absurd prepared other

/-- J6: an acknowledgement needs an emitted presentation; a second one changes nothing. -/
theorem acknowledge_ok_iff {presentation result : Presentation} {presented : Option Binding}
    {now : Option Time} :
    presentation.acknowledge presented now = .ok result ↔
      presentation.check presented now = .ok () ∧
        ((presentation.phase = .emitted ∧ result = { presentation with phase := .browserAcknowledged }) ∨
          (presentation.phase = .browserAcknowledged ∧ result = presentation)) := by
  unfold acknowledge
  cases checked : presentation.check presented now with
  | error refusal =>
    constructor
    · intro h; cases h
    · rintro ⟨h, _⟩; cases h
  | ok _ =>
    simp only
    split
    · rename_i emitted
      constructor
      · intro h; cases h; exact ⟨trivial, .inl ⟨emitted, rfl⟩⟩
      · rintro ⟨_, ⟨_, rfl⟩ | ⟨acknowledged, _⟩⟩
        · rfl
        · rw [emitted] at acknowledged; cases acknowledged
    · rename_i acknowledged
      constructor
      · intro h; cases h; exact ⟨trivial, .inr ⟨acknowledged, rfl⟩⟩
      · rintro ⟨_, ⟨emitted, _⟩ | ⟨_, rfl⟩⟩
        · rw [acknowledged] at emitted; cases emitted
        · rfl
    · rename_i notEmitted notAcknowledged
      constructor
      · intro h; cases h
      · rintro ⟨_, ⟨emitted, _⟩ | ⟨acknowledged, _⟩⟩
        · exact absurd emitted notEmitted
        · exact absurd acknowledged notAcknowledged

/-- J5: a presentation expires only at or after its deadline, or at a missing time. -/
theorem expire_ok_iff {presentation result : Presentation} {now : Option Time} :
    presentation.expire now = .ok result ↔
      before now (some presentation.expiresAt) = false ∧ result = presentation.close .expired := by
  unfold expire
  split
  · rename_i early
    constructor
    · intro h; cases h
    · rintro ⟨late, _⟩; rw [early] at late; cases late
  · rename_i late
    constructor
    · intro h
      cases h
      refine ⟨?_, rfl⟩
      cases undecided : before now (some presentation.expiresAt) with
      | false => rfl
      | true => exact absurd undecided late
    · rintro ⟨_, rfl⟩; rfl

/-- J7: at a missing time a presentation expires. -/
theorem expire_missing_time (presentation : Presentation) :
    presentation.expire none = .ok (presentation.close .expired) := by
  rw [expire_ok_iff]
  exact ⟨by simp, rfl⟩

/-- J7: at a missing time nothing is emitted or acknowledged. -/
theorem missing_time_refused (presentation : Presentation) (presented : Option Binding)
    (result : Presentation) :
    presentation.emitted presented none ≠ .ok result ∧
      presentation.acknowledge presented none ≠ .ok result := by
  constructor
  · intro ok
    obtain ⟨_, _, time, missing, _⟩ := check_ok_iff.mp (emitted_ok_iff.mp ok).1
    cases missing
  · intro ok
    obtain ⟨_, _, time, missing, _⟩ := check_ok_iff.mp (acknowledge_ok_iff.mp ok).1
    cases missing

/-! ## J8: the constructor -/

/--
The constructor builds a presentation exactly from a complete binding, a
purpose, a lifetime of at most five minutes and a phase with no missing part.
So Java code that calls it gets no presentation that `prepare` and the
transitions could not have built.
-/
theorem construct_some_iff {binding : Option Binding} {purpose : Option Uuid}
    {issuedAt expiresAt : Option Time} {phase : RawPhase} {result : Presentation} :
    construct binding purpose issuedAt expiresAt phase = some result ↔
      binding = some result.binding ∧ purpose = some result.purpose ∧ issuedAt = some result.issuedAt ∧
        expiresAt = some result.expiresAt ∧ phase.known = some result.phase ∧ result.Valid := by
  unfold construct
  cases made : prepare binding purpose issuedAt expiresAt with
  | error refusal =>
    constructor
    · intro h; cases h
    · rintro ⟨sameBinding, samePurpose, sameIssued, sameExpires, _, valid⟩
      have prepared : prepare binding purpose issuedAt expiresAt = .ok { result with phase := .prepared } :=
        prepare_ok_iff.mpr ⟨sameBinding, samePurpose, sameIssued, sameExpires, rfl, valid⟩
      rw [made] at prepared
      cases prepared
  | ok prepared =>
    obtain ⟨sameBinding, samePurpose, sameIssued, sameExpires, _, valid⟩ := prepare_ok_iff.mp made
    cases known : phase.known with
    | none =>
      constructor
      · intro h; cases h
      · rintro ⟨_, _, _, _, h, _⟩; cases h
    | some value =>
      constructor
      · intro h
        cases h
        exact ⟨sameBinding, samePurpose, sameIssued, sameExpires, rfl, valid⟩
      · rintro ⟨otherBinding, otherPurpose, otherIssued, otherExpires, phaseEq, resultValid⟩
        -- `prepare` builds the same presentation, in its first phase.
        have again : prepare binding purpose issuedAt expiresAt = .ok { result with phase := .prepared } :=
          prepare_ok_iff.mpr
            ⟨otherBinding, otherPurpose, otherIssued, otherExpires, rfl, (valid_of_phase _).mpr resultValid⟩
        rw [made] at again
        cases again
        cases Option.some.inj phaseEq
        rfl

end SpoonbillCore.SensitivePresentation
