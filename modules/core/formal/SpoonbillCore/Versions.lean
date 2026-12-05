import SpoonbillCore.Prelude

/-!
# Counters

Model of `Versions` in `Identifiers.scala`: `SlotGeneration`,
`SecurityGeneration`, `ViewOwnershipEpoch` and `ViewRevision` share the two
private functions `nonNegative` (their `fromLong`) and `increment` (their
`next`), so one model serves all four.
-/

namespace SpoonbillCore.Versions

/-- `VersionError` -/
inductive VersionError where
  | negative
  | exhausted
  deriving DecidableEq, Repr

/-- The values a counter may hold: a `Long` that is not negative. -/
def IsCounter (value : Int) : Prop := 0 ≤ value ∧ value ≤ maxLong

instance (value : Int) : Decidable (IsCounter value) := by unfold IsCounter; infer_instance

/-- `initial` of every counter. -/
def initial : Int := 0

/-- `fromLong` of every counter (`Versions.nonNegative`). -/
def fromLong (value : Int) : Except VersionError Int :=
  if value < 0 then .error .negative else .ok value

/-- `next` of every counter (`Versions.increment`). The sum is the JVM's wrapping one. -/
def next (value : Int) : Except VersionError Int :=
  if value = maxLong then .error .exhausted else .ok (ladd value 1)

/-! ## A1: a counter is never negative -/

/-- The first value of a counter is 0. -/
theorem initial_eq : initial = 0 := rfl

theorem initial_isCounter : IsCounter initial := by
  have := maxLong_pos
  unfold IsCounter initial
  omega

/-- `fromLong` accepts exactly the longs that are not negative, and returns them unchanged. -/
theorem fromLong_ok_iff (value result : Int) : fromLong value = .ok result ↔ 0 ≤ value ∧ result = value := by
  unfold fromLong
  split
  · constructor
    · intro h; cases h
    · intro h; omega
  · constructor
    · intro h; cases h; exact ⟨by omega, rfl⟩
    · intro h; rw [h.2]

theorem fromLong_error_iff (value : Int) (error : VersionError) :
    fromLong value = .error error ↔ value < 0 ∧ error = .negative := by
  unfold fromLong
  split
  · constructor
    · intro h; cases h; exact ⟨by assumption, rfl⟩
    · intro h; rw [h.2]
  · constructor
    · intro h; cases h
    · intro h; omega

/-- Whatever `fromLong` accepts of a `Long` is a counter. -/
theorem fromLong_isCounter {value result : Int} (long : IsLong value) (ok : fromLong value = .ok result) :
    IsCounter result := by
  obtain ⟨nonNegative, rfl⟩ := (fromLong_ok_iff value result).mp ok
  exact ⟨nonNegative, long.2⟩

/-! ## A2: a counter never wraps -/

/-- `next` is refused at `Long.MaxValue` and nowhere else. -/
theorem next_error_iff (value : Int) (error : VersionError) :
    next value = .error error ↔ value = maxLong ∧ error = .exhausted := by
  unfold next
  split
  · constructor
    · intro h; cases h; exact ⟨by assumption, rfl⟩
    · intro h; rw [h.2]
  · constructor
    · intro h; cases h
    · intro h; exact absurd h.1 (by assumption)

/-- A successful `next` is the exact successor: the JVM sum did not wrap. -/
theorem next_ok {value result : Int} (long : IsLong value) (ok : next value = .ok result) :
    result = value + 1 ∧ value < maxLong := by
  unfold next at ok
  split at ok
  · simp at ok
  · rename_i below
    simp at ok
    rw [ladd_one long below] at ok
    exact ⟨ok.symm, by have := long.2; omega⟩

/-- The successor of a counter is a counter. -/
theorem next_isCounter {value result : Int} (counter : IsCounter value) (ok : next value = .ok result) :
    IsCounter result := by
  have long : IsLong value := ⟨by have := minLong_neg; have := counter.1; omega, counter.2⟩
  obtain ⟨rfl, below⟩ := next_ok long ok
  exact ⟨by have := counter.1; omega, by omega⟩

/-! ## A3: a counter never repeats -/

/-- `next` moves strictly up, so no value comes back. -/
theorem next_increases {value result : Int} (long : IsLong value) (ok : next value = .ok result) :
    value < result := by
  have := (next_ok long ok).1
  omega

/-- Two counters with the same successor are the same counter. -/
theorem next_injective {a b result : Int} (longA : IsLong a) (longB : IsLong b)
    (okA : next a = .ok result) (okB : next b = .ok result) : a = b := by
  have := (next_ok longA okA).1
  have := (next_ok longB okB).1
  omega

end SpoonbillCore.Versions
