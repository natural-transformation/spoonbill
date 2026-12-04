import SpoonbillCore.BrowserCeremony.Decisions

/-!
# Browser ceremony: invariants

What holds for a ceremony after every transition and along every history.
-/

namespace SpoonbillCore.BrowserCeremony

open Deadlines
open BrowserSlot (CeremonyId RawCeremonyId usable)
open Record

/-! ## Steps and histories -/

/-- One successful transition of a ceremony. A reconciliation always answers. -/
inductive Step : Record → Record → Prop where
  | bind {record result : Record} (value : Option Challenge) :
      record.bind value = .ok result → Step record result
  | admit {record result : Record} : record.admit = .ok result → Step record result
  | committed {record result : Record} : record.committed = .ok result → Step record result
  | reconciled (record : Record) : Step record record.reconciled

/-- How far a ceremony has come. Both ends have the last rank. -/
def rank : Phase → Nat
  | .begun => 0
  | .challenged => 1
  | .admitted => 2
  | .committed => 3
  | .notCommitted => 3

/--
Every step in one statement: what it keeps, and the only moves a phase makes.
`Begun → Challenged` binds the challenge; every other move keeps it.
-/
theorem Step.kinds {record result : Record} (step : Step record result) :
    result.id = record.id ∧ result.completionId = record.completionId ∧
      result.bindingKey = record.bindingKey ∧ result.generation = record.generation ∧
      result.purpose = record.purpose ∧ result.expiresAt = record.expiresAt ∧
      ((record.phase = .begun ∧ record.challenge = none ∧ result.phase = .challenged ∧
          result.challenge ≠ none) ∨
        (result.challenge = record.challenge ∧
          ((record.phase = .begun ∧ result.phase = .admitted) ∨
            (record.phase = .challenged ∧ result.phase = .admitted) ∨
            (record.phase = .admitted ∧ result.phase = .committed) ∨
            (record.phase = .committed ∧ result.phase = .committed) ∨
            (record.phase ≠ .committed ∧ result.phase = .notCommitted)))) := by
  cases step with
  | bind value ok =>
    obtain ⟨challenge, _, begun, free, rfl⟩ := bind_ok_iff.mp ok
    exact ⟨rfl, rfl, rfl, rfl, rfl, rfl, .inl ⟨begun, free, rfl, by simp⟩⟩
  | admit ok =>
    obtain ⟨phase, rfl⟩ := admit_ok_iff.mp ok
    refine ⟨rfl, rfl, rfl, rfl, rfl, rfl, .inr ⟨rfl, ?_⟩⟩
    rcases phase with begun | challenged
    · exact .inl ⟨begun, rfl⟩
    · exact .inr (.inl ⟨challenged, rfl⟩)
  | committed ok =>
    obtain ⟨admitted, rfl⟩ := committed_ok_iff.mp ok
    exact ⟨rfl, rfl, rfl, rfl, rfl, rfl, .inr ⟨rfl, .inr (.inr (.inl ⟨admitted, rfl⟩))⟩⟩
  | reconciled =>
    unfold Record.reconciled
    split
    · rename_i done
      exact ⟨rfl, rfl, rfl, rfl, rfl, rfl, .inr ⟨rfl, .inr (.inr (.inr (.inl ⟨done, done⟩)))⟩⟩
    · rename_i open_
      exact ⟨rfl, rfl, rfl, rfl, rfl, rfl, .inr ⟨rfl, .inr (.inr (.inr (.inr ⟨open_, rfl⟩)))⟩⟩

/-! ## H1: every transition keeps the record valid -/

theorem Step.valid {record result : Record} (valid : record.Valid) (step : Step record result) :
    result.Valid := by
  obtain ⟨nonNegative, long, nonEmpty, short, begunRule, challengedRule⟩ := valid
  obtain ⟨_, _, _, generation, purpose, _, moved⟩ := step.kinds
  refine ⟨by omega, by omega, by rw [purpose]; exact nonEmpty, by rw [purpose]; exact short, ?_, ?_⟩
  · intro begun
    rcases moved with ⟨_, _, phase, _⟩ | ⟨_, ⟨_, phase⟩ | ⟨_, phase⟩ | ⟨_, phase⟩ | ⟨_, phase⟩ | ⟨_, phase⟩⟩ <;>
      rw [phase] at begun <;> cases begun
  · intro challenged
    rcases moved with ⟨_, _, _, bound⟩ | ⟨_, ⟨_, phase⟩ | ⟨_, phase⟩ | ⟨_, phase⟩ | ⟨_, phase⟩ | ⟨_, phase⟩⟩
    · exact bound
    all_goals rw [phase] at challenged; cases challenged

