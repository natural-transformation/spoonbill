import SpoonbillCore.BrowserSlot

/-!
# Browser slot: what each transition does

For each transition of `BrowserSlot.lean`: the exact condition under which it
succeeds, and what it then returns.
-/

namespace SpoonbillCore.BrowserSlot

open Deadlines

/-! ## What each transition does -/

open Slot

theorem advance_ok_iff {slot result : Slot} {session : Option Uuid} (valid : slot.Valid) :
    slot.advance session = .ok result ↔
      slot.generation < maxLong ∧
        result = { generation := slot.generation + 1, current := session, reservation := none } := by
  have long : IsLong slot.generation := ⟨by have := minLong_neg; have := valid.1; omega, valid.2.1⟩
  unfold advance
  split
  · rename_i last
    constructor
    · intro h; cases h
    · intro h; omega
  · rename_i below
    rw [ladd_one long below]
    constructor
    · intro h
      cases h
      exact ⟨by have := valid.2.1; omega, rfl⟩
    · intro h; rw [h.2]

theorem advance_error_iff {slot : Slot} {session : Option Uuid} {error : SlotError} :
    slot.advance session = .error error ↔ slot.generation = maxLong ∧ error = .exhausted := by
  unfold advance
  split
  · rename_i last
    constructor
    · intro h; cases h; exact ⟨last, rfl⟩
    · intro h; rw [h.2]
  · rename_i below
    constructor
    · intro h; cases h
    · intro h; exact absurd h.1 below

/-- G8: an ordinary activation needs a session, no pending replacement and the exact generation. -/
theorem activate_ok_iff {slot result : Slot} {session : Option Uuid} {expected : Int} (valid : slot.Valid) :
    slot.activate session expected = .ok result ↔
      session ≠ none ∧ slot.reservation = none ∧ slot.generation = expected ∧
        slot.generation < maxLong ∧
        result = { generation := slot.generation + 1, current := session, reservation := none } := by
  unfold activate
  split
  · rename_i refused
    constructor
    · intro h; cases h
    · intro h
      rcases refused with missing | pending | stale
      · exact absurd missing h.1
      · exact absurd h.2.1 pending
      · exact absurd h.2.2.1 stale
  · rename_i admitted
    rw [advance_ok_iff valid]
    constructor
    · intro h
      refine ⟨fun missing => admitted (.inl missing), ?_, ?_, h.1, h.2⟩
      · exact Classical.byContradiction fun pending => admitted (.inr (.inl pending))
      · exact Classical.byContradiction fun stale => admitted (.inr (.inr stale))
    · intro h; exact ⟨h.2.2.2.1, h.2.2.2.2⟩

/--
A reservation keeps the generation and the current session, and records the
ceremony, the successor and the deadline.
-/
theorem reserve_ok_iff {slot result : Slot} {value : Option Handoff} :
    slot.reserve value = .ok result ↔
      ∃ handoff, value = some handoff ∧ slot.reservation = none ∧
        slot.generation = handoff.generation ∧ slot.current = some handoff.predecessor ∧
        slot.generation ≠ maxLong ∧ result = { slot with reservation := some handoff.held } := by
  unfold reserve
  cases value with
  | none =>
    constructor
    · intro h; cases h
    · rintro ⟨_, h, _⟩; cases h
  | some handoff =>
    simp only
    split
    · rename_i refused
      constructor
      · intro h; cases h
      · rintro ⟨other, same, free, generation, current, _, _⟩
        cases same
        rcases refused with pending | mismatch
        · exact absurd free pending
        · exact absurd ⟨generation, current⟩ mismatch
    · rename_i admitted
      split
      · rename_i last
        constructor
        · intro h; cases h
        · rintro ⟨other, same, _, _, _, below, _⟩; exact absurd last below
      · rename_i below
        constructor
        · intro h
          cases h
          refine ⟨handoff, rfl, ?_, ?_, ?_, below, rfl⟩
          · exact Classical.byContradiction fun pending => admitted (.inl pending)
          · exact (Classical.byContradiction fun mismatch => admitted (.inr mismatch)).1
          · exact (Classical.byContradiction fun mismatch => admitted (.inr mismatch)).2
        · rintro ⟨other, same, _, _, _, _, rfl⟩
          cases same
          rfl

