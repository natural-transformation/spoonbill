import SpoonbillCore.Prelude

/-!
# Fresh page claim and expiry

Model of `StorageFence.scala`. The repository supplies a fresh row for the
requested key and its authoritative time at commit. Generations and times
range over all integers. The decisions use only equality and order.
-/

namespace SpoonbillCore.StorageFence

def eligible (current requested now deadline : Int) : Bool :=
  decide (0 < current ∧ current = requested ∧ 0 ≤ now ∧ 0 < deadline)

def canClaim (current requested now deadline : Int) : Bool :=
  decide (eligible current requested now deadline = true ∧ now < deadline)

def canExpire (current requested now deadline : Int) : Bool :=
  decide (eligible current requested now deadline = true ∧ deadline ≤ now)

variable {current requested now deadline : Int}

theorem claim_iff : canClaim current requested now deadline = true ↔
    (0 < current ∧ current = requested ∧ 0 ≤ now ∧ 0 < deadline) ∧ now < deadline := by
  simp only [canClaim, eligible, decide_eq_true_eq]

theorem expire_iff : canExpire current requested now deadline = true ↔
    (0 < current ∧ current = requested ∧ 0 ≤ now ∧ 0 < deadline) ∧ deadline ≤ now := by
  simp only [canExpire, eligible, decide_eq_true_eq]

theorem stale_generation (stale : current ≠ requested) :
    canClaim current requested now deadline = false ∧
    canExpire current requested now deadline = false := by
  simp [canClaim, canExpire, eligible, stale]

theorem exclusive (claim : canClaim current requested now deadline = true)
    (expiry : canExpire current requested now deadline = true) : False :=
  (Int.not_lt_of_ge (expire_iff.mp expiry).2) (claim_iff.mp claim).2

theorem exhaustive (valid : eligible current requested now deadline = true) :
    canClaim current requested now deadline = true ∨ canExpire current requested now deadline = true := by
  simp only [canClaim, canExpire, decide_eq_true_eq, valid, true_and]
  omega

theorem at_deadline (gen : 0 < current) (positive : 0 < deadline) :
    canClaim current current deadline deadline = false ∧
    canExpire current current deadline deadline = true := by
  simp [canClaim, canExpire, eligible, gen, positive, Int.le_of_lt positive]

theorem expiry_persists {later : Int} (expiry : canExpire current requested now deadline = true)
    (order : now ≤ later) : canExpire current requested later deadline = true := by
  obtain ⟨⟨gen, same, time, positive⟩, due⟩ := expire_iff.mp expiry
  exact expire_iff.mpr ⟨⟨gen, same, Int.le_trans time order, positive⟩, Int.le_trans due order⟩

end SpoonbillCore.StorageFence
