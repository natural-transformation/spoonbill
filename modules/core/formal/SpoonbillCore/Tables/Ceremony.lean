import SpoonbillCore.BrowserCeremony
import SpoonbillCore.Tables.BrowserSlot

/-! # Table of `BrowserCeremonyRecord` -/

namespace SpoonbillCore.Tables

open BrowserCeremony
open BrowserSlot (CeremonyId)

def ceremonyError : CeremonyError → String
  | .denied => "Denied"
  | .expired => "Expired"
  | .used => "Used"

def phase : Phase → String
  | .begun => "Begun"
  | .challenged => "Challenged"
  | .admitted => "Admitted"
  | .committed => "Committed"
  | .notCommitted => "NotCommitted"

/-- A text: `s`, its number, `x`, its length. -/
def text (value : Text) : String := s!"s{value.n}x{value.length}"

def challenge (value : Challenge) : String :=
  s!"ch:{text value.subject}:{long value.credentialVersion}:{long value.policyVersion}:{text value.reference}"

def ceremonyRecord (value : Record) : String :=
  "|".intercalate [ceremonyId value.id, uuid value.completionId, digest value.bindingKey,
    long value.generation, text value.purpose, time value.expiresAt, option challenge value.challenge,
    phase value.phase]

def firstChallenge : Challenge :=
  { subject := ⟨1, 7⟩, credentialVersion := 11, policyVersion := 2, reference := ⟨2, 5⟩ }

def allPhases : List Phase := [.begun, .challenged, .admitted, .committed, .notCommitted]

/-- Every valid record over the phases, with and without a challenge. -/
def ceremonyRecords : List Record :=
  (allPhases.flatMap fun recordPhase =>
    ([none, some firstChallenge] : List (Option Challenge)).map fun bound =>
      ({ id := ⟨⟨1⟩⟩, completionId := ⟨2⟩, bindingKey := ⟨1⟩, generation := 3, purpose := ⟨1, 5⟩,
          expiresAt := 10, challenge := bound, phase := recordPhase } : Record)).filter fun record =>
    decide record.Valid

/-- Each challenge that differs from `firstChallenge` in exactly one value. -/
def otherChallenges : List Challenge :=
  [{ firstChallenge with subject := ⟨3, 7⟩ }, { firstChallenge with credentialVersion := 12 },
    { firstChallenge with policyVersion := 3 }, { firstChallenge with reference := ⟨4, 5⟩ }]

/--
Each way a record differs from itself in one value alone. The second values
are the ones that the rows of `validate` present, so a changed record is also
accepted once. A change of the challenge leaves a record without one as it is.
-/
def ceremonyChanges : List (Record → Record) :=
  [fun record => { record with id := ⟨⟨51⟩⟩ }, fun record => { record with completionId := ⟨52⟩ },
    fun record => { record with bindingKey := ⟨2⟩ }, fun record => { record with generation := 4 },
    fun record => { record with purpose := ⟨2, 5⟩ }, fun record => { record with expiresAt := 11 }] ++
    otherChallenges.map fun changed record => { record with challenge := record.challenge.map fun _ => changed }

/--
The records of the tables: every valid record, and beside each one every
record that differs from it in one value alone. So no row holds a value that
every other row holds too.
-/
def ceremonyRecordsAndNear : List Record :=
  ceremonyRecords.flatMap fun record =>
    record :: (ceremonyChanges.map (· record)).filter fun changed =>
      decide changed.Valid ∧ ceremonyRecord changed ≠ ceremonyRecord record

