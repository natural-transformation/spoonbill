import SpoonbillCore.Prelude
import SpoonbillCore.Deadlines
import SpoonbillCore.BrowserSlot

/-!
# Browser ceremony

Model of `BrowserCeremonyRecord` in `BrowserModels.scala`: one login or
replacement ceremony, from its beginning to a committed or not-committed end.
-/

namespace SpoonbillCore.BrowserCeremony

open Deadlines
open BrowserSlot (CeremonyId RawCeremonyId usable)

/-- `BrowserChallenge`. Its own constructor checks it, so a present challenge is complete. -/
structure Challenge where
  subject : Text
  credentialVersion : Int
  policyVersion : Int
  reference : Text
  deriving DecidableEq, Repr

/-- `BrowserCeremonyPhase` -/
inductive Phase where
  | begun
  | challenged
  | admitted
  | committed
  | notCommitted
  deriving DecidableEq, Repr

/-- `BrowserCeremonyError` -/
inductive CeremonyError where
  | denied
  | expired
  | used
  deriving DecidableEq, Repr

/-- `BrowserCeremonyRecord`. A checked record: no value in it is missing. -/
structure Record where
  id : CeremonyId
  completionId : Uuid
  bindingKey : Digest
  generation : Int
  purpose : Text
  expiresAt : Time
  challenge : Option Challenge
  phase : Phase
  deriving DecidableEq, Repr

namespace Record

/-- `BrowserCeremonyRecord.valid`, for a record without missing values. -/
def Valid (record : Record) : Prop :=
  0 ≤ record.generation ∧ record.generation ≤ maxLong ∧
    0 < record.purpose.length ∧ record.purpose.length ≤ 96 ∧
    (record.phase = .begun → record.challenge = none) ∧
    (record.phase = .challenged → record.challenge ≠ none)

instance (record : Record) : Decidable record.Valid := by unfold Valid; infer_instance

/-- `validate`. A missing binding, purpose or time is `none`. -/
def validate (record : Record) (binding : Option Digest) (currentGeneration : Int)
    (expectedPurpose : Option Text) (now : Option Time) : Except CeremonyError Unit :=
  if binding ≠ some record.bindingKey ∨ currentGeneration ≠ record.generation ∨
      expectedPurpose ≠ some record.purpose then .error .denied
  else if before now (some record.expiresAt) = false then .error .expired
  else .ok ()

/-- `bind`. A missing challenge is `none`. -/
def bind (record : Record) (value : Option Challenge) : Except CeremonyError Record :=
  match value with
  | none => .error .denied
  | some challenge =>
    if record.phase ≠ .begun ∨ record.challenge ≠ none then .error .used
    else .ok { record with challenge := some challenge, phase := .challenged }

/-- `admit` -/
def admit (record : Record) : Except CeremonyError Record :=
  match record.phase with
  | .begun | .challenged => .ok { record with phase := .admitted }
  | _ => .error .used

/-- `committed` -/
def committed (record : Record) : Except CeremonyError Record :=
  if record.phase ≠ .admitted then .error .used else .ok { record with phase := .committed }

/-- `reconciled` -/
def reconciled (record : Record) : Record :=
  if record.phase = .committed then record else { record with phase := .notCommitted }

end Record

/-- `BrowserCeremonyRecord.reconstitute`. Every reference may be missing. -/
def reconstitute (id : Option RawCeremonyId) (completionId : Option Uuid) (bindingKey : Option Digest)
    (generation : Int) (purpose : Option Text) (expiresAt : Option Time)
    (challenge : RawOption Challenge) (phase : Option Phase) : Option Record :=
  match usable id, completionId, bindingKey, purpose, expiresAt, challenge.clean, phase with
  | some id, some completionId, some bindingKey, some purpose, some expiresAt, some challenge, some phase =>
    let record : Record :=
      { id, completionId, bindingKey, generation, purpose, expiresAt, challenge, phase }
    if record.Valid then some record else none
  | _, _, _, _, _, _, _ => none

/--
`BrowserCeremonyRecord.begin`: `none` when the constructor throws
`IllegalArgumentException` for a value that is missing or out of range.
-/
def begin (id : Option RawCeremonyId) (completionId : Option Uuid) (bindingKey : Option Digest)
    (generation : Int) (purpose : Option Text) (expiresAt : Option Time) : Option Record :=
  reconstitute id completionId bindingKey generation purpose expiresAt .none (some .begun)

end SpoonbillCore.BrowserCeremony
