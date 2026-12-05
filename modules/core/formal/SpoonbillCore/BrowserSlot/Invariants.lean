import SpoonbillCore.BrowserSlot.Decisions

/-!
# Browser slot: invariants

What holds for a slot after every transition and along every history.
-/

namespace SpoonbillCore.BrowserSlot

open Deadlines
open Slot

/-! ## Steps and histories -/

/-- One successful transition of a slot. -/
inductive Step : Slot → Slot → Prop where
  | activate {slot result : Slot} (session : Option Uuid) (expected : Int) :
      slot.activate session expected = .ok result → Step slot result
  | reserve {slot result : Slot} (value : Option Handoff) :
      slot.reserve value = .ok result → Step slot result
  | activateReplacement {slot result : Slot} (ceremony : Option RawCeremonyId) (expected : Int)
      (predecessor successor : Option Uuid) (expiresAt now : Option Time) :
      slot.activateReplacementFields ceremony expected predecessor successor expiresAt now = .ok result →
        Step slot result
  | retire {slot result : Slot} : slot.retire = .ok result → Step slot result

/-- The public `activateReplacement` is a step too. -/
theorem Step.ofReservation {slot result : Slot} {value : Option Handoff} {now : Option Time}
    (ok : slot.activateReplacement value now = .ok result) : Step slot result := by
  unfold Slot.activateReplacement at ok
  cases value with
  | none => cases ok
  | some handoff => exact .activateReplacement _ _ _ _ _ _ ok

/--
The two kinds of step. Either the generation advances by exactly one and
nothing is pending afterwards, or a reservation is recorded: generation and
current session stay, and a replacement becomes pending for a current session
below the last generation.
-/
theorem Step.kinds {slot result : Slot} (valid : slot.Valid) (step : Step slot result) :
    (result.generation = slot.generation + 1 ∧ result.replacement = none ∧
        slot.generation < maxLong) ∨
      (result.generation = slot.generation ∧ result.current = slot.current ∧
        slot.replacement = none ∧ result.replacement ≠ none ∧ slot.current ≠ none ∧
        slot.generation < maxLong) := by
  cases step with
  | activate session expected ok =>
    obtain ⟨_, _, _, below, rfl⟩ := (activate_ok_iff valid).mp ok
    exact .inl ⟨rfl, rfl, below⟩
  | reserve value ok =>
    obtain ⟨handoff, _, free, _, current, below, rfl⟩ := reserve_ok_iff.mp ok
    refine .inr ⟨rfl, rfl, free, by simp, by simp [current], ?_⟩
    have := valid.2.1
    omega
  | activateReplacement ceremony expected predecessor successor expiresAt now ok =>
    obtain ⟨_, _, _, _, _, _, _, _, below, rfl⟩ := (activateReplacementFields_ok_iff valid).mp ok
    exact .inl ⟨rfl, rfl, below⟩
  | retire ok =>
    obtain ⟨below, rfl⟩ := (retire_ok_iff valid).mp ok
    exact .inl ⟨rfl, rfl, below⟩

/-! ## G1: every transition keeps the slot valid -/

theorem Step.valid {slot result : Slot} (valid : slot.Valid) (step : Step slot result) : result.Valid := by
  have nonNegative := valid.1
  rcases step.kinds valid with ⟨generation, free, below⟩ | ⟨generation, current, _, _, held, below⟩
  · refine ⟨by omega, by omega, fun _ => by omega, fun pending => absurd free pending⟩
  · refine ⟨by omega, by omega, fun present => ?_, fun _ => ⟨by rw [current]; exact held, by omega⟩⟩
    rw [current] at present
    have := valid.2.2.1 present
    omega

/-- A slot's history from a valid slot stays valid. -/
theorem history_valid {slot result : Slot} (valid : slot.Valid) (history : Star Step slot result) :
    result.Valid :=
  history.keeps (fun _ _ step valid => step.valid valid) valid

/-- `initial` builds a valid slot or refuses. -/
theorem initial_valid {floor : Int} {slot : Slot} (long : floor ≤ maxLong) (ok : initial floor = some slot) :
    slot.Valid := by
  unfold initial at ok
  split at ok
  · cases ok
    exact ⟨by assumption, long, fun present => absurd rfl present, fun pending => absurd rfl pending⟩
  · cases ok

/-! ## G2: the generation never falls -/

theorem Step.generation_le {slot result : Slot} (valid : slot.Valid) (step : Step slot result) :
    slot.generation ≤ result.generation := by
  rcases step.kinds valid with ⟨generation, _⟩ | ⟨generation, _⟩ <;> omega

