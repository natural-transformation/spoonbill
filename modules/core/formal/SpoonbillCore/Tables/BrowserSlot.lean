import SpoonbillCore.BrowserSlot
import SpoonbillCore.Tables.Codec

/-! # Table of `BrowserSlot` -/

namespace SpoonbillCore.Tables

open BrowserSlot

def slotError : SlotError → String
  | .denied => "Denied"
  | .expired => "Expired"
  | .exhausted => "Exhausted"

def ceremonyId (id : CeremonyId) : String := "c" ++ uuid id.value

/-- A ceremony id that may be missing, or have a missing value: `null`, `cnull` or `cu1`. -/
def rawCeremonyId : Option RawCeremonyId → String
  | none => "null"
  | some ⟨none⟩ => "cnull"
  | some ⟨some value⟩ => "c" ++ uuid value

def slot (value : Slot) : String :=
  s!"{long value.generation}/{option uuid value.current}/{option ceremonyId value.replacement}"

def handoff (value : Handoff) : String :=
  s!"{ceremonyId value.ceremony}/{long value.generation}/{uuid value.predecessor}/{uuid value.successor}/{time value.expiresAt}"

def slotGenerations : List Int := [0, 1, 2, maxLong - 1, maxLong]

def slotSessions : List Uuid := [⟨1⟩, ⟨2⟩]

def slotCeremonies : List CeremonyId := [⟨⟨11⟩⟩, ⟨⟨12⟩⟩]

/-- Every valid slot over the generations, sessions and ceremonies above. -/
def slots : List Slot :=
  (slotGenerations.flatMap fun generation =>
    (none :: slotSessions.map some).flatMap fun current =>
      (none :: slotCeremonies.map some).map fun replacement =>
        ({ generation, current, replacement } : Slot)).filter fun value => decide value.Valid

/--
Reservations over every ceremony, generation and pair of distinct sessions,
and each of them with a second deadline: at 10 the first has passed and the
second has not.
-/
def handoffs : List Handoff :=
  slotCeremonies.flatMap fun ceremony =>
    slotGenerations.flatMap fun generation =>
      slotSessions.flatMap fun predecessor =>
        ([⟨1⟩, ⟨2⟩, ⟨3⟩] : List Uuid).flatMap fun successor =>
          if successor = predecessor then []
          else ([10, 11] : List Int).map fun expiresAt => { ceremony, generation, predecessor, successor, expiresAt }

def browserSlot : Array String := Id.run do
  let mut out := #[]
  let expectations : List Int := -1 :: slotGenerations
  let sessions : List (Option Uuid) := [none, some ⟨1⟩, some ⟨2⟩, some ⟨3⟩]
  let rawSessions : List (RawOption Uuid) :=
    [.null, .none, .some none, .some (some ⟨1⟩), .some (some ⟨2⟩), .some (some ⟨3⟩)]
  let rawCeremonies : List (Option RawCeremonyId) :=
    [none, some ⟨none⟩, some ⟨some ⟨11⟩⟩, some ⟨some ⟨12⟩⟩]
  -- A deadline and a decision time: before it, at it, after it, and each one missing.
  let clocks : List (Option Int × Option Int) :=
    [(some 10, some 9), (some 10, some 10), (some 10, some 11), (none, some 9), (some 10, none), (none, none),
      -- A second deadline at the same decision time: it is still ahead.
      (some 11, some 10)]
  for floor in [minLong, -1, 0, 1, maxLong - 1, maxLong] do
    out := out.push (row ["initial", long floor, orThrows slot (initial floor)])
  for generation in [minLong, -1, 0, 1, 2, maxLong - 1, maxLong] do
    for current in rawSessions.take 5 do
      for replacement in
          ([.null, .none, .some none, .some (some ⟨none⟩), .some (some ⟨some ⟨11⟩⟩)] :
            List (RawOption RawCeremonyId)) do
        out := out.push (row ["reconstitute", long generation, rawOption uuid current,
          rawOption (fun id => rawCeremonyId (some id)) replacement,
          found slot (reconstitute generation current replacement)])
        -- The constructor, as the case-class mirror calls it: it refuses what `reconstitute` refuses.
        out := out.push (row ["construct", long generation, rawOption uuid current,
          rawOption (fun id => rawCeremonyId (some id)) replacement,
          orThrows slot (reconstitute generation current replacement)])
  for value in slots do
    out := out.push (row ["retire", slot value, except slotError slot value.retire])
    for generation in expectations do
      for session in rawSessions do
        out := out.push (row ["holds", slot value, long generation, rawOption uuid session,
          bool (value.holds generation session)])
    for session in sessions do
      for expected in expectations do
        out := out.push (row ["activate", slot value, nullable uuid session, long expected,
          except slotError slot (value.activate session expected)])
    for reservation in none :: handoffs.map some do
      out := out.push (row ["reserve", slot value, nullable handoff reservation,
        except slotError slot (value.reserve reservation)])
      for now in [some 9, some 10, some 11, none] do
        out := out.push (row ["activateReplacement", slot value, nullable handoff reservation,
          nullable time now, except slotError slot (value.activateReplacement reservation now)])
    for ceremony in rawCeremonies do
      for expected in slotGenerations do
        for predecessor in sessions.take 3 do
          for successor in sessions do
            for (expiresAt, now) in clocks do
              out := out.push (row ["activateReplacementFields", slot value, rawCeremonyId ceremony,
                long expected, nullable uuid predecessor, nullable uuid successor,
                nullable time expiresAt, nullable time now,
                except slotError slot
                  (value.activateReplacementFields ceremony expected predecessor successor expiresAt now)])
  return out

end SpoonbillCore.Tables
