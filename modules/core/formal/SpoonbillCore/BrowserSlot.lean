import SpoonbillCore.Prelude
import SpoonbillCore.Deadlines

/-!
# Browser slot

Model of `BrowserSlot.scala`: the generation of one browser binding, the
session that is current at that generation, and the replacement that holds
the slot, if any.

The slot reads five values of a `BrowserReplacementReservation`. `Handoff`
holds those five; `BrowserReplacement.lean` shows that every reservation
gives one.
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

/-- `BrowserSlot.usable`: the id when neither it nor its value is missing. -/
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

/-- `BrowserSlot`. A checked record: no value in it is missing. -/
structure Slot where
  generation : Int
  current : Option Uuid
  replacement : Option CeremonyId
  deriving DecidableEq, Repr

/--
What a slot reads of a `BrowserReplacementReservation`: the ceremony, the
predecessor's captured generation and session, the successor's session and the
fixed deadline. A reservation is valid by construction, so none is missing.
-/
structure Handoff where
  ceremony : CeremonyId
  generation : Int
  predecessor : Uuid
  successor : Uuid
  expiresAt : Time
  deriving DecidableEq, Repr

namespace Slot

/-- `BrowserSlot.valid`, for a record without missing values. -/
def Valid (slot : Slot) : Prop :=
  0 ≤ slot.generation ∧ slot.generation ≤ maxLong ∧
    (slot.current ≠ none → 0 < slot.generation) ∧
    (slot.replacement ≠ none → slot.current ≠ none ∧ slot.generation < maxLong)

instance (slot : Slot) : Decidable slot.Valid := by unfold Valid; infer_instance

/-- `holds`. The session is a Scala `Option` that the caller passes. -/
def holds (slot : Slot) (generation : Int) (session : RawOption Uuid) : Bool :=
  decide (slot.generation = generation ∧ session.clean = some slot.current)

/-- `advance`: the next generation, with nothing pending. -/
def advance (slot : Slot) (session : Option Uuid) : Except SlotError Slot :=
  if slot.generation = maxLong then .error .exhausted
  else .ok { generation := ladd slot.generation 1, current := session, replacement := none }

/-- `activate`. A missing session is `none`. -/
def activate (slot : Slot) (session : Option Uuid) (expected : Int) : Except SlotError Slot :=
  if session = none ∨ slot.replacement ≠ none ∨ slot.generation ≠ expected then .error .denied
  else slot.advance session

/-- `reserve`. A missing reservation is `none`. -/
def reserve (slot : Slot) (value : Option Handoff) : Except SlotError Slot :=
  match value with
  | none => .error .denied
  | some handoff =>
    if slot.replacement ≠ none ∨
        ¬(slot.generation = handoff.generation ∧ slot.current = some handoff.predecessor) then
      .error .denied
    else if slot.generation = maxLong then .error .exhausted
    else .ok { slot with replacement := some handoff.ceremony }

/--
`activateReplacement` on the fields of a committed replacement row. Every
reference may be missing. `replacement.contains(ceremony)` matches only a
usable id, and `holds(expected, Some(predecessor))` only a present session.
-/
def activateReplacementFields (slot : Slot) (ceremony : Option RawCeremonyId) (expected : Int)
    (predecessor successor : Option Uuid) (expiresAt now : Option Time) : Except SlotError Slot :=
  if before now expiresAt = false then .error .expired
  else if successor = none ∨ successor = predecessor ∨
      ¬(slot.replacement ≠ none ∧ slot.replacement = usable ceremony) ∨
      ¬(slot.generation = expected ∧ predecessor ≠ none ∧ slot.current = predecessor) then
    .error .denied
  else slot.advance successor

/-- `activateReplacement` on a reservation. A missing reservation is `none`. -/
def activateReplacement (slot : Slot) (value : Option Handoff) (now : Option Time) :
    Except SlotError Slot :=
  match value with
  | none => .error .denied
  | some handoff =>
    slot.activateReplacementFields handoff.ceremony.raw handoff.generation (some handoff.predecessor)
      (some handoff.successor) (some handoff.expiresAt) now

/-- `retire` -/
def retire (slot : Slot) : Except SlotError Slot := slot.advance none

end Slot

/-- The replacement of a stored slot when no part of it is missing. -/
def cleanReplacement : RawOption RawCeremonyId → Option (Option CeremonyId)
  | .null => none
  | .none => some none
  | .some id => (usable id).map some

/-- The raw form of a slot's replacement. -/
def rawReplacement : Option CeremonyId → RawOption RawCeremonyId
  | none => .none
  | some id => .some id.raw

@[simp] theorem cleanReplacement_raw (replacement : Option CeremonyId) :
    cleanReplacement (rawReplacement replacement) = some replacement := by
  cases replacement <;> rfl

/--
`BrowserSlot.initial`. The constructor checks the floor, so a negative one
throws `IllegalArgumentException`: `none`.
-/
def initial (floor : Int) : Option Slot :=
  if 0 ≤ floor then some { generation := floor, current := none, replacement := none } else none

/-- `BrowserSlot.reconstitute` -/
def reconstitute (generation : Int) (current : RawOption Uuid)
    (replacement : RawOption RawCeremonyId) : Option Slot :=
  match current.clean, cleanReplacement replacement with
  | some current, some replacement =>
    let slot : Slot := { generation, current, replacement }
    if slot.Valid then some slot else none
  | _, _ => none

end SpoonbillCore.BrowserSlot