theorem history_generation_le {slot result : Slot} (valid : slot.Valid)
    (history : Star Step slot result) : slot.generation ≤ result.generation := by
  induction history with
  | refl => exact Int.le_refl _
  | tail earlier last ih =>
    exact Int.le_trans ih (last.generation_le (history_valid valid earlier))

/-! ## G3: a change of the current session advances the generation -/

/-- At the same generation the current session is the same: only a reservation keeps a generation. -/
theorem Step.current_of_same_generation {slot result : Slot} (valid : slot.Valid)
    (step : Step slot result) (same : result.generation = slot.generation) :
    result.current = slot.current := by
  rcases step.kinds valid with ⟨generation, _⟩ | ⟨_, current, _⟩
  · omega
  · exact current

/-- A step that changes the current session advances the generation by exactly one. -/
theorem Step.advances_on_change {slot result : Slot} (valid : slot.Valid) (step : Step slot result)
    (changed : result.current ≠ slot.current) : result.generation = slot.generation + 1 := by
  rcases step.kinds valid with ⟨generation, _⟩ | ⟨_, current, _⟩
  · exact generation
  · exact absurd current changed

/-- Along a whole history: the same generation means the same current session. -/
theorem history_current_of_same_generation {slot result : Slot} (valid : slot.Valid)
    (history : Star Step slot result) (same : result.generation = slot.generation) :
    result.current = slot.current := by
  induction history with
  | refl => rfl
  | tail earlier last ih =>
    rename_i middle final
    have middleValid := history_valid valid earlier
    have lower := history_generation_le valid earlier
    have upper := last.generation_le middleValid
    have middleSame : middle.generation = slot.generation := by omega
    rw [last.current_of_same_generation middleValid (by omega), ih middleSame]

/-! ## G4: captured authority is never regained -/

/-- `holds` is exactly: this generation and this current session. -/
theorem holds_iff {slot : Slot} {generation : Int} {session : RawOption Uuid} :
    slot.holds generation session = true ↔
      slot.generation = generation ∧ session.clean = some slot.current := by
  unfold holds
  simp

/--
If a captured generation and session hold at two points of a history, they
hold at every point between. So once `holds` has turned false it never turns
true again: an older decision is fenced for good.
-/
theorem holds_between {first middle last : Slot} {generation : Int} {session : RawOption Uuid}
    (valid : first.Valid) (earlier : Star Step first middle) (later : Star Step middle last)
    (atFirst : first.holds generation session = true) (atLast : last.holds generation session = true) :
    middle.holds generation session = true := by
  rw [holds_iff] at atFirst atLast ⊢
  have middleValid := history_valid valid earlier
  have lower := history_generation_le valid earlier
  have upper := history_generation_le middleValid later
  have same : middle.generation = first.generation := by omega
  refine ⟨by omega, ?_⟩
  rw [history_current_of_same_generation valid earlier same]
  exact atFirst.2

/-- The same fact, read forwards: authority that is lost stays lost. -/
theorem holds_never_regained {first middle last : Slot} {generation : Int} {session : RawOption Uuid}
    (valid : first.Valid) (earlier : Star Step first middle) (later : Star Step middle last)
    (atFirst : first.holds generation session = true)
    (lost : middle.holds generation session = false) : last.holds generation session = false := by
  cases atLast : last.holds generation session with
  | false => rfl
  | true =>
    rw [holds_between valid earlier later atFirst atLast] at lost
    cases lost

/-! ## G5 and G6: a reservation is a terminal fence -/

/-- While a replacement is pending, no ordinary activation succeeds. -/
theorem pending_refuses_activate {slot : Slot} {session : Option Uuid} {expected : Int}
    (pending : slot.replacement ≠ none) : slot.activate session expected = .error .denied := by
  unfold activate
  rw [if_pos (.inr (.inl pending))]

/-- While a replacement is pending, no second reservation succeeds. -/
theorem pending_refuses_reserve {slot : Slot} {value : Option Handoff}
    (pending : slot.replacement ≠ none) : slot.reserve value = .error .denied := by
  unfold reserve
  cases value with
  | none => rfl
  | some handoff => simp only; rw [if_pos (.inl pending)]

/--
Every step out of a pending reservation advances the generation and leaves
nothing pending. No step clears a reservation and keeps the generation.
-/
theorem pending_step {slot result : Slot} (valid : slot.Valid) (pending : slot.replacement ≠ none)
    (step : Step slot result) :
    result.generation = slot.generation + 1 ∧ result.replacement = none := by
  rcases step.kinds valid with ⟨generation, free, _⟩ | ⟨_, _, free, _⟩
  · exact ⟨generation, free⟩
  · exact absurd free pending

