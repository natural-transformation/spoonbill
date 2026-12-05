/-
Shared vocabulary of the core models.

Every model in this library mirrors one Scala source of `modules/core`. A model
is a pure function over plain data, as the Scala decision is. Three choices
hold for all of them.

* **Missing values.** A JVM reference may be `null`. The models write such a
  reference as an `Option`: `none` is the missing reference. A value that a
  checked record holds is never missing, so the record's model has no `Option`
  there.
* **Numbers.** A Scala `Long` is an `Int` between `minLong` and `maxLong`. The
  models compute with the JVM's wrapping operations (`ladd`, `lmul`, `ldiv`),
  and the theorems show where the result equals the exact one.
* **Identity and time.** The core only compares ids and digests for equality
  and instants for order. So an id is a `Uuid`, a digest is a `Digest` (both
  compare by a number), and an instant is an `Int`.
-/

namespace SpoonbillCore

/-! ## JVM `Long` -/

/-- `Long.MaxValue`. -/
def maxLong : Int := 9223372036854775807

/-- `Long.MinValue`. -/
def minLong : Int := -9223372036854775808

/-- The integers that a JVM `Long` holds. -/
def IsLong (n : Int) : Prop := minLong ≤ n ∧ n ≤ maxLong

instance (n : Int) : Decidable (IsLong n) := by unfold IsLong; infer_instance

theorem maxLong_pos : 0 < maxLong := by decide

theorem minLong_neg : minLong < 0 := by decide

/-- What the JVM keeps of an exact result: its value modulo `2^64`, as a signed `Long`. -/
def wrapLong (n : Int) : Int := (n - minLong) % 18446744073709551616 + minLong

/-- `a + b` on two `Long`s. -/
def ladd (a b : Int) : Int := wrapLong (a + b)

/-- `a * b` on two `Long`s. -/
def lmul (a b : Int) : Int := wrapLong (a * b)

/-- `a / b` on two `Long`s: the JVM rounds toward zero. The divisor is never zero in a model. -/
def ldiv (a b : Int) : Int := wrapLong (Int.tdiv a b)

/-- Wrapping keeps an exact result that is a `Long`. -/
theorem wrapLong_of_isLong {n : Int} (h : IsLong n) : wrapLong n = n := by
  unfold IsLong minLong maxLong at h
  unfold wrapLong minLong
  omega

/-- Whatever the exact result, the JVM's result is a `Long`. -/
theorem wrapLong_isLong (n : Int) : IsLong (wrapLong n) := by
  unfold IsLong wrapLong minLong maxLong
  omega

/-- Adding one below `Long.MaxValue` never wraps. -/
theorem ladd_one {n : Int} (h : IsLong n) (below : n ≠ maxLong) : ladd n 1 = n + 1 := by
  apply wrapLong_of_isLong
  unfold IsLong at *
  have := minLong_neg
  omega

/-! ## Identity and time -/

/-- A `java.util.UUID`, up to equality. The core never reads the bits of an id. -/
structure Uuid where
  n : Nat
  deriving DecidableEq, Repr

/-- A `Sha256Digest`, up to equality. Its bytes have a model of their own (`Sha256Digest`). -/
structure Digest where
  n : Nat
  deriving DecidableEq, Repr

/--
A `java.time.Instant`, as its distance from the epoch in nanoseconds. The core
orders instants and, in one place, bounds a lifetime. `Time` is notation, not
a new type: arithmetic tactics see an `Int`.
-/
scoped notation "Time" => Int

/--
A `String`, up to equality and length. The length is the JVM's: a count of
UTF-16 code units. Two texts are the same string exactly when both numbers
agree. The rules that read the characters of a string have their own models
(`ViewKey`, `Syntax`).
-/
structure Text where
  n : Nat
  length : Nat
  deriving DecidableEq, Repr

/--
A JVM `String`, as its UTF-16 code units. The models of the rules that read
characters use it, so they cover any text that Scala code can hold, also one
with unpaired surrogates. A unit is a natural number; each rule names the
units it allows.
-/
abbrev Str := List Nat

/-! ## Scala options on the JVM -/

/--
A Scala `Option[A]` as the JVM hands it to a factory: the reference itself may
be `null`, and a `Some` may hold `null` (`some none`).
-/
inductive RawOption (α : Type) where
  | null
  | none
  | some (value : Option α)
  deriving DecidableEq, Repr

namespace RawOption

/-- The option when neither it nor its content is missing: what a checked record keeps. -/
def clean {α : Type} : RawOption α → Option (Option α)
  | .null => Option.none
  | .none => Option.some Option.none
  | .some Option.none => Option.none
  | .some (Option.some a) => Option.some (Option.some a)

/-- The raw form of an option without a missing value. -/
def ofOption {α : Type} : Option α → RawOption α
  | Option.none => .none
  | Option.some a => .some (Option.some a)

@[simp] theorem clean_ofOption {α : Type} (o : Option α) : (ofOption o).clean = Option.some o := by
  cases o <;> rfl

end RawOption

/-! ## Histories -/

/--
`Star r a b`: `b` is reached from `a` by zero or more steps of `r`. A step is
one successful transition, so a history of a record is a `Star` of its steps.
-/
inductive Star {α : Type} (r : α → α → Prop) : α → α → Prop where
  | refl (a : α) : Star r a a
  | tail {a b c : α} : Star r a b → r b c → Star r a c

namespace Star

variable {α : Type} {r : α → α → Prop}

theorem single {a b : α} (h : r a b) : Star r a b := .tail (.refl a) h

theorem trans {a b c : α} (first : Star r a b) (second : Star r b c) : Star r a c := by
  induction second with
  | refl => exact first
  | tail _ step ih => exact .tail ih step

/-- A property that every step keeps holds along a whole history. -/
theorem keeps {P : α → Prop} (step : ∀ a b, r a b → P a → P b) {a b : α}
    (history : Star r a b) (start : P a) : P b := by
  induction history with
  | refl => exact start
  | tail _ last ih => exact step _ _ last ih

/-- A measure that no step lowers never falls along a history. -/
theorem monotone {f : α → Int} (step : ∀ a b, r a b → f a ≤ f b) {a b : α}
    (history : Star r a b) : f a ≤ f b := by
  induction history with
  | refl => exact Int.le_refl _
  | tail _ last ih => exact Int.le_trans ih (step _ _ last)

/-- A value that no step changes is the same at both ends of a history. -/
theorem constant {β : Type} {f : α → β} (step : ∀ a b, r a b → f a = f b) {a b : α}
    (history : Star r a b) : f a = f b := by
  induction history with
  | refl => rfl
  | tail _ last ih => exact ih.trans (step _ _ last)

/-- A history is empty or has a first step. -/
theorem cases_head {a c : α} (history : Star r a c) : a = c ∨ ∃ b, r a b ∧ Star r b c := by
  induction history with
  | refl => exact .inl rfl
  | tail _ last ih =>
    rcases ih with rfl | ⟨b, first, rest⟩
    · exact .inr ⟨_, last, .refl _⟩
    · exact .inr ⟨b, first, .tail rest last⟩

end Star

end SpoonbillCore
