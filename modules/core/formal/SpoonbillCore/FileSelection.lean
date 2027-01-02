/-!
# A path is not a size

Model of FileSelection.accepts and FileIO.Download. Metadata equality is
an observation, not an oracle for the identity or contents of an open file.
Only the bytes actually retained by the application determine an exact size.
-/

namespace SpoonbillCore.FileSelection

inductive Key where
  | same | unknown | different
  deriving DecidableEq

/-- Only observations are compared. A bounded sample at the old end of
the file can detect a rewrite but cannot certify the entire prefix.
The path is observed again before measuring the opened handle. -/
def accepts (key : Key) (sameTime : Bool) (chosen current opened : Option Nat)
    (boundary : Bool) : Bool :=
  match chosen, current, opened with
  | none, none, none => decide (key = .same ∨ (key = .unknown ∧ sameTime = true))
  | some old, some now, some seen =>
    decide (key ≠ .different ∧ boundary = true ∧ old ≤ now ∧ now ≤ seen ∧
      ((old = seen ∧ sameTime = true) ∨ (key = .same ∧ old < seen)))
  | _, _, _ => false

theorem accepts_iff (key : Key) (time boundary : Bool) (old now seen : Nat) :
    accepts key time (some old) (some now) (some seen) boundary = true ↔
      (key ≠ .different ∧ boundary = true ∧ old = now ∧ now = seen ∧ time = true) ∨
      (key = .same ∧ boundary = true ∧ old ≤ now ∧ now ≤ seen ∧ old < seen) := by
  cases key <;> cases time <;> cases boundary <;> simp [accepts] <;> omega

theorem replacement (time boundary : Bool) (old now seen : Option Nat) :
    accepts .different time old now seen boundary = false := by
  cases old <;> cases now <;> cases seen <;> simp [accepts]

theorem growing (key : Key) (time boundary : Bool) (old now seen : Nat)
    (later : old < seen) :
    accepts key time (some old) (some now) (some seen) boundary = true ↔
      key = .same ∧ boundary = true ∧ old ≤ now ∧ now ≤ seen := by
  rw [accepts_iff]
  have h : ¬(old = now ∧ now = seen ∧ time = true) := by omega
  simp [h, later]

theorem device (key : Key) (time boundary : Bool) :
    accepts key time none none none boundary = true ↔
      key = .same ∨ (key = .unknown ∧ time = true) := by
  simp [accepts]

inductive Download where
  | live
  | snapshot (bytes : List UInt8)

/-- The only input to the successful branch is the data read from one
handle. Even a file that grows during capture must fit the byte budget. -/
def capture (limit : Nat) (bytes : List UInt8) : Option Download :=
  if bytes.length ≤ limit then some (.snapshot bytes) else none

def length : Download → Option Nat
  | .live => none
  | .snapshot bytes => some bytes.length

theorem capture_iff (limit : Nat) (bytes : List UInt8) (chosen : Download) :
    capture limit bytes = some chosen ↔ bytes.length ≤ limit ∧ chosen = .snapshot bytes := by
  unfold capture
  split
  · simp_all [eq_comm]
  · rename_i h
    simp [h]

/-- Every representation accepted for fixed framing has exactly the bytes
from which its length was obtained. No path or prior stat can supply it. -/
theorem exact_iff (d : Download) (n : Nat) :
    length d = some n ↔ ∃ bytes, d = .snapshot bytes ∧ bytes.length = n := by
  cases d <;> simp [length]

def body (live : List UInt8) : Download → List UInt8
  | .live => live
  | .snapshot bytes => bytes

/-- A rename, a rewrite, or loss of the original path after capture cannot
change a byte of a sized reply. -/
theorem exact_is_stable (d : Download) (n : Nat) (fixed : length d = some n)
    (earlier later : List UInt8) :
    body earlier d = body later d ∧ (body later d).length = n := by
  obtain ⟨bytes, rfl, size⟩ := (exact_iff d n).mp fixed
  exact ⟨rfl, size⟩

end SpoonbillCore.FileSelection