/--
The only steps out of a pending reservation are a retirement and an activation
that names the pending ceremony, the captured generation and the current
predecessor, for another successor and before the deadline it presents. The
successor is the one that is presented: `Reserved.lean` says when it is the
reserved one.
-/
theorem pending_step_is_handoff_or_retire {slot result : Slot} (valid : slot.Valid)
    (pending : slot.replacement ≠ none) (step : Step slot result) :
    result.current = none ∨
      ∃ ceremony expected predecessor successor expiresAt now,
        slot.activateReplacementFields ceremony expected predecessor successor expiresAt now = .ok result ∧
          slot.replacement = usable ceremony ∧ slot.generation = expected ∧
          slot.current = predecessor ∧ successor ≠ predecessor ∧ result.current = successor ∧
          before now expiresAt = true := by
  cases step with
  | activate session expected ok => rw [pending_refuses_activate pending] at ok; cases ok
  | reserve value ok => rw [pending_refuses_reserve pending] at ok; cases ok
  | activateReplacement ceremony expected predecessor successor expiresAt now ok =>
    obtain ⟨live, _, other, _, same, generation, _, current, _, rfl⟩ :=
      (activateReplacementFields_ok_iff valid).mp ok
    exact .inr ⟨ceremony, expected, predecessor, successor, expiresAt, now, ok, same, generation,
      current, other, rfl, live⟩
  | retire ok =>
    obtain ⟨_, rfl⟩ := (retire_ok_iff valid).mp ok
    exact .inl rfl

/-- A pending reservation can always be retired: it never blocks the slot. -/
theorem pending_can_retire {slot : Slot} (valid : slot.Valid) (pending : slot.replacement ≠ none) :
    ∃ result, slot.retire = .ok result ∧ result.current = none ∧ result.replacement = none ∧
      result.generation = slot.generation + 1 :=
  ⟨_, (retire_ok_iff valid).mpr ⟨(valid.2.2.2 pending).2, rfl⟩, rfl, rfl, rfl⟩

/--
Once a reservation has ended, by activation or by retirement, the predecessor
never holds the slot again at its captured generation.
-/
theorem ended_reservation_never_restores {slot next later : Slot} (valid : slot.Valid)
    (pending : slot.replacement ≠ none) (step : Step slot next) (history : Star Step next later)
    (session : RawOption Uuid) : later.holds slot.generation session = false := by
  have advanced := (pending_step valid pending step).1
  have grown := history_generation_le (step.valid valid) history
  cases held : later.holds slot.generation session with
  | false => rfl
  | true =>
    have := (holds_iff.mp held).1
    omega

/-! ## G7: the last generation never wraps -/

/-- At `Long.MaxValue` no transition succeeds: the slot stays as a fence. -/
theorem last_generation_is_final {slot result : Slot} (valid : slot.Valid)
    (last : slot.generation = maxLong) : ¬Step slot result := by
  intro step
  rcases step.kinds valid with ⟨_, _, below⟩ | ⟨_, _, _, _, _, below⟩ <;> omega

/-- Every generation a history reaches is a `Long` that is not negative: the counter never wraps. -/
theorem history_generation_in_range {slot result : Slot} (valid : slot.Valid)
    (history : Star Step slot result) : 0 ≤ result.generation ∧ result.generation ≤ maxLong :=
  let reached := history_valid valid history
  ⟨reached.1, reached.2.1⟩

/-! ## G9: `reconstitute` accepts exactly the slots that a history reaches -/

theorem reconstitute_some_iff {generation : Int} {current : RawOption Uuid}
    {replacement : RawOption RawCeremonyId} {slot : Slot} :
    reconstitute generation current replacement = some slot ↔
      current.clean = some slot.current ∧ cleanReplacement replacement = some slot.replacement ∧
        slot.generation = generation ∧ slot.Valid := by
  unfold reconstitute
  split
  · rename_i cleanCurrent cleanPending currentEq replacementEq
    simp only
    split
    · rename_i valid
      constructor
      · intro h
        cases h
        exact ⟨currentEq, replacementEq, rfl, valid⟩
      · rintro ⟨sameCurrent, sameReplacement, rfl, _⟩
        rw [currentEq] at sameCurrent
        rw [replacementEq] at sameReplacement
        cases sameCurrent
        cases sameReplacement
        rfl
    · rename_i invalid
      constructor
      · intro h; cases h
      · rintro ⟨sameCurrent, sameReplacement, rfl, valid⟩
        rw [currentEq] at sameCurrent
        rw [replacementEq] at sameReplacement
        cases sameCurrent
        cases sameReplacement
        exact absurd valid invalid
  · rename_i missing
    constructor
    · intro h; cases h
    · rintro ⟨sameCurrent, sameReplacement, _, _⟩
      exact absurd sameReplacement (missing _ _ sameCurrent)

