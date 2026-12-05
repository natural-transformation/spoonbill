import SpoonbillCore.ViewOwnership

/-!
# View ownership: what each transition does

For each transition of `ViewOwnership.lean`: the exact condition under which it
succeeds, and what it then returns.
-/

namespace SpoonbillCore.ViewOwnership

open Ownership

/-! ## What each transition does -/

private theorem isLong_of_valid {record : Ownership} (valid : record.Valid) : IsLong record.epoch :=
  ⟨by have := minLong_neg; have := valid.1; omega, valid.2.1⟩

/--
F1: a fence exists only for a canonical view, a present owner and an epoch of
at least 1, and it holds exactly these.
-/
theorem Fence.make_some_iff {view : RawView} {owner : Option Uuid} {epoch : Int} {fence : Fence} :
    Fence.make view owner epoch = some fence ↔
      view = .canonical fence.view ∧ owner = some fence.owner ∧ epoch = fence.epoch ∧ 1 ≤ epoch := by
  obtain ⟨fenceView, fenceOwner, fenceEpoch⟩ := fence
  unfold Fence.make
  cases view <;> cases owner <;> simp [RawView.clean]
  rename_i canonical present
  constructor
  · rintro ⟨atLeastOne, rfl, rfl, rfl⟩
    exact ⟨rfl, rfl, rfl, atLeastOne⟩
  · rintro ⟨rfl, rfl, rfl, atLeastOne⟩
    exact ⟨atLeastOne, rfl, rfl, rfl⟩

/-- F6: only the view's binding acquires, only at the epoch it read, and the epoch rises by one. -/
theorem acquire_ok_iff {record result : Ownership} {binding : Option Digest} {expectedEpoch : Int}
    {newOwner : Option Uuid} (valid : record.Valid) :
    record.acquire binding expectedEpoch newOwner = .ok result ↔
      ∃ owner, newOwner = some owner ∧ binding = some record.binding ∧
        record.epoch = expectedEpoch ∧ record.epoch < maxLong ∧
        result = { record with epoch := record.epoch + 1, owner := some owner } := by
  unfold acquire
  cases newOwner with
  | none =>
    constructor
    · intro h; cases h
    · rintro ⟨_, h, _⟩; cases h
  | some owner =>
    simp only
    split
    · rename_i wrong
      constructor
      · intro h; cases h
      · rintro ⟨_, _, same, _⟩; exact absurd same wrong
    · rename_i sameBinding
      split
      · rename_i stale
        constructor
        · intro h; cases h
        · rintro ⟨_, _, _, same, _⟩; exact absurd same stale
      · rename_i sameEpoch
        have bindingEq : binding = some record.binding := Classical.byContradiction sameBinding
        have epochEq : record.epoch = expectedEpoch := Classical.byContradiction sameEpoch
        split
        · rename_i refusal exhausted
          have last := ((Versions.next_error_iff _ _).mp exhausted).1
          constructor
          · intro h; cases h
          · rintro ⟨_, _, _, _, below, _⟩; omega
        · rename_i next advanced
          obtain ⟨rfl, below⟩ := Versions.next_ok (isLong_of_valid valid) advanced
          constructor
          · intro h
            cases h
            exact ⟨owner, rfl, bindingEq, epochEq, below, rfl⟩
          · rintro ⟨other, same, _, _, _, rfl⟩
            cases same
            rfl

/-- F4: a fence validates exactly when it is the record's own fence. -/
theorem validate_ok_iff {record : Ownership} {presented : Option Fence} :
    record.validate presented = .ok () ↔ ∃ fence, presented = some fence ∧ record.fence = .ok fence := by
  unfold validate fence
  cases presented with
  | none =>
    constructor
    · intro h; cases h
    · rintro ⟨_, h, _⟩; cases h
  | some presentedFence =>
    simp only
    split
    · rename_i wrongView
      constructor
      · intro h; cases h
      · rintro ⟨other, same, own⟩
        cases same
        cases held : record.owner with
        | none => rw [held] at own; cases own
        | some owner => rw [held] at own; cases own; exact absurd rfl wrongView
    · rename_i sameView
      split
      · rename_i stale
        constructor
        · intro h; cases h
        · rintro ⟨other, same, own⟩
          cases same
          cases held : record.owner with
          | none => rw [held] at own; cases own
          | some owner => rw [held] at own; cases own; exact absurd rfl stale
      · rename_i sameEpoch
        have viewEq : record.view = presentedFence.view := Classical.byContradiction sameView
        have epochEq : record.epoch = presentedFence.epoch := Classical.byContradiction sameEpoch
        cases held : record.owner with
        | none =>
          simp only
          constructor
          · intro h; cases h
          · rintro ⟨_, _, own⟩; cases own
        | some owner =>
          simp only
          split
          · rename_i wrongOwner
            constructor
            · intro h; cases h
            · rintro ⟨other, same, own⟩
              cases same
              cases own
              exact absurd rfl wrongOwner
          · rename_i sameOwner
            have ownerEq : owner = presentedFence.owner := Classical.byContradiction sameOwner
            constructor
            · intro _
              refine ⟨presentedFence, rfl, ?_⟩
              obtain ⟨view, fenceOwner, epoch⟩ := presentedFence
              simp only at viewEq epochEq ownerEq
              rw [viewEq, epochEq, ownerEq]
            · intro _; rfl

/-- The fence of a record names its view, its owner and its epoch. -/
theorem fence_ok_iff {record : Ownership} {result : Fence} :
    record.fence = .ok result ↔
      record.owner = some result.owner ∧ result.view = record.view ∧ result.epoch = record.epoch := by
  unfold fence
  cases held : record.owner with
  | none =>
    constructor
    · intro h; cases h
    · rintro ⟨h, _⟩; cases h
  | some owner =>
    constructor
    · intro h; cases h; exact ⟨rfl, rfl, rfl⟩
    · rintro ⟨same, view, epoch⟩
      cases same
      obtain ⟨resultView, resultOwner, resultEpoch⟩ := result
      simp only at view epoch
      rw [view, epoch]

/-- The epoch after a release: one more below the last epoch, the same at the last. -/
theorem releasedEpoch_eq {epoch : Int} (long : IsLong epoch) :
    releasedEpoch epoch = if epoch = maxLong then epoch else epoch + 1 := by
  unfold releasedEpoch
  split
  · rename_i next advanced
    obtain ⟨rfl, below⟩ := Versions.next_ok long advanced
    rw [if_neg (by omega)]
  · rename_i refusal exhausted
    rw [if_pos ((Versions.next_error_iff _ _).mp exhausted).1]

/-- F7: a release needs the current owner's fence, clears the owner and never fails for an exhausted epoch. -/
theorem release_ok_iff {record result : Ownership} {presented : Option Fence} (valid : record.Valid) :
    record.release presented = .ok result ↔
      (∃ fence, presented = some fence ∧ record.fence = .ok fence) ∧
        result = { record with
          epoch := if record.epoch = maxLong then record.epoch else record.epoch + 1, owner := none } := by
  unfold release
  rw [← releasedEpoch_eq (isLong_of_valid valid)]
  cases checked : record.validate presented with
  | error refusal =>
    simp only
    constructor
    · intro h; cases h
    · rintro ⟨own, _⟩
      rw [validate_ok_iff.mpr own] at checked
      cases checked
  | ok _ =>
    simp only
    constructor
    · intro h
      cases h
      exact ⟨validate_ok_iff.mp checked, rfl⟩
    · rintro ⟨_, rfl⟩; rfl

end SpoonbillCore.ViewOwnership
