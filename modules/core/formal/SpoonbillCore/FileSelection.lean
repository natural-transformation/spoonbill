/-!
# A path is not a size

Model of FileSelection.accepts and FileIO.Download. Metadata equality is
an observation, not an oracle for the identity or contents of an open file.
Only the bytes actually retained by the application determine an exact size.
-/

namespace SpoonbillCore.FileSelection

/-- A changed attribute or changed size of an opened regular file refuses
the handoff. A device need not have a meaningful channel size. -/
def accepts (unchanged : Bool) (chosen opened : Option Nat) : Bool :=
  unchanged && decide (chosen = opened)

theorem accepts_iff (unchanged : Bool) (chosen opened : Option Nat) :
    accepts unchanged chosen opened = true ↔ unchanged = true ∧ chosen = opened := by
  simp [accepts]

theorem changed_size (unchanged : Bool) (before after : Nat) (changed : before ≠ after) :
    accepts unchanged (some before) (some after) = false := by
  simp [accepts, changed]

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
