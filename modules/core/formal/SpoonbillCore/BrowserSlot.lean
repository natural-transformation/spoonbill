import SpoonbillCore.Prelude
import SpoonbillCore.Deadlines

/-!
# Browser slot

Model of `BrowserSlot.scala`: the generation of one browser binding, the
session that is current at that generation, and the replacement that holds
the slot, if any. The slot keeps the ceremony, the successor and the deadline
of that replacement (`SlotReservation`).

The slot reads five values of a `BrowserReplacementReservation`. `Handoff`
holds those five; `BrowserReplacement.lean` shows that every reservation
gives one.

Scala holds who holds the slot as `BrowserSlotState`: `Anonymous`,
`Active(session)` or `Reserved(predecessor, reservation)`. The model holds
the same as the current session and the reservation, which is how Scala reads
them back (`current`, `reservation`) and how a provider stores them.
-/

namespace SpoonbillCore.BrowserSlot

open Deadlines

/-- `CeremonyId`, with its id present. -/
structure CeremonyId where
  value : Uuid
  deriving DecidableEq, Repr

/-- A `CeremonyId` as the JVM passes it: its `value` may be `null`. -/
structure RawCeremonyId where
  value : Option Uuid
  deriving DecidableEq, Repr

/-- The id when neither it nor its value is missing. -/
def usable : Option RawCeremonyId → Option CeremonyId
  | some ⟨some value⟩ => some ⟨value⟩
  | _ => none

/-- The raw form of a present ceremony id. -/
def CeremonyId.raw (id : CeremonyId) : Option RawCeremonyId := some ⟨some id.value⟩

@[simp] theorem usable_raw (id : CeremonyId) : usable id.raw = some id := rfl

/-- `BrowserSlotError` -/
inductive SlotError where
  | denied
  | expired
  | exhausted
  deriving DecidableEq, Repr

/--
`SlotReservation`: the ceremony, the successor's session and the fixed
deadline of the handoff. Its constructor refuses a missing value, so none is.
-/
structure SlotReservation where
  ceremony : CeremonyId
  successor : Uuid
  expiresAt : Time
  deriving DecidableEq, Repr

/-- `BrowserSlot`. A checked record: no value in it is missing. -/
structure Slot where
  generation : Int
  current : Option Uuid
  reservation : Option SlotReservation
  deriving DecidableEq, Repr

/--
What a slot reads of a `BrowserReplacementReservation`: the ceremony, the
predecessor's captured generation and session, the successor's session and the
fixed deadline. A reservation is valid by construction, so none is missing,
and its successor is not its predecessor.
-/
structure Handoff where
  ceremony : CeremonyId
  generation : Int
  predecessor : Uuid
  successor : Uuid
  expiresAt : Time
  differs : successor ≠ predecessor
  deriving DecidableEq, Repr

/-- `BrowserReplacementReservation.slotReservation`: what a slot keeps of a reservation. -/
def Handoff.held (handoff : Handoff) : SlotReservation :=
  { ceremony := handoff.ceremony, successor := handoff.successor, expiresAt := handoff.expiresAt }

/--
`SlotReservation`'s constructor and `SlotReservation.reconstitute`: the
reservation when no value is missing. `none` is where the constructor throws.
-/
def makeReservation (ceremony : Option RawCeremonyId) (successor : Option Uuid) (expiresAt : Option Time) :
    Option SlotReservation :=
  match usable ceremony, successor, expiresAt with
  | some ceremony, some successor, some expiresAt => some { ceremony, successor, expiresAt }
  | _, _, _ => none

/-- A reservation's successor is never the current session. -/
def Distinct (current : Option Uuid) : Option SlotReservation → Prop
  | none => True
  | some held => current ≠ some held.successor

instance (current : Option Uuid) (reservation : Option SlotReservation) :
    Decidable (Distinct current reservation) := by
  cases reservation <;> unfold Distinct <;> infer_instance

namespace Slot

/-- `BrowserSlot.valid`, for a record without missing values. -/
def Valid (slot : Slot) : Prop :=
  0 ≤ slot.generation ∧ slot.generation ≤ maxLong ∧
    (slot.current ≠ none → 0 < slot.generation) ∧
    (slot.reservation ≠ none → slot.current ≠ none ∧ slot.generation < maxLong) ∧
    Distinct slot.current slot.reservation

instance (slot : Slot) : Decidable slot.Valid := by unfold Valid; infer_instance

/-- `holds`. The session is a Scala `Option` that the caller passes. -/
def holds (slot : Slot) (generation : Int) (session : RawOption Uuid) : Bool :=
  decide (slot.generation = generation ∧ session.clean = some slot.current)

