import SpoonbillCore.ViewOwnership.Decisions

/-!
# View ownership: invariants

What holds for a record after every transition and along every history.
-/

namespace SpoonbillCore.ViewOwnership

open Ownership

/-! ## Steps and histories -/

/-- One successful transition of a record. -/
inductive Step : Ownership → Ownership → Prop where
  | acquire {record result : Ownership} (binding : Option Digest) (expectedEpoch : Int)
      (newOwner : Option Uuid) :
      record.acquire binding expectedEpoch newOwner = .ok result → Step record result
  | release {record result : Ownership} (presented : Option Fence) :
      record.release presented = .ok result → Step record result

/--
The three kinds of step: an acquisition raises the epoch by one and sets an
owner; a release below the last epoch raises it by one and clears the owner; a
release at the last epoch keeps it and clears the owner.
-/
theorem Step.kinds {record result : Ownership} (valid : record.Valid) (step : Step record result) :
    result.view = record.view ∧ result.binding = record.binding ∧
      ((result.epoch = record.epoch + 1 ∧ record.epoch < maxLong) ∨
        (result.epoch = record.epoch ∧ record.epoch = maxLong ∧ record.owner ≠ none ∧
          result.owner = none)) := by
  cases step with
  | acquire binding expectedEpoch newOwner ok =>
    obtain ⟨owner, _, _, _, below, rfl⟩ := (acquire_ok_iff valid).mp ok
    exact ⟨rfl, rfl, .inl ⟨rfl, below⟩⟩
  | release presented ok =>
    obtain ⟨⟨fence, _, own⟩, rfl⟩ := (release_ok_iff valid).mp ok
    refine ⟨rfl, rfl, ?_⟩
    by_cases last : record.epoch = maxLong
    · refine .inr ⟨by simp [last], last, ?_, rfl⟩
      rw [(fence_ok_iff.mp own).1]
      simp
    · refine .inl ⟨by simp [last], ?_⟩
      have := valid.2.1
      omega

/-! ## F1: every transition keeps the record valid -/

theorem Step.valid {record result : Ownership} (valid : record.Valid) (step : Step record result) :
    result.Valid := by
  have nonNegative := valid.1
  have long := valid.2.1
  obtain ⟨_, _, raised | ⟨same, _, _, cleared⟩⟩ := step.kinds valid
  · exact ⟨by omega, by omega, fun _ => by omega⟩
  · exact ⟨by omega, by omega, fun owned => absurd cleared owned⟩

theorem history_valid {record result : Ownership} (valid : record.Valid)
    (history : Star Step record result) : result.Valid :=
  history.keeps (fun _ _ step valid => step.valid valid) valid

/-- `create` builds a valid, unowned record at the floor, or refuses. -/
theorem create_valid {view : RawView} {binding : Option Digest} {floor : Int} {record : Ownership}
    (long : floor ≤ maxLong) (ok : create view binding floor = some record) :
    record.Valid ∧ record.owner = none ∧ record.epoch = floor := by
  unfold create at ok
  split at ok
  · split at ok
    · cases ok
      exact ⟨⟨by assumption, long, fun owned => absurd rfl owned⟩, rfl, rfl⟩
    · cases ok
  · cases ok