def browserCeremony : Array String := Id.run do
  let mut out := #[]
  let ids : List (Option CeremonyId) := [some ⟨⟨1⟩⟩, none]
  let completions : List (Option Uuid) := [some ⟨2⟩, none]
  let bindings : List (Option Digest) := [some ⟨1⟩, none]
  let generations : List Int := [3, minLong, -1, 0, 1, maxLong]
  -- A purpose has 1 to 96 characters.
  let purposes : List (Option Text) := [some ⟨1, 5⟩, none, some ⟨0, 0⟩, some ⟨1, 1⟩, some ⟨1, 96⟩, some ⟨1, 97⟩]
  let deadlines : List (Option Int) := [some 10, none]
  let challenges : List (RawOption Challenge) := [.none, .null, .some none, .some (some firstChallenge)]
  for id in ids do
    for completion in completions do
      for binding in bindings do
        for generation in generations do
          for purpose in purposes do
            for expiresAt in deadlines do
              out := out.push (row ["begin", nullableCeremonyId id, nullable uuid completion,
                nullable digest binding, long generation, nullable text purpose, nullable time expiresAt,
                orThrows ceremonyRecord (begin id completion binding generation purpose expiresAt)])
              for bound in challenges do
                for recordPhase in none :: allPhases.map some do
                  out := out.push (row ["reconstitute", nullableCeremonyId id, nullable uuid completion,
                    nullable digest binding, long generation, nullable text purpose,
                    nullable time expiresAt, rawOption challenge bound, nullable phase recordPhase,
                    found ceremonyRecord
                      (reconstitute id completion binding generation purpose expiresAt bound recordPhase)])
                  -- The constructor, as the case-class mirror calls it: it refuses what
                  -- `reconstitute` refuses, also where `begin` never asks it.
                  out := out.push (row ["construct", nullableCeremonyId id, nullable uuid completion,
                    nullable digest binding, long generation, nullable text purpose,
                    nullable time expiresAt, rawOption challenge bound, nullable phase recordPhase,
                    orThrows ceremonyRecord
                      (reconstitute id completion binding generation purpose expiresAt bound recordPhase)])
  -- One value alone. Each argument that the rows above give one present value takes a second
  -- one here, beside the first values of the others: a factory that kept the first value
  -- would return the first record. A stored record is challenged, so it holds a challenge.
  let firstId : Option CeremonyId := some ⟨⟨1⟩⟩
  let firstPurpose : Option Text := some ⟨1, 5⟩
  let storedRows (id : Option CeremonyId) (completion : Option Uuid) (binding : Option Digest)
      (expiresAt : Option Int) (bound : Challenge) : Array String :=
    let cells : List String :=
      [nullableCeremonyId id, nullable uuid completion, nullable digest binding, long 3,
        nullable text firstPurpose, nullable time expiresAt, rawOption challenge (.some (some bound)),
        nullable phase (some .challenged)]
    let made :=
      reconstitute id completion binding 3 firstPurpose expiresAt (.some (some bound)) (some .challenged)
    #[row (["reconstitute"] ++ cells ++ [found ceremonyRecord made]),
      row (["construct"] ++ cells ++ [orThrows ceremonyRecord made])]
  for (completion, binding, expiresAt) in ([(some ⟨52⟩, some ⟨1⟩, some 10), (some ⟨2⟩, some ⟨2⟩, some 10),
      (some ⟨2⟩, some ⟨1⟩, some 11)] : List (Option Uuid × Option Digest × Option Int)) do
    out := out.push (row ["begin", nullableCeremonyId firstId, nullable uuid completion, nullable digest binding,
      long 3, nullable text firstPurpose, nullable time expiresAt,
      orThrows ceremonyRecord (begin firstId completion binding 3 firstPurpose expiresAt)])
    out := out ++ storedRows firstId completion binding expiresAt firstChallenge
  for bound in otherChallenges do
    out := out ++ storedRows firstId (some ⟨2⟩) (some ⟨1⟩) (some 10) bound
  -- A second present id. A present id always has its id, so the id takes its second value here.
  let otherId : Option CeremonyId := some ⟨⟨7⟩⟩
  out := out.push (row ["begin", nullableCeremonyId otherId, nullable uuid (some ⟨2⟩), nullable digest (some ⟨1⟩),
    long 3, nullable text firstPurpose, nullable time (some 10),
    orThrows ceremonyRecord (begin otherId (some ⟨2⟩) (some ⟨1⟩) 3 firstPurpose (some 10))])
  out := out ++ storedRows otherId (some ⟨2⟩) (some ⟨1⟩) (some 10) firstChallenge
  for record in ceremonyRecordsAndNear do
    out := out.push (row ["admit", ceremonyRecord record, except ceremonyError ceremonyRecord record.admit])
    out := out.push (row ["committed", ceremonyRecord record,
      except ceremonyError ceremonyRecord record.committed])
    out := out.push (row ["reconciled", ceremonyRecord record, ceremonyRecord record.reconciled])
    for bound in ([none, some firstChallenge] : List (Option Challenge)) ++ otherChallenges.map some do
      out := out.push (row ["bind", ceremonyRecord record, nullable challenge bound,
        except ceremonyError ceremonyRecord (record.bind bound)])
    for binding in ([some ⟨1⟩, none, some ⟨2⟩] : List (Option Digest)) do
      for generation in ([3, 2, 4] : List Int) do
        for purpose in ([some ⟨1, 5⟩, none, some ⟨2, 5⟩] : List (Option Text)) do
          for now in ([some 9, some 10, some 11, none] : List (Option Int)) do
            out := out.push (row ["validate", ceremonyRecord record, nullable digest binding,
              long generation, nullable text purpose, nullable time now,
              except ceremonyError (fun _ => "valid") (record.validate binding generation purpose now)])
  return out

end SpoonbillCore.Tables