theorem history_valid {record result : Record} (valid : record.Valid) (history : Star Step record result) :
    result.Valid :=
  history.keeps (fun _ _ step valid => step.valid valid) valid

/-! ## H6: a ceremony keeps the facts it captured -/

theorem history_identity {record result : Record} (history : Star Step record result) :
    result.id = record.id ∧ result.completionId = record.completionId ∧
      result.bindingKey = record.bindingKey ∧ result.generation = record.generation ∧
      result.purpose = record.purpose ∧ result.expiresAt = record.expiresAt := by
  induction history with
  | refl => exact ⟨rfl, rfl, rfl, rfl, rfl, rfl⟩
  | tail _ last ih =>
    obtain ⟨id, completionId, bindingKey, generation, purpose, expiresAt, _⟩ := last.kinds
    exact ⟨id.trans ih.1, completionId.trans ih.2.1, bindingKey.trans ih.2.2.1,
      generation.trans ih.2.2.2.1, purpose.trans ih.2.2.2.2.1, expiresAt.trans ih.2.2.2.2.2⟩

/-! ## H2: a ceremony only moves forward, and both ends are final -/

theorem Step.rank_le {record result : Record} (step : Step record result) :
    rank record.phase ≤ rank result.phase := by
  obtain ⟨_, _, _, _, _, _, moved⟩ := step.kinds
  rcases moved with ⟨from_, _, to, _⟩ |
    ⟨_, ⟨from_, to⟩ | ⟨from_, to⟩ | ⟨from_, to⟩ | ⟨from_, to⟩ | ⟨_, to⟩⟩
  · rw [from_, to]; decide
  · rw [from_, to]; decide
  · rw [from_, to]; decide
  · rw [from_, to]; decide
  · rw [from_, to]; decide
  · rw [to]; cases record.phase <;> decide

theorem history_rank_le {record result : Record} (history : Star Step record result) :
    rank record.phase ≤ rank result.phase := by
  induction history with
  | refl => exact Nat.le_refl _
  | tail _ last ih => exact Nat.le_trans ih last.rank_le

/-- A committed ceremony stays committed. -/
theorem Step.committed_final {record result : Record} (step : Step record result)
    (done : record.phase = .committed) : result.phase = .committed := by
  obtain ⟨_, _, _, _, _, _, moved⟩ := step.kinds
  rcases moved with ⟨from_, _⟩ | ⟨_, ⟨from_, _⟩ | ⟨from_, _⟩ | ⟨from_, _⟩ | ⟨_, to⟩ | ⟨open_, _⟩⟩
  · rw [done] at from_; cases from_
  · rw [done] at from_; cases from_
  · rw [done] at from_; cases from_
  · rw [done] at from_; cases from_
  · exact to
  · exact absurd done open_

/-- H5: a ceremony that was reconciled as not committed never commits. -/
theorem Step.notCommitted_final {record result : Record} (step : Step record result)
    (ended : record.phase = .notCommitted) : result.phase = .notCommitted := by
  obtain ⟨_, _, _, _, _, _, moved⟩ := step.kinds
  rcases moved with ⟨from_, _⟩ | ⟨_, ⟨from_, _⟩ | ⟨from_, _⟩ | ⟨from_, _⟩ | ⟨from_, _⟩ | ⟨_, to⟩⟩
  · rw [ended] at from_; cases from_
  · rw [ended] at from_; cases from_
  · rw [ended] at from_; cases from_
  · rw [ended] at from_; cases from_
  · rw [ended] at from_; cases from_
  · exact to

theorem history_committed_final {record result : Record} (history : Star Step record result)
    (done : record.phase = .committed) : result.phase = .committed :=
  history.keeps (P := fun record => record.phase = .committed)
    (fun _ _ step phase => step.committed_final phase) done

theorem history_notCommitted_final {record result : Record} (history : Star Step record result)
    (ended : record.phase = .notCommitted) : result.phase = .notCommitted :=
  history.keeps (P := fun record => record.phase = .notCommitted)
    (fun _ _ step phase => step.notCommitted_final phase) ended

/-- `reconciled` keeps a commit, ends everything else, and doing it twice changes nothing more. -/
theorem reconciled_phase (record : Record) :
    record.reconciled.phase = if record.phase = .committed then .committed else .notCommitted := by
  unfold Record.reconciled
  split
  · rename_i done; exact done
  · rfl

theorem reconciled_idempotent (record : Record) : record.reconciled.reconciled = record.reconciled := by
  by_cases done : record.phase = .committed <;> simp [Record.reconciled, done]

/-! ## H3: each move happens at most once -/

