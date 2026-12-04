import SpoonbillCore.BrowserCeremony
import SpoonbillCore.Tables.BrowserSlot

/-! # Table of `BrowserCeremonyRecord` -/

namespace SpoonbillCore.Tables

open BrowserCeremony
open BrowserSlot (RawCeremonyId)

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

def browserCeremony : Array String := Id.run do
  let mut out := #[]
  let ids : List (Option RawCeremonyId) := [some ⟨some ⟨1⟩⟩, none, some ⟨none⟩]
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
              out := out.push (row ["begin", rawCeremonyId id, nullable uuid completion,
                nullable digest binding, long generation, nullable text purpose, nullable time expiresAt,
                orThrows ceremonyRecord (begin id completion binding generation purpose expiresAt)])
              for bound in challenges do
                for recordPhase in none :: allPhases.map some do
                  out := out.push (row ["reconstitute", rawCeremonyId id, nullable uuid completion,
                    nullable digest binding, long generation, nullable text purpose,
                    nullable time expiresAt, rawOption challenge bound, nullable phase recordPhase,
                    found ceremonyRecord
                      (reconstitute id completion binding generation purpose expiresAt bound recordPhase)])
                  -- The constructor, as the case-class mirror calls it: it refuses what
                  -- `reconstitute` refuses, also where `begin` never asks it.
                  out := out.push (row ["construct", rawCeremonyId id, nullable uuid completion,
                    nullable digest binding, long generation, nullable text purpose,
                    nullable time expiresAt, rawOption challenge bound, nullable phase recordPhase,
                    orThrows ceremonyRecord
                      (reconstitute id completion binding generation purpose expiresAt bound recordPhase)])
  for record in ceremonyRecords do
    out := out.push (row ["admit", ceremonyRecord record, except ceremonyError ceremonyRecord record.admit])
    out := out.push (row ["committed", ceremonyRecord record,
      except ceremonyError ceremonyRecord record.committed])
    out := out.push (row ["reconciled", ceremonyRecord record, ceremonyRecord record.reconciled])
    for bound in ([none, some firstChallenge, some { firstChallenge with policyVersion := 3 }] :
        List (Option Challenge)) do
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