/-- `firstClaim` builds a valid record whose owner holds the floor itself. -/
theorem firstClaim_ok_iff {view : RawView} {binding : Option Digest} {floor : Int}
    {owner : Option Uuid} {record : Ownership} :
    firstClaim view binding floor owner = .ok record ↔
      ∃ cleanView digest holder, view.clean = some cleanView ∧ binding = some digest ∧
        owner = some holder ∧ 1 ≤ floor ∧
        record = { view := cleanView, binding := digest, epoch := floor, owner := some holder } := by
  unfold firstClaim
  cases view.clean with
  | none =>
    constructor
    · intro h; cases h
    · rintro ⟨_, _, _, h, _⟩; cases h
  | some cleanView =>
    cases binding with
    | none =>
      constructor
      · intro h; cases h
      · rintro ⟨_, _, _, _, h, _⟩; cases h
    | some digest =>
      cases owner with
      | none =>
        constructor
        · intro h; cases h
        · rintro ⟨_, _, _, _, _, h, _⟩; cases h
      | some holder =>
        simp only
        split
        · rename_i low
          constructor
          · intro h; cases h
          · rintro ⟨_, _, _, _, _, _, high, _⟩; omega
        · rename_i high
          constructor
          · intro h
            cases h
            exact ⟨cleanView, digest, holder, rfl, rfl, rfl, by omega, rfl⟩
          · rintro ⟨_, _, _, sameView, sameBinding, sameOwner, _, rfl⟩
            cases sameView
            cases sameBinding
            cases sameOwner
            rfl

theorem firstClaim_valid {view : RawView} {binding : Option Digest} {floor : Int}
    {owner : Option Uuid} {record : Ownership} (long : floor ≤ maxLong)
    (ok : firstClaim view binding floor owner = .ok record) : record.Valid := by
  obtain ⟨_, _, _, _, _, _, positive, rfl⟩ := firstClaim_ok_iff.mp ok
  exact ⟨by show 0 ≤ floor; omega, long, fun _ => positive⟩

/-- The fence of a valid record is a valid fence: its constructor never refuses it. -/
theorem fence_valid {record : Ownership} {result : Fence} (valid : record.Valid)
    (ok : record.fence = .ok result) : result.Valid := by
  obtain ⟨owned, _, epoch⟩ := fence_ok_iff.mp ok
  have positive := valid.2.2 (by rw [owned]; simp)
  have long := valid.2.1
  unfold Fence.Valid
  omega

/-- The fence of a valid record has an epoch from 1 to the last one. -/
theorem fence_epoch {record : Ownership} {result : Fence} (valid : record.Valid)
    (ok : record.fence = .ok result) : 1 ≤ result.epoch ∧ result.epoch ≤ maxLong :=
  fence_valid valid ok

/-! ## F2: a record keeps its view and its binding -/

theorem history_identity {record result : Ownership} (valid : record.Valid)
    (history : Star Step record result) :
    result.view = record.view ∧ result.binding = record.binding := by
  induction history with
  | refl => exact ⟨rfl, rfl⟩
  | tail earlier last ih =>
    obtain ⟨view, binding, _⟩ := last.kinds (history_valid valid earlier)
    exact ⟨view.trans ih.1, binding.trans ih.2⟩

/-! ## F3: the epoch never falls -/

theorem Step.epoch_le {record result : Ownership} (valid : record.Valid) (step : Step record result) :
    record.epoch ≤ result.epoch := by
  obtain ⟨_, _, raised | same⟩ := step.kinds valid <;> omega

theorem history_epoch_le {record result : Ownership} (valid : record.Valid)
    (history : Star Step record result) : record.epoch ≤ result.epoch := by
  induction history with
  | refl => exact Int.le_refl _
  | tail earlier last ih => exact Int.le_trans ih (last.epoch_le (history_valid valid earlier))

/-- An acquisition issues an epoch above every epoch the record has had. -/
theorem acquire_issues_new_epoch {first record result : Ownership} {binding : Option Digest}
    {expectedEpoch : Int} {newOwner : Option Uuid} (valid : first.Valid)
    (history : Star Step first record)
    (ok : record.acquire binding expectedEpoch newOwner = .ok result) : first.epoch < result.epoch := by
  have grown := history_epoch_le valid history
  obtain ⟨_, _, _, _, _, rfl⟩ := (acquire_ok_iff (history_valid valid history)).mp ok
  show first.epoch < record.epoch + 1
  omega

/-! ## F5: a fence that has stopped validating never validates again -/