/-- Once a ceremony has left `Begun`, no challenge is bound to it again. -/
theorem bind_once {record later : Record} (history : Star Step record later)
    (left : record.phase ≠ .begun) (value : Challenge) : later.bind (some value) = .error .used := by
  have grown := history_rank_le history
  have laterLeft : later.phase ≠ .begun := by
    intro begun
    rw [begun] at grown
    apply left
    cases phase : record.phase with
    | begun => rfl
    | challenged => rw [phase] at grown; simp [rank] at grown
    | admitted => rw [phase] at grown; simp [rank] at grown
    | committed => rw [phase] at grown; simp [rank] at grown
    | notCommitted => rw [phase] at grown; simp [rank] at grown
  unfold Record.bind
  simp only
  rw [if_pos (.inl laterLeft)]

/-- Once a ceremony was admitted, it is never admitted again. -/
theorem admit_once {record later : Record} (history : Star Step record later)
    (admitted : 2 ≤ rank record.phase) : later.admit = .error .used := by
  have grown := history_rank_le history
  generalize rank record.phase = start at grown admitted
  unfold Record.admit
  cases phase : later.phase <;> rw [phase] at grown <;> simp [rank] at grown ⊢ <;> omega

/-- Once a ceremony has ended, it never commits (again). -/
theorem commit_once {record later : Record} (history : Star Step record later)
    (ended : 3 ≤ rank record.phase) : later.committed = .error .used := by
  have grown := history_rank_le history
  generalize rank record.phase = start at grown ended
  unfold Record.committed
  have notAdmitted : later.phase ≠ .admitted := by
    intro admitted
    rw [admitted] at grown
    simp [rank] at grown
    omega
  rw [if_pos notAdmitted]

/-! ## H4: a bound challenge never changes -/

theorem Step.challenge_kept {record result : Record} {challenge : Challenge} (step : Step record result)
    (bound : record.challenge = some challenge) : result.challenge = some challenge := by
  obtain ⟨_, _, _, _, _, _, moved⟩ := step.kinds
  rcases moved with ⟨_, free, _⟩ | ⟨kept, _⟩
  · rw [bound] at free; cases free
  · rw [kept]; exact bound

theorem history_challenge_kept {record result : Record} {challenge : Challenge}
    (history : Star Step record result) (bound : record.challenge = some challenge) :
    result.challenge = some challenge :=
  history.keeps (P := fun record => record.challenge = some challenge)
    (fun _ _ step kept => step.challenge_kept kept) bound

/-- From `Admitted` on, a ceremony keeps what admission had: a challenge, or none. -/
theorem Step.challenge_after_admission {record result : Record} (step : Step record result)
    (admitted : 2 ≤ rank record.phase) : result.challenge = record.challenge := by
  obtain ⟨_, _, _, _, _, _, moved⟩ := step.kinds
  rcases moved with ⟨begun, _⟩ | ⟨kept, _⟩
  · rw [begun] at admitted; simp [rank] at admitted
  · exact kept

/-! ## H8: `reconstitute` accepts exactly the records that a ceremony reaches -/

theorem reconstitute_some_iff {id : Option RawCeremonyId} {completionId : Option Uuid}
    {bindingKey : Option Digest} {generation : Int} {purpose : Option Text} {expiresAt : Option Time}
    {challenge : RawOption Challenge} {phase : Option Phase} {record : Record} :
    reconstitute id completionId bindingKey generation purpose expiresAt challenge phase = some record ↔
      usable id = some record.id ∧ completionId = some record.completionId ∧
        bindingKey = some record.bindingKey ∧ record.generation = generation ∧
        purpose = some record.purpose ∧ expiresAt = some record.expiresAt ∧
        challenge.clean = some record.challenge ∧ phase = some record.phase ∧ record.Valid := by
  unfold reconstitute
  split
  · rename_i cleanId cleanCompletion cleanBinding cleanPurpose cleanExpiry cleanChallenge cleanPhase idEq
      challengeEq
    simp only
    split
    · rename_i valid
      constructor
      · intro h
        cases h
        exact ⟨idEq, rfl, rfl, rfl, rfl, rfl, challengeEq, rfl, valid⟩
      · rintro ⟨sameId, sameCompletion, sameBinding, rfl, samePurpose, sameExpiry, sameChallenge,
          samePhase, _⟩
        rw [idEq] at sameId
        rw [challengeEq] at sameChallenge
        cases sameId
        cases sameCompletion
        cases sameBinding
        cases samePurpose
        cases sameExpiry
        cases sameChallenge
        cases samePhase
        rfl
    · rename_i invalid
      constructor
      · intro h; cases h
      · rintro ⟨sameId, sameCompletion, sameBinding, rfl, samePurpose, sameExpiry, sameChallenge,
          samePhase, valid⟩
        rw [idEq] at sameId
        rw [challengeEq] at sameChallenge
        cases sameId
        cases sameCompletion
        cases sameBinding
        cases samePurpose
        cases sameExpiry
        cases sameChallenge
        cases samePhase
        exact absurd valid invalid
  · rename_i missing
    constructor
    · intro h; cases h
    · rintro ⟨sameId, sameCompletion, sameBinding, _, samePurpose, sameExpiry, sameChallenge, samePhase, _⟩
      exact absurd samePhase
        (missing _ _ _ _ _ _ _ sameId sameCompletion sameBinding samePurpose sameExpiry sameChallenge)