/-- Once the slot holds the handoff: its own deadline decides, then the reserved successor is current. -/
theorem handOff_ok_iff {slot result : Slot} {held : SlotReservation} {now : Option Time}
    (valid : slot.Valid) :
    slot.handOff held now = .ok result ↔
      before now (some held.expiresAt) = true ∧ slot.generation < maxLong ∧
        result = { generation := slot.generation + 1, current := some held.successor, reservation := none } := by
  unfold handOff
  split
  · rename_i late
    constructor
    · intro h; cases h
    · intro h; rw [h.1] at late; cases late
  · rename_i live
    rw [advance_ok_iff valid]
    constructor
    · intro h
      refine ⟨?_, h.1, h.2⟩
      cases undecided : before now (some held.expiresAt) with
      | true => rfl
      | false => exact absurd undecided live
    · intro h; exact h.2

/-- At its deadline the handoff that the slot holds has expired. -/
theorem handOff_late {slot : Slot} {held : SlotReservation} {now : Option Time}
    (late : before now (some held.expiresAt) = false) : slot.handOff held now = .error .expired := by
  unfold handOff
  rw [if_pos late]

/--
A replacement activates only for the slot's reservation: its ceremony, the
captured generation, the current predecessor and the reserved successor, before
the reserved deadline.
-/
theorem activateReplacementFields_ok_iff {slot result : Slot} {ceremony : Option CeremonyId}
    {expected : Int} {predecessor successor : Option Uuid} {now : Option Time} (valid : slot.Valid) :
    slot.activateReplacementFields ceremony expected predecessor successor now = .ok result ↔
      ∃ current held, slot.current = some current ∧ slot.reservation = some held ∧
        slot.generation = expected ∧ predecessor = some current ∧ ceremony = some held.ceremony ∧
        successor = some held.successor ∧ before now (some held.expiresAt) = true ∧
        slot.generation < maxLong ∧
        result = { generation := slot.generation + 1, current := some held.successor, reservation := none } := by
  unfold activateReplacementFields
  split
  · rename_i current held sameCurrent sameHeld
    split
    · rename_i matched
      rw [handOff_ok_iff valid]
      constructor
      · rintro ⟨live, below, rfl⟩
        exact ⟨current, held, sameCurrent, sameHeld, matched.1, matched.2.1, matched.2.2.1, matched.2.2.2,
          live, below, rfl⟩
      · rintro ⟨_, _, otherCurrent, otherHeld, _, _, _, _, live, below, rfl⟩
        rw [sameCurrent] at otherCurrent
        rw [sameHeld] at otherHeld
        cases otherCurrent
        cases otherHeld
        exact ⟨live, below, rfl⟩
    · rename_i other
      constructor
      · intro h; cases h
      · rintro ⟨_, _, otherCurrent, otherHeld, generation, presented, named, succeeding, _⟩
        rw [sameCurrent] at otherCurrent
        rw [sameHeld] at otherHeld
        cases otherCurrent
        cases otherHeld
        exact absurd ⟨generation, presented, named, succeeding⟩ other
  · rename_i notReserved
    constructor
    · intro h; cases h
    · rintro ⟨current, held, sameCurrent, sameHeld, _⟩
      exact absurd sameHeld (by intro h; exact notReserved current held sameCurrent h)

/--
The deadline is read last: a presentation that does not name the slot's
reservation exactly is denied whatever the time, also after the deadline.
-/
theorem activateReplacementFields_denied_first {slot : Slot} {ceremony : Option CeremonyId}
    {expected : Int} {predecessor successor : Option Uuid} (now : Option Time)
    (other : ¬∃ current held, slot.current = some current ∧ slot.reservation = some held ∧
      slot.generation = expected ∧ predecessor = some current ∧ ceremony = some held.ceremony ∧
      successor = some held.successor) :
    slot.activateReplacementFields ceremony expected predecessor successor now = .error .denied := by
  unfold activateReplacementFields
  split
  · rename_i current held sameCurrent sameHeld
    rw [if_neg]
    rintro ⟨generation, presented, named, succeeding⟩
    exact other ⟨current, held, sameCurrent, sameHeld, generation, presented, named, succeeding⟩
  · rfl