/-- A history that ends at the epoch where it began either did nothing or left the record unowned. -/
theorem history_owner_of_same_epoch {record result : Ownership} (valid : record.Valid)
    (history : Star Step record result) (same : result.epoch = record.epoch) :
    result.owner = record.owner ∨ result.owner = none := by
  induction history with
  | refl => exact .inl rfl
  | tail earlier last _ =>
    have middleValid := history_valid valid earlier
    have lower := history_epoch_le valid earlier
    obtain ⟨_, _, ⟨raised, _⟩ | ⟨_, _, _, cleared⟩⟩ := last.kinds middleValid
    · omega
    · exact .inr cleared

/-- A fence validates exactly when it names the record's view, epoch and owner. -/
theorem validates_iff {record : Ownership} {fence : Fence} :
    record.validate (some fence) = .ok () ↔
      record.owner = some fence.owner ∧ fence.view = record.view ∧ fence.epoch = record.epoch := by
  rw [validate_ok_iff]
  constructor
  · rintro ⟨other, same, own⟩
    cases same
    exact fence_ok_iff.mp own
  · intro h
    exact ⟨fence, rfl, fence_ok_iff.mpr h⟩

/--
If a fence validates at two points of a history, it validates at every point
between: no acquisition and no release happened in that stretch.
-/
theorem validates_between {first middle last : Ownership} {fence : Fence} (valid : first.Valid)
    (earlier : Star Step first middle) (later : Star Step middle last)
    (atFirst : first.validate (some fence) = .ok ()) (atLast : last.validate (some fence) = .ok ()) :
    middle.validate (some fence) = .ok () := by
  rw [validates_iff] at atFirst atLast ⊢
  have middleValid := history_valid valid earlier
  have lower := history_epoch_le valid earlier
  have upper := history_epoch_le middleValid later
  have middleSame : middle.epoch = first.epoch := by omega
  have lastSame : last.epoch = middle.epoch := by omega
  have identity := history_identity valid earlier
  refine ⟨?_, atFirst.2.1.trans identity.1.symm, by omega⟩
  rcases history_owner_of_same_epoch valid earlier middleSame with kept | cleared
  · rw [kept]; exact atFirst.1
  · -- The record was released at the last epoch: it stays unowned, so the fence cannot validate later.
    rcases history_owner_of_same_epoch middleValid later lastSame with kept | alsoCleared
    · rw [kept, cleared] at atLast; cases atLast.1
    · rw [alsoCleared] at atLast; cases atLast.1

/-- The same fact, read forwards: a fence that has stopped validating never validates again. -/
theorem fence_never_validates_again {first middle last : Ownership} {fence : Fence}
    (valid : first.Valid) (earlier : Star Step first middle) (later : Star Step middle last)
    (atFirst : first.validate (some fence) = .ok ())
    (lost : middle.validate (some fence) ≠ .ok ()) : last.validate (some fence) ≠ .ok () :=
  fun atLast => lost (validates_between valid earlier later atFirst atLast)

/-- Any step ends the current fence: after an acquisition or a release it no longer validates. -/
theorem step_ends_fence {record result : Ownership} {fence : Fence} (valid : record.Valid)
    (step : Step record result) (held : record.validate (some fence) = .ok ()) :
    result.validate (some fence) ≠ .ok () := by
  intro still
  rw [validates_iff] at held still
  obtain ⟨_, _, ⟨raised, _⟩ | ⟨_, _, _, cleared⟩⟩ := step.kinds valid
  · omega
  · rw [cleared] at still; cases still.1

/-! ## F7: the last epoch -/

/-- A record released at the last epoch is final: no acquisition and no release succeeds. -/
theorem released_last_epoch_is_final {record result : Ownership} (valid : record.Valid)
    (last : record.epoch = maxLong) (unowned : record.owner = none) : ¬Step record result := by
  intro step
  obtain ⟨_, _, ⟨_, below⟩ | ⟨_, _, owned, _⟩⟩ := step.kinds valid
  · omega
  · exact owned unowned

