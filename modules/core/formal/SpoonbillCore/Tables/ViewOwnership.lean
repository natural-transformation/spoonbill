import SpoonbillCore.ViewOwnership
import SpoonbillCore.Tables.Codec

/-! # Table of `ViewOwnership` and `ViewFence` -/

namespace SpoonbillCore.Tables

open ViewOwnership

def ownershipError : OwnershipError → String
  | .staleEpoch => "StaleEpoch"
  | .wrongView => "WrongView"
  | .wrongOwner => "WrongOwner"
  | .wrongBinding => "WrongBinding"
  | .missingOwner => "MissingOwner"
  | .unowned => "Unowned"
  | .epochExhausted => "EpochExhausted"

def view (value : View) : String := s!"v{value.n}"

/-- A view key as the JVM passes it: `null`, `bad` for a text that is no key, or the key. -/
def rawView : RawView → String
  | .missing => "null"
  | .malformed => "bad"
  | .canonical value => view value

def fence (value : Fence) : String := s!"{view value.view}/{uuid value.owner}/{long value.epoch}"

def ownership (value : Ownership) : String :=
  s!"{view value.view}/{digest value.binding}/{long value.epoch}/{option uuid value.owner}"

def viewOwnership : Array String := Id.run do
  let mut out := #[]
  let rawViews : List RawView := [.missing, .malformed, .canonical ⟨1⟩, .canonical ⟨2⟩]
  let bindings : List (Option Digest) := [none, some ⟨1⟩, some ⟨2⟩]
  let epochs : List Int := [minLong, -1, 0, 1, 2, maxLong - 1, maxLong]
  let owners : List (Option Uuid) := [none, some ⟨1⟩, some ⟨2⟩, some ⟨3⟩]
  let rawOwners : List (RawOption Uuid) := [.null, .none, .some none, .some (some ⟨1⟩)]
  -- Every valid record of one view and one binding.
  let records : List Ownership :=
    (([0, 1, 2, maxLong - 1, maxLong] : List Int).flatMap fun epoch =>
      ([none, some ⟨1⟩, some ⟨2⟩] : List (Option Uuid)).map fun owner =>
        ({ view := ⟨1⟩, binding := ⟨1⟩, epoch, owner } : Ownership)).filter fun record => decide record.Valid
  -- Fences of both views, three owners and every epoch a fence can have.
  let fences : List (Option Fence) :=
    none :: (([⟨1⟩, ⟨2⟩] : List View).flatMap fun fenceView =>
      ([⟨1⟩, ⟨2⟩, ⟨3⟩] : List Uuid).flatMap fun owner =>
        ([1, 2, 3, maxLong - 1, maxLong] : List Int).map fun epoch =>
          some ({ view := fenceView, owner, epoch } : Fence))
  for value in rawViews do
    for owner in owners.take 2 do
      for epoch in epochs do
        out := out.push (row ["newFence", rawView value, nullable uuid owner, long epoch,
          orThrows fence (Fence.make value owner epoch)])
    for binding in bindings.take 2 do
      for floor in epochs do
        out := out.push (row ["create", rawView value, nullable digest binding, long floor,
          orThrows ownership (create value binding floor)])
        for owner in owners.take 2 do
          out := out.push (row ["firstClaim", rawView value, nullable digest binding, long floor,
            nullable uuid owner, except ownershipError ownership (firstClaim value binding floor owner)])
        for owner in rawOwners do
          out := out.push (row ["reconstitute", rawView value, nullable digest binding, long floor,
            rawOption uuid owner, found ownership (reconstitute value binding floor owner)])
          -- The constructor, as the case-class mirror calls it: it refuses what `reconstitute` refuses.
          out := out.push (row ["construct", rawView value, nullable digest binding, long floor,
            rawOption uuid owner, orThrows ownership (reconstitute value binding floor owner)])
  for record in records do
    out := out.push (row ["fence", ownership record, except ownershipError fence record.fence])
    for binding in bindings do
      for expected in epochs do
        for owner in owners do
          out := out.push (row ["acquire", ownership record, nullable digest binding, long expected,
            nullable uuid owner, except ownershipError ownership (record.acquire binding expected owner)])
    for presented in fences do
      out := out.push (row ["validate", ownership record, nullable fence presented,
        except ownershipError (fun _ => "valid") (record.validate presented)])
      out := out.push (row ["release", ownership record, nullable fence presented,
        except ownershipError ownership (record.release presented)])
  return out

end SpoonbillCore.Tables