/-- Whatever `reconstitute` returns is valid. -/
theorem reconstitute_valid {generation : Int} {current : RawOption Uuid}
    {replacement : RawOption RawCeremonyId} {slot : Slot}
    (ok : reconstitute generation current replacement = some slot) : slot.Valid :=
  (reconstitute_some_iff.mp ok).2.2.2

/-- Every valid slot reads back as itself. -/
theorem reconstitute_of_valid {slot : Slot} (valid : slot.Valid) :
    reconstitute slot.generation (RawOption.ofOption slot.current) (rawReplacement slot.replacement) =
      some slot :=
  reconstitute_some_iff.mpr ⟨by simp, by simp, rfl, valid⟩

/-- A slot that some history reaches from a new binding's slot. -/
def Reachable (slot : Slot) : Prop :=
  ∃ floor first, floor ≤ maxLong ∧ initial floor = some first ∧ Star Step first slot

/-- Every reachable slot is valid, so `reconstitute` reads it back. -/
theorem valid_of_reachable {slot : Slot} (reachable : Reachable slot) : slot.Valid := by
  obtain ⟨floor, first, long, start, history⟩ := reachable
  exact history_valid (initial_valid long start) history

/--
Every valid slot is reachable: `reconstitute` refuses exactly the values that
no sequence of transitions reaches.
-/
theorem reachable_of_valid {slot : Slot} (valid : slot.Valid) : Reachable slot := by
  obtain ⟨generation, current, replacement⟩ := slot
  obtain ⟨nonNegative, long, positive, pendingRule⟩ := valid
  simp only at nonNegative long positive pendingRule
  cases current with
  | none =>
    -- Nobody is current, so nothing is pending: the slot of a new binding.
    have free : replacement = none := Classical.byContradiction fun pending =>
      absurd rfl (pendingRule pending).1
    subst free
    exact ⟨generation, _, long, by unfold initial; rw [if_pos nonNegative], .refl _⟩
  | some session =>
    have above : 0 < generation := positive (by simp)
    -- The anonymous slot one generation below, then an ordinary activation.
    let anonymous : Slot := { generation := generation - 1, current := none, replacement := none }
    let active : Slot := { generation := generation, current := some session, replacement := none }
    have anonymousValid : anonymous.Valid :=
      ⟨by show 0 ≤ generation - 1; omega, by show generation - 1 ≤ maxLong; omega,
        fun present => absurd rfl present, fun pending => absurd rfl pending⟩
    have activated : anonymous.activate (some session) (generation - 1) = .ok active := by
      rw [activate_ok_iff anonymousValid]
      refine ⟨by simp, rfl, rfl, by show generation - 1 < maxLong; omega, ?_⟩
      show active = { generation := generation - 1 + 1, current := some session, replacement := none }
      have : generation - 1 + 1 = generation := by omega
      rw [this]
    have start : initial (generation - 1) = some anonymous := by
      unfold initial
      rw [if_pos (by omega)]
    have toActive : Star Step anonymous active := .single (.activate _ _ activated)
    cases replacement with
    | none => exact ⟨generation - 1, anonymous, by omega, start, toActive⟩
    | some ceremony =>
      have below : generation < maxLong := (pendingRule (by simp)).2
      let handoff : Handoff :=
        { ceremony, generation, predecessor := session, successor := ⟨session.n + 1⟩, expiresAt := 0 }
      have reserved : active.reserve (some handoff) =
          .ok { generation := generation, current := some session, replacement := some ceremony } := by
        rw [reserve_ok_iff]
        exact ⟨handoff, rfl, rfl, rfl, rfl, by show generation ≠ maxLong; omega, rfl⟩
      exact ⟨generation - 1, anonymous, by omega, start, .tail toActive (.reserve _ reserved)⟩

/-- G9: the valid slots are exactly the reachable ones. -/
theorem valid_iff_reachable (slot : Slot) : slot.Valid ↔ Reachable slot :=
  ⟨reachable_of_valid, valid_of_reachable⟩

end SpoonbillCore.BrowserSlot
