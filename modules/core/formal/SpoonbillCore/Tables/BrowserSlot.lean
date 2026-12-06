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

/--
A ceremony id that may be missing: `null` or `cu1`. A present one always has its
id, which its constructor checks: the rows of `ceremonyId` show that.
-/
def nullableCeremonyId : Option CeremonyId → String
  | none => "null"
  | some id => ceremonyId id

/-- A `SlotReservation`: `ceremony:successor:deadline`. -/
def slotReservation (value : SlotReservation) : String :=
  s!"{ceremonyId value.ceremony}:{uuid value.successor}:{time value.expiresAt}"

def slot (value : Slot) : String :=
  s!"{long value.generation}/{option uuid value.current}/{option slotReservation value.reservation}"

def handoff (value : Handoff) : String :=
  s!"{ceremonyId value.ceremony}/{long value.generation}/{uuid value.predecessor}/{uuid value.successor}/{time value.expiresAt}"

/-- A `BrowserSlotState` as the constructor receives it: its kind, a session and a reservation. -/
def rawStateCells : RawState → List String
  | .null => ["null", "null", "null"]
  | .anonymous => ["Anonymous", "null", "null"]
  | .active session => ["Active", nullable uuid session, "null"]
  | .reserved predecessor held => ["Reserved", nullable uuid predecessor, nullable slotReservation held]

def slotGenerations : List Int := [0, 1, 2, maxLong - 1, maxLong]

def slotSessions : List Uuid := [⟨1⟩, ⟨2⟩]

def slotCeremonies : List CeremonyId := [⟨⟨11⟩⟩, ⟨⟨12⟩⟩]

/--
What a slot may hold of a reservation: each ceremony, for the sessions 2 and 3,
with two deadlines. At 10 the first has passed and the second has not.
-/
def slotReservations : List SlotReservation :=
  slotCeremonies.flatMap fun ceremony =>
    ([⟨2⟩, ⟨3⟩] : List Uuid).flatMap fun successor =>
      ([10, 11] : List Int).map fun expiresAt => { ceremony, successor, expiresAt }

/-- Every valid slot over the generations, sessions and reservations above. -/
def slots : List Slot :=
  (slotGenerations.flatMap fun generation =>
    (none :: slotSessions.map some).flatMap fun current =>
      (none :: slotReservations.map some).map fun reservation =>
        ({ generation, current, reservation } : Slot)).filter fun value => decide value.Valid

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
          if differs : successor = predecessor then []
          else ([10, 11] : List Int).map fun expiresAt =>
            { ceremony, generation, predecessor, successor, expiresAt, differs }

def browserSlot : Array String := Id.run do
  let mut out := #[]
  let expectations : List Int := -1 :: slotGenerations
  let sessions : List (Option Uuid) := [none, some ⟨1⟩, some ⟨2⟩, some ⟨3⟩]
  let rawSessions : List (RawOption Uuid) :=
    [.null, .none, .some none, .some (some ⟨1⟩), .some (some ⟨2⟩), .some (some ⟨3⟩)]
  let ceremonies : List (Option CeremonyId) := [none, some ⟨⟨11⟩⟩, some ⟨⟨12⟩⟩]
  -- The reservation of session 2 for session 1; one whose successor is session 1; and one that
  -- differs from the first in its ceremony, its successor or its deadline alone.
  let held : SlotReservation := { ceremony := ⟨⟨11⟩⟩, successor := ⟨2⟩, expiresAt := 10 }
  let heldForOne : SlotReservation := { held with successor := ⟨1⟩ }
  let others : List SlotReservation :=
    [{ held with ceremony := ⟨⟨12⟩⟩ }, { held with successor := ⟨3⟩ }, { held with expiresAt := 11 }]
  for floor in [minLong, -1, 0, 1, maxLong - 1, maxLong] do
    out := out.push (row ["initial", long floor, orThrows slot (initial floor)])
  -- A ceremony id from an id that may be missing: by its constructor, and read back from storage.
  for value in ([none, some ⟨11⟩, some ⟨12⟩] : List (Option Uuid)) do
    out := out.push (row ["ceremonyId", nullable uuid value, orThrows ceremonyId (CeremonyId.make value)])
    out := out.push (row ["reconstituteCeremonyId", nullable uuid value,
      found ceremonyId (CeremonyId.reconstitute value)])
  -- A slot reservation from each ceremony, successor and deadline, each of them also missing: by
  -- `reconstitute`, and by the constructor, as a provider or Java code calls it.
  for ceremony in ceremonies do
    for successor in ([none, some ⟨2⟩, some ⟨3⟩] : List (Option Uuid)) do
      for expiresAt in ([none, some 10, some 11] : List (Option Int)) do
        let cells := [nullableCeremonyId ceremony, nullable uuid successor, nullable time expiresAt]
        out := out.push (row (["reconstituteReservation"] ++ cells ++
          [found slotReservation (makeReservation ceremony successor expiresAt)]))
        out := out.push (row (["constructReservation"] ++ cells ++
          [orThrows slotReservation (makeReservation ceremony successor expiresAt)]))
  for generation in [minLong, -1, 0, 1, 2, maxLong - 1, maxLong] do
    for current in rawSessions.take 5 do
      for reservation in
          ([.null, .none, .some none, .some (some held), .some (some heldForOne)] ++
            others.map (fun other => .some (some other)) : List (RawOption SlotReservation)) do
        out := out.push (row ["reconstitute", long generation, rawOption uuid current,
          rawOption slotReservation reservation, found slot (reconstitute generation current reservation)])
    -- The constructor, as the case-class mirror or Java code calls it, with a state that may hold
    -- `null` anywhere.
    for state in
        ([.null, .anonymous, .active none, .active (some ⟨1⟩), .reserved none (some held),
          .reserved (some ⟨1⟩) none, .reserved (some ⟨1⟩) (some held), .reserved (some ⟨2⟩) (some held)] ++
          others.map (fun other => .reserved (some ⟨1⟩) (some other)) : List RawState) do
      out := out.push (row (["construct", long generation] ++ rawStateCells state ++
        [orThrows slot (construct generation state)]))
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
    for ceremony in ceremonies do
      for expected in slotGenerations do
        for predecessor in sessions.take 3 do
          for successor in sessions do
            -- Before, at and after the first deadline, and a missing time.
            for now in [some 9, some 10, some 11, none] do
              out := out.push (row ["activateReplacementFields", slot value, nullableCeremonyId ceremony,
                long expected, nullable uuid predecessor, nullable uuid successor, nullable time now,
                except slotError slot (value.activateReplacementFields ceremony expected predecessor successor now)])
  return out

end SpoonbillCore.Tables
