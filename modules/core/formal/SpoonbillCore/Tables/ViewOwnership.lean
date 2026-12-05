import SpoonbillCore.ViewOwnership
import SpoonbillCore.Tables.ViewKey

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

/--
A view key as the JVM passes it, with its text: `null`, `bad` and a text that
is no key, or the key. The model of the ownership knows one value that is no
key, and the table gives it each text of `malformedKeys` in turn.
-/
def rawViews : List (RawView × String) :=
  [(.missing, "null")] ++ malformedKeys.map (fun text => (.malformed, "bad" ++ str text)) ++
    [(.canonical ⟨1⟩, view ⟨1⟩), (.canonical ⟨2⟩, view ⟨2⟩)]

def fence (value : Fence) : String := s!"{view value.view}/{uuid value.owner}/{long value.epoch}"

def ownership (value : Ownership) : String :=
  s!"{view value.view}/{digest value.binding}/{long value.epoch}/{option uuid value.owner}"

def viewOwnership : Array String := Id.run do
  let mut out := #[]
  let bindings : List (Option Digest) := [none, some ⟨1⟩, some ⟨2⟩]
  let epochs : List Int := [minLong, -1, 0, 1, 2, maxLong - 1, maxLong]
  let owners : List (Option Uuid) := [none, some ⟨1⟩, some ⟨2⟩, some ⟨3⟩]
  let rawOwners : List (RawOption Uuid) := [.null, .none, .some none, .some (some ⟨1⟩), .some (some ⟨2⟩)]
  -- Every valid record of one view and one binding, and some of another view, of another
  -- binding, and of both: a decision that read the binding or the view of the first would
  -- answer wrongly there, and each of the two differs alone from a record of the first.
  let records : List Ownership :=
    ((([0, 1, 2, maxLong - 1, maxLong] : List Int).flatMap fun epoch =>
      ([none, some ⟨1⟩, some ⟨2⟩] : List (Option Uuid)).map fun owner =>
        ({ view := ⟨1⟩, binding := ⟨1⟩, epoch, owner } : Ownership)) ++
      (([0, 2, maxLong] : List Int).flatMap fun epoch =>
        ([none, some ⟨2⟩] : List (Option Uuid)).flatMap fun owner =>
          ([(⟨2⟩, ⟨2⟩), (⟨2⟩, ⟨1⟩), (⟨1⟩, ⟨2⟩)] : List (View × Digest)).map fun (recordView, binding) =>
            ({ view := recordView, binding, epoch, owner } : Ownership))).filter fun record =>
      decide record.Valid
  -- Fences of both views, three owners and every epoch a fence can have.
  let fences : List (Option Fence) :=
    none :: (([⟨1⟩, ⟨2⟩] : List View).flatMap fun fenceView =>
      ([⟨1⟩, ⟨2⟩, ⟨3⟩] : List Uuid).flatMap fun owner =>
        ([1, 2, 3, maxLong - 1, maxLong] : List Int).map fun epoch =>
          some ({ view := fenceView, owner, epoch } : Fence))
  -- The factories, each with two bindings and two owners: a record must hold the ones it was given.
  for (value, shown) in rawViews do
    for owner in owners.take 3 do
      for epoch in epochs do
        out := out.push (row ["newFence", shown, nullable uuid owner, long epoch,
          orThrows fence (Fence.make value owner epoch)])
    for binding in bindings do
      for floor in epochs do
        out := out.push (row ["create", shown, nullable digest binding, long floor,
          orThrows ownership (create value binding floor)])
        for owner in owners.take 3 do
          out := out.push (row ["firstClaim", shown, nullable digest binding, long floor,
            nullable uuid owner, except ownershipError ownership (firstClaim value binding floor owner)])
        for owner in rawOwners do
          out := out.push (row ["reconstitute", shown, nullable digest binding, long floor,
            rawOption uuid owner, found ownership (reconstitute value binding floor owner)])
          -- The constructor, as the case-class mirror calls it: it refuses what `reconstitute` refuses.
          out := out.push (row ["construct", shown, nullable digest binding, long floor,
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