/-- `advance`: the next generation, with nothing pending. -/
def advance (slot : Slot) (session : Option Uuid) : Except SlotError Slot :=
  if slot.generation = maxLong then .error .exhausted
  else .ok { generation := ladd slot.generation 1, current := session, reservation := none }

/-- `activate`. A missing session is `none`. -/
def activate (slot : Slot) (session : Option Uuid) (expected : Int) : Except SlotError Slot :=
  if session = none ∨ slot.reservation ≠ none ∨ slot.generation ≠ expected then .error .denied
  else slot.advance session

/-- `reserve`. A missing reservation is `none`. -/
def reserve (slot : Slot) (value : Option Handoff) : Except SlotError Slot :=
  match value with
  | none => .error .denied
  | some handoff =>
    if slot.reservation ≠ none ∨
        ¬(slot.generation = handoff.generation ∧ slot.current = some handoff.predecessor) then
      .error .denied
    else if slot.generation = maxLong then .error .exhausted
    else .ok { slot with reservation := some handoff.held }

/--
`handOff`, once the slot is known to hold the handoff that is presented: the
slot's own deadline decides, then the reserved successor becomes current.
-/
def handOff (slot : Slot) (held : SlotReservation) (now : Option Time) : Except SlotError Slot :=
  if before now (some held.expiresAt) = false then .error .expired
  else slot.advance (some held.successor)

/--
`activateReplacement` on the fields of a committed replacement row. Every
reference may be missing. A slot that no reservation holds, or that holds
another ceremony, generation, predecessor or successor, is denied before the
deadline is read.
-/
def activateReplacementFields (slot : Slot) (ceremony : Option RawCeremonyId) (expected : Int)
    (predecessor successor : Option Uuid) (now : Option Time) : Except SlotError Slot :=
  match slot.current, slot.reservation with
  | some current, some held =>
    if slot.generation = expected ∧ predecessor = some current ∧ usable ceremony = some held.ceremony ∧
        successor = some held.successor then slot.handOff held now
    else .error .denied
  | _, _ => .error .denied

/--
`activateReplacement` on a reservation. A missing reservation is `none`. The
slot activates only the reservation that it holds: the same ceremony,
generation, predecessor, successor and deadline.
-/
def activateReplacement (slot : Slot) (value : Option Handoff) (now : Option Time) :
    Except SlotError Slot :=
  match value with
  | none => .error .denied
  | some handoff =>
    match slot.current, slot.reservation with
    | some current, some held =>
      if slot.generation = handoff.generation ∧ handoff.predecessor = current ∧ handoff.held = held then
        slot.handOff held now
      else .error .denied
    | _, _ => .error .denied

/-- `retire` -/
def retire (slot : Slot) : Except SlotError Slot := slot.advance none

end Slot

/-- The raw form of a slot's reservation. -/
def rawReservation (reservation : Option SlotReservation) : RawOption SlotReservation :=
  RawOption.ofOption reservation

/--
`BrowserSlot.initial`. The constructor checks the floor, so a negative one
throws `IllegalArgumentException`: `none`.
-/
def initial (floor : Int) : Option Slot :=
  if 0 ≤ floor then some { generation := floor, current := none, reservation := none } else none

/-- `BrowserSlot.reconstitute` -/
def reconstitute (generation : Int) (current : RawOption Uuid)
    (reservation : RawOption SlotReservation) : Option Slot :=
  match current.clean, reservation.clean with
  | some current, some reservation =>
    let slot : Slot := { generation, current, reservation }
    if slot.Valid then some slot else none
  | _, _ => none

/--
A `BrowserSlotState` as the JVM passes it to the constructor: `null`, or a
state whose session or reservation may be `null`.
-/
inductive RawState where
  | null
  | anonymous
  | active (session : Option Uuid)
  | reserved (predecessor : Option Uuid) (reservation : Option SlotReservation)
  deriving DecidableEq, Repr

/-- The current session and the reservation that a state holds, when nothing in it is missing. -/
def RawState.fields : RawState → Option (Option Uuid × Option SlotReservation)
  | .null => none
  | .anonymous => some (none, none)
  | .active (some session) => some (some session, none)
  | .active none => none
  | .reserved (some predecessor) (some held) => some (some predecessor, some held)
  | .reserved _ _ => none

/--
The constructor, as the case-class mirror or Java code calls it: the slot, or
`none` where it throws `IllegalArgumentException`.
-/
def construct (generation : Int) (state : RawState) : Option Slot :=
  match state.fields with
  | some (current, reservation) =>
    let slot : Slot := { generation, current, reservation }
    if slot.Valid then some slot else none
  | none => none

end SpoonbillCore.BrowserSlot
