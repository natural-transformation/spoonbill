import SpoonbillCore.BrowserSlot.Invariants

/-!
# Browser slot: what a reservation fences

A slot keeps the ceremony id of its reservation and nothing else of it. At
activation it compares three values with the reservation that was reserved:
the ceremony, the captured generation and the predecessor. It reads the
successor and the deadline from the reservation that is presented.

So the slot alone does not decide which successor activates. That is the
provider's part: it keeps one reservation for a ceremony and presents that
one. `BrowserReplacement.prepare_once` shows that a stored ceremony prepares
no second reservation.
-/

namespace SpoonbillCore.BrowserSlot

open Deadlines
open Slot

/--
G5: after a reservation, the slot activates exactly the handoffs that name the
pending ceremony, the captured generation and the predecessor, each for a
successor other than the predecessor and before its own deadline.
-/
theorem reserved_activates_iff {slot reserved result : Slot} {first presented : Handoff}
    {now : Option Time} (valid : slot.Valid) (ok : slot.reserve (some first) = .ok reserved) :
    reserved.activateReplacement (some presented) now = .ok result ↔
      presented.ceremony = first.ceremony ∧ presented.generation = first.generation ∧
        presented.predecessor = first.predecessor ∧ presented.successor ≠ presented.predecessor ∧
        before now (some presented.expiresAt) = true ∧
        result =
          { generation := first.generation + 1, current := some presented.successor,
            replacement := none } := by
  have reservedValid := (Step.reserve _ ok).valid valid
  obtain ⟨_, same, _, generation, current, _, rfl⟩ := reserve_ok_iff.mp ok
  cases same
  have below : slot.generation < maxLong := (reservedValid.2.2.2 (by simp)).2
  unfold activateReplacement
  simp only
  rw [activateReplacementFields_ok_iff reservedValid]
  simp only [usable_raw]
  constructor
  · rintro ⟨live, _, differ, _, ceremony, expected, _, predecessor, _, rfl⟩
    refine ⟨(Option.some.inj ceremony).symm, by omega, ?_, fun equal => differ (by rw [equal]), live, ?_⟩
    · rw [current] at predecessor
      exact (Option.some.inj predecessor).symm
    · rw [generation]
  · rintro ⟨ceremony, expected, predecessor, differ, live, rfl⟩
    refine ⟨live, by simp, fun equal => differ (Option.some.inj equal), by simp, by rw [ceremony],
      by omega, by simp, ?_, below, ?_⟩
    · rw [current, predecessor]
    · rw [generation]

/--
G5, across reservation and activation. When the handoff that is presented for
the pending ceremony is the one that was reserved, the slot activates the
reserved successor, before the reserved deadline.
-/
theorem reserved_successor_activates {slot reserved result : Slot} {first presented : Handoff}
    {now : Option Time} (valid : slot.Valid) (reserve : slot.reserve (some first) = .ok reserved)
    (one : presented.ceremony = first.ceremony → presented = first)
    (activate : reserved.activateReplacement (some presented) now = .ok result) :
    result.current = some first.successor ∧ before now (some first.expiresAt) = true := by
  obtain ⟨ceremony, _, _, _, live, rfl⟩ := (reserved_activates_iff valid reserve).mp activate
  cases one ceremony
  exact ⟨rfl, live⟩

end SpoonbillCore.BrowserSlot