/--
The form on a reservation reads the deadline last too: a reservation that is
not the one the slot holds, for the current predecessor at the captured
generation, is denied whatever the time, also after the deadline.
-/
theorem activateReplacement_denied_first {slot : Slot} {value : Option Handoff} (now : Option Time)
    (other : ¬∃ handoff, value = some handoff ∧ slot.current = some handoff.predecessor ∧
      slot.reservation = some handoff.held ∧ slot.generation = handoff.generation) :
    slot.activateReplacement value now = .error .denied := by
  unfold activateReplacement
  cases value with
  | none => rfl
  | some handoff =>
    simp only
    split
    · rename_i current held sameCurrent sameHeld
      rw [if_neg]
      rintro ⟨generation, predecessor, same⟩
      exact other ⟨handoff, rfl, by rw [sameCurrent, predecessor], by rw [sameHeld, same], generation⟩
    · rfl

/--
The form on a reservation: it activates only the handoff that the slot holds,
with the same ceremony, generation, predecessor, successor and deadline,
before that deadline.
-/
theorem activateReplacement_ok_iff {slot result : Slot} {value : Option Handoff} {now : Option Time}
    (valid : slot.Valid) :
    slot.activateReplacement value now = .ok result ↔
      ∃ handoff, value = some handoff ∧ slot.current = some handoff.predecessor ∧
        slot.reservation = some handoff.held ∧ slot.generation = handoff.generation ∧
        before now (some handoff.expiresAt) = true ∧ slot.generation < maxLong ∧
        result = { generation := slot.generation + 1, current := some handoff.successor, reservation := none } := by
  unfold activateReplacement
  cases value with
  | none =>
    constructor
    · intro h; cases h
    · rintro ⟨_, h, _⟩; cases h
  | some handoff =>
    simp only
    split
    · rename_i current held sameCurrent sameHeld
      split
      · rename_i matched
        obtain ⟨generation, predecessor, same⟩ := matched
        rw [handOff_ok_iff valid]
        constructor
        · rintro ⟨live, below, rfl⟩
          subst same
          exact ⟨handoff, rfl, by rw [sameCurrent, predecessor], sameHeld, generation, live, below, rfl⟩
        · rintro ⟨_, other, _, _, _, live, below, rfl⟩
          cases other
          subst same
          exact ⟨live, below, rfl⟩
      · rename_i mismatch
        constructor
        · intro h; cases h
        · rintro ⟨_, other, otherCurrent, otherHeld, generation, _⟩
          cases other
          rw [sameCurrent] at otherCurrent
          rw [sameHeld] at otherHeld
          exact absurd ⟨generation, (Option.some.inj otherCurrent).symm, (Option.some.inj otherHeld).symm⟩
            mismatch
    · rename_i notReserved
      constructor
      · intro h; cases h
      · rintro ⟨_, other, sameCurrent, sameHeld, _⟩
        cases other
        exact absurd sameHeld (by intro h; exact notReserved _ _ sameCurrent h)

/-- A ceremony id is built exactly when its id is present, and it holds that id. -/
theorem CeremonyId.make_some_iff {value : Option Uuid} {id : CeremonyId} :
    CeremonyId.make value = some id ↔ value = some id.value := by
  cases value with
  | none => simp [CeremonyId.make]
  | some present =>
    cases id
    simp [CeremonyId.make]

/-- A stored ceremony id is read back exactly where the constructor would build it. -/
theorem CeremonyId.reconstitute_eq_make {value : Option Uuid} :
    CeremonyId.reconstitute value = CeremonyId.make value := rfl

/-- A slot reservation is built exactly when its ceremony, successor and deadline are present. -/
theorem makeReservation_some_iff {ceremony : Option CeremonyId} {successor : Option Uuid}
    {expiresAt : Option Time} {held : SlotReservation} :
    makeReservation ceremony successor expiresAt = some held ↔
      ceremony = some held.ceremony ∧ successor = some held.successor ∧
        expiresAt = some held.expiresAt := by
  unfold makeReservation
  cases named : ceremony with
  | none => simp
  | some id =>
    cases successor with
    | none => simp
    | some next =>
      cases expiresAt with
      | none => simp
      | some deadline =>
        simp only [Option.some.injEq]
        constructor
        · rintro rfl; exact ⟨rfl, rfl, rfl⟩
        · rintro ⟨rfl, rfl, rfl⟩; rfl

theorem retire_ok_iff {slot result : Slot} (valid : slot.Valid) :
    slot.retire = .ok result ↔
      slot.generation < maxLong ∧
        result = { generation := slot.generation + 1, current := none, reservation := none } :=
  advance_ok_iff valid

end SpoonbillCore.BrowserSlot