/-- A release with the current owner's fence always succeeds, also at the last epoch. -/
theorem release_never_exhausted {record : Ownership} {fence : Fence} (valid : record.Valid)
    (held : record.validate (some fence) = .ok ()) :
    ∃ result, record.release (some fence) = .ok result ∧ result.owner = none :=
  ⟨_, (release_ok_iff valid).mpr ⟨validate_ok_iff.mp held, rfl⟩, rfl⟩

/-! ## F8: `reconstitute` accepts exactly the records that the factories and transitions reach -/

theorem reconstitute_some_iff {view : RawView} {binding : Option Digest} {epoch : Int}
    {owner : RawOption Uuid} {record : Ownership} :
    reconstitute view binding epoch owner = some record ↔
      view.clean = some record.view ∧ binding = some record.binding ∧ record.epoch = epoch ∧
        owner.clean = some record.owner ∧ record.Valid := by
  unfold reconstitute
  split
  · rename_i cleanView digest cleanOwner viewEq ownerEq
    simp only
    split
    · rename_i valid
      constructor
      · intro h
        cases h
        exact ⟨viewEq, rfl, rfl, ownerEq, valid⟩
      · rintro ⟨sameView, sameBinding, rfl, sameOwner, _⟩
        rw [viewEq] at sameView
        rw [ownerEq] at sameOwner
        cases sameView
        cases sameBinding
        cases sameOwner
        rfl
    · rename_i invalid
      constructor
      · intro h; cases h
      · rintro ⟨sameView, sameBinding, rfl, sameOwner, valid⟩
        rw [viewEq] at sameView
        rw [ownerEq] at sameOwner
        cases sameView
        cases sameBinding
        cases sameOwner
        exact absurd valid invalid
  · rename_i missing
    constructor
    · intro h; cases h
    · rintro ⟨sameView, sameBinding, _, sameOwner, _⟩
      exact absurd sameOwner (missing _ _ _ sameView sameBinding)

/-- Every valid record reads back as itself. -/
theorem reconstitute_of_valid {record : Ownership} (valid : record.Valid) :
    reconstitute (.canonical record.view) (some record.binding) record.epoch
      (RawOption.ofOption record.owner) = some record :=
  reconstitute_some_iff.mpr ⟨rfl, rfl, rfl, by simp, valid⟩

/-- A record that a factory builds and a history then changes. -/
def Reachable (record : Ownership) : Prop :=
  ∃ first, first.epoch ≤ maxLong ∧
    ((∃ view binding, create view binding first.epoch = some first) ∨
      (∃ view binding owner, firstClaim view binding first.epoch owner = .ok first)) ∧
    Star Step first record

/-- F8: the valid records are exactly the reachable ones. -/
theorem valid_iff_reachable (record : Ownership) : record.Valid ↔ Reachable record := by
  constructor
  · intro valid
    refine ⟨record, valid.2.1, ?_, .refl _⟩
    obtain ⟨view, binding, epoch, owner⟩ := record
    cases owner with
    | none =>
      refine .inl ⟨.canonical view, some binding, ?_⟩
      show create (.canonical view) (some binding) epoch = _
      unfold create
      simp only [RawView.clean]
      rw [if_pos valid.1]
    | some holder =>
      refine .inr ⟨.canonical view, some binding, some holder, ?_⟩
      rw [firstClaim_ok_iff]
      exact ⟨view, binding, holder, rfl, rfl, rfl, valid.2.2 (by simp), rfl⟩
  · rintro ⟨first, long, built, history⟩
    refine history_valid ?_ history
    rcases built with ⟨view, binding, created⟩ | ⟨view, binding, owner, claimed⟩
    · exact (create_valid long created).1
    · exact firstClaim_valid long claimed

end SpoonbillCore.ViewOwnership