/-- Every valid record reads back as itself. -/
theorem reconstitute_of_valid {record : Record} (valid : record.Valid) :
    reconstitute record.id.raw (some record.completionId) (some record.bindingKey) record.generation
      (some record.purpose) (some record.expiresAt) (RawOption.ofOption record.challenge)
      (some record.phase) = some record :=
  reconstitute_some_iff.mpr ⟨by simp, rfl, rfl, rfl, rfl, rfl, by simp, rfl, valid⟩

/-- A new ceremony is begun, has no challenge, and is valid. -/
theorem begin_some {id : Option RawCeremonyId} {completionId : Option Uuid} {bindingKey : Option Digest}
    {generation : Int} {purpose : Option Text} {expiresAt : Option Time} {record : Record}
    (ok : begin id completionId bindingKey generation purpose expiresAt = some record) :
    record.phase = .begun ∧ record.challenge = none ∧ record.Valid := by
  unfold begin at ok
  obtain ⟨_, _, _, _, _, _, challenge, phase, valid⟩ := reconstitute_some_iff.mp ok
  simp [RawOption.clean] at challenge
  exact ⟨(Option.some.inj phase).symm, challenge.symm, valid⟩

/-- A record that a history reaches from a new ceremony: from a record that `begin` returns. -/
def Reachable (record : Record) : Prop :=
  ∃ id completionId bindingKey generation purpose expiresAt first,
    begin id completionId bindingKey generation purpose expiresAt = some first ∧ Star Step first record

/-- H8: the valid records are exactly the reachable ones. -/
theorem valid_iff_reachable (record : Record) : record.Valid ↔ Reachable record := by
  constructor
  · intro valid
    obtain ⟨id, completionId, bindingKey, generation, purpose, expiresAt, challenge, phase⟩ := record
    obtain ⟨nonNegative, long, nonEmpty, short, begunRule, challengedRule⟩ := valid
    simp only at nonNegative long nonEmpty short begunRule challengedRule
    -- The ceremony as it began, and as it was after binding the challenge it has now.
    let first : Record :=
      { id, completionId, bindingKey, generation, purpose, expiresAt, challenge := none, phase := .begun }
    have firstValid : first.Valid :=
      ⟨nonNegative, long, nonEmpty, short, fun _ => rfl, fun challenged => by cases challenged⟩
    have begun : begin id.raw (some completionId) (some bindingKey) generation (some purpose)
        (some expiresAt) = some first := reconstitute_of_valid firstValid
    refine ⟨_, _, _, _, _, _, first, begun, ?_⟩
    cases challenge with
    | none =>
      cases phase with
      | begun => exact .refl _
      | challenged => exact absurd rfl (challengedRule rfl)
      | admitted => exact .single (.admit (admit_ok_iff.mpr ⟨.inl rfl, rfl⟩))
      | committed =>
        exact .tail (.single (.admit (admit_ok_iff.mpr ⟨.inl rfl, rfl⟩)))
          (.committed (committed_ok_iff.mpr ⟨rfl, rfl⟩))
      | notCommitted => exact .single (.reconciled first)
    | some bound =>
      let challenged : Record := { first with challenge := some bound, phase := .challenged }
      have toChallenged : Star Step first challenged :=
        .single (.bind (some bound) (bind_ok_iff.mpr ⟨bound, rfl, rfl, rfl, rfl⟩))
      cases phase with
      | begun => exact absurd (begunRule rfl) (by simp)
      | challenged => exact toChallenged
      | admitted => exact .tail toChallenged (.admit (admit_ok_iff.mpr ⟨.inr rfl, rfl⟩))
      | committed =>
        exact .tail (.tail toChallenged (.admit (admit_ok_iff.mpr ⟨.inr rfl, rfl⟩)))
          (.committed (committed_ok_iff.mpr ⟨rfl, rfl⟩))
      | notCommitted => exact .tail toChallenged (.reconciled challenged)
  · rintro ⟨_, _, _, _, _, _, first, begun, history⟩
    exact history_valid (begin_some begun).2.2 history

end SpoonbillCore.BrowserCeremony
