import SpoonbillCore.Sha256Digest
import SpoonbillCore.Tables.ViewKey

/-! # Table of `Sha256Digest` -/

namespace SpoonbillCore.Tables

open Sha256Digest

/-- Bytes as two hexadecimal digits each. -/
def hex (bytes : List Nat) : String :=
  String.join (bytes.map fun byte => String.mk [hexDigit (byte / 16 % 16), hexDigit (byte % 16)])

/-- The bytes `seed`, `seed + 1`, and so on: an array that both sides can build from two numbers. -/
def bytesFrom (seed size : Nat) : List Nat := (List.range size).map fun index => (seed + index) % 256

/-- A digest of the 32 bytes from `seed`, with the heap that holds its source array at reference 0. -/
def digestFrom (seed : Nat) : Option (Heap × Sha256Digest.Digest) :=
  Digest.make (Heap.empty.allocate (bytesFrom seed 32)).1 (some 0)

def sha256Digest : Array String := Id.run do
  let mut out := #[]
  out := out.push (row ["fromBytes", "null",
    match fromBytes Heap.empty none with
    | .ok built => "ok:" ++ hex (built.1.contents built.2.internal)
    | .error _ => "err:InvalidLength"])
  for size in ([0, 1, 31, 32, 33, 64] : List Nat) do
    let source := Heap.empty.allocate (bytesFrom 1 size)
    out := out.push (row ["fromBytes", toString size,
      match fromBytes source.1 (some source.2) with
      | .ok built => "ok:" ++ hex (built.1.contents built.2.internal)
      | .error _ => "err:InvalidLength"])
  -- The constructor, as Java code can call it: it refuses what `fromBytes` refuses.
  out := out.push (row ["construct", "null",
    match Digest.make Heap.empty none with
    | some built => "ok:" ++ hex (built.1.contents built.2.internal)
    | none => "throws"])
  for size in ([0, 1, 31, 32, 33, 64] : List Nat) do
    let source := Heap.empty.allocate (bytesFrom 1 size)
    out := out.push (row ["construct", toString size,
      match Digest.make source.1 (some source.2) with
      | some built => "ok:" ++ hex (built.1.contents built.2.internal)
      | none => "throws"])
  -- `ofUtf8` refuses a missing text. For a present one it keeps the 32 bytes that `MessageDigest`
  -- returns. The model does not compute SHA-256, so it is given 32 bytes, and a row shows how many
  -- bytes the digest holds; `Sha256DigestSpec` checks known digests.
  for text in ([none, some ⟨0, 0⟩, some ⟨1, 7⟩, some ⟨2, 300⟩] : List (Option Text)) do
    out := out.push (row ["ofUtf8", nullable (fun (value : Text) => s!"s{value.n}x{value.length}") text,
      match ofUtf8 Heap.empty text (bytesFrom 1 32) with
      | some built => "ok:" ++ toString (built.1.contents built.2.internal).length
      | none => "throws"])
  for index in ([0, 15, 31] : List Nat) do
    for value in ([0, 7, 255] : List Nat) do
      match digestFrom 1 with
      | none => pure ()
      | some (heap, built) =>
        -- The caller writes into the array it built the digest from.
        let written := heap.write 0 index value
        out := out.push (row ["writeSource", toString index, toString value,
          s!"{hex (written.contents built.internal)}/{hex (written.contents 0)}"])
        -- The same for a digest that Java code built with the constructor: the copy is the
        -- constructor's own, not the factory's.
        out := out.push (row ["constructWriteSource", toString index, toString value,
          s!"{hex (written.contents built.internal)}/{hex (written.contents 0)}"])
        -- The caller writes into the array that `bytes` returned, then asks again.
        let copy := built.bytes heap
        let changed := copy.1.write copy.2 index value
        let again := built.bytes changed
        out := out.push (row ["writeCopy", toString index, toString value,
          s!"{hex (again.1.contents again.2)}/{hex (again.1.contents copy.2)}"])
  for first in ([1, 2, 200] : List Nat) do
    out := out.push (row ["toString", toString first,
      match digestFrom first with
      | some built => built.2.render
      | none => "none"])
    for second in ([1, 2, 200] : List Nat) do
      -- Two digests on one heap: the second source array is reference 2.
      match digestFrom first with
      | none => pure ()
      | some (heap, one) =>
        let source := heap.allocate (bytesFrom second 32)
        match Digest.make source.1 (some source.2) with
        | none => pure ()
        | some (both, two) =>
          out := out.push (row ["equals", toString first, toString second, bool (Digest.equals both one two)])
  -- A digest equals nothing that is no digest: a missing reference, its own text, its own bytes.
  for other in ["null", "text", "bytes"] do
    match digestFrom 1 with
    | none => pure ()
    | some (heap, one) => out := out.push (row ["equalsOther", other, bool (one.equalsAny heap .other)])
  -- Two digests that differ in one byte only, at each of the 32 places: the last byte counts
  -- like the first.
  for place in List.range 32 do
    match digestFrom 1 with
    | none => pure ()
    | some (heap, one) =>
      let source := heap.allocate ((bytesFrom 1 32).set place (place + 2))
      match Digest.make source.1 (some source.2) with
      | none => pure ()
      | some (both, two) =>
        out := out.push (row ["differsAt", toString place, bool (Digest.equals both one two)])
  return out

end SpoonbillCore.Tables
