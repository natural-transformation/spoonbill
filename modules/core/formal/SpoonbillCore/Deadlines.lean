import SpoonbillCore.Prelude

/-!
# Deadlines

Model of `Deadlines.scala`: how every core decision compares the time of the
decision with a deadline.
-/

namespace SpoonbillCore.Deadlines

/-- `Deadlines.before`. A missing time or deadline is `none`. -/
def before (now deadline : Option Time) : Bool :=
  match now, deadline with
  | some time, some limit => decide (time < limit)
  | _, _ => false

/-- The decision is exactly: both are present and the time is strictly earlier. -/
theorem before_iff (now deadline : Option Time) :
    before now deadline = true ↔ ∃ time limit, now = some time ∧ deadline = some limit ∧ time < limit := by
  unfold before
  cases now <;> cases deadline <;> simp

/-! ## B1: a missing time or deadline fails closed -/

@[simp] theorem before_missing_time (deadline : Option Time) : before none deadline = false := by
  unfold before
  cases deadline <;> rfl

@[simp] theorem before_missing_deadline (now : Option Time) : before now none = false := by
  unfold before
  cases now <;> rfl

@[simp] theorem before_some (time limit : Time) : before (some time) (some limit) = decide (time < limit) := rfl

/-! ## B2: the deadline itself is too late, and expiry is permanent -/

/-- At the deadline the time is no longer before it. -/
theorem not_before_itself (time : Option Time) : before time time = false := by
  cases time <;> simp

/-- An earlier decision time is before the deadline too. -/
theorem before_of_earlier {time earlier : Time} {deadline : Option Time}
    (live : before (some time) deadline = true) (order : earlier ≤ time) :
    before (some earlier) deadline = true := by
  cases deadline with
  | none => simp at live
  | some limit =>
    simp at live ⊢
    omega

/-- Once a time is not before the deadline, no later time is. -/
theorem expired_stays_expired {time later : Time} {deadline : Option Time}
    (expired : before (some time) deadline = false) (order : time ≤ later) :
    before (some later) deadline = false := by
  cases deadline with
  | none => simp
  | some limit =>
    simp at expired ⊢
    omega

/-- A time before an earlier deadline is before every later one. -/
theorem before_of_later_deadline {now : Option Time} {limit later : Time}
    (live : before now (some limit) = true) (order : limit ≤ later) :
    before now (some later) = true := by
  cases now with
  | none => simp at live
  | some time =>
    simp at live ⊢
    omega

end SpoonbillCore.Deadlines
