import SpoonbillCore.Prelude
import SpoonbillCore.Deadlines

/-!
# Invocation decisions

Model of `InvocationDecisionMachine.scala`: the exact-attempt decisions of an
invocation record. Every argument that is a reference may be missing.
-/

namespace SpoonbillCore.InvocationDecision

open Deadlines

/-- `ReservationPolicy` (declared in `OperationAuthorization.scala`). -/
inductive ReservationPolicy where
  | releaseAfterDefiniteFailure
  | consumeOnAttempt
  deriving DecidableEq, Repr

/-- `InvocationDecisionMachine.RecordState` -/
inductive RecordState where
  | missing
  | inProgress
  | unknown
  | committed
  | notCommitted
  deriving DecidableEq, Repr

/-- `InvocationDecisionMachine.Rejection` -/
inductive Rejection where
  | invalidDefinition
  | invocationConflict
  | expired
  | notPrepared
  deriving DecidableEq, Repr

/-- `InvocationDecisionMachine.Settlement` -/
inductive Settlement where
  | keepOutcome
  | recordNotCommitted
  deriving DecidableEq, Repr

/-- `definition` -/
def definition (intentMatches : Bool) (policy : Option ReservationPolicy) : Option Rejection :=
  if intentMatches = false ∨ policy ≠ some .consumeOnAttempt then some .invalidDefinition else none

/-- `exact` -/
def exact (identityMatches : Bool) : Option Rejection :=
  if identityMatches = false then some .invocationConflict else none

/-- `fresh` -/
def fresh (expiresAt now : Option Time) : Option Rejection :=
  if before now expiresAt = false then some .expired else none

/-- `executePrepared`. A missing state is `none`: it is not `InProgress`. -/
def executePrepared (state : Option RecordState) : Option Rejection :=
  match state with
  | some .inProgress => none
  | _ => some .notPrepared

/-- `settle` -/
def settle (state : Option RecordState) : Settlement :=
  match state with
  | some .committed | some .notCommitted => .keepOutcome
  | _ => .recordNotCommitted

/-! ## C1: a conditional attempt needs its exact definition -/

/-- Only a matching intent under the policy that burns on attempt is accepted. -/
theorem definition_accepts_iff (intentMatches : Bool) (policy : Option ReservationPolicy) :
    definition intentMatches policy = none ↔ intentMatches = true ∧ policy = some .consumeOnAttempt := by
  unfold definition
  split
  · rename_i refused
    constructor
    · intro h; cases h
    · rintro ⟨sameIntent, burns⟩
      rcases refused with other | other
      · rw [sameIntent] at other; cases other
      · exact absurd burns other
  · rename_i accepted
    constructor
    · intro _
      refine ⟨?_, Classical.byContradiction fun other => accepted (.inr other)⟩
      cases sameIntent : intentMatches with
      | true => rfl
      | false => exact absurd (.inl sameIntent) accepted
    · intro _; rfl

/-- Another invocation's identity is a conflict. -/
theorem exact_accepts_iff (identityMatches : Bool) : exact identityMatches = none ↔ identityMatches = true := by
  unfold exact
  cases identityMatches <;> simp

/-! ## C2: only a prepared attempt executes -/

theorem executePrepared_accepts_iff (state : Option RecordState) :
    executePrepared state = none ↔ state = some .inProgress := by
  unfold executePrepared
  split
  · exact ⟨fun _ => rfl, fun _ => rfl⟩
  · rename_i other
    constructor
    · intro h; cases h
    · intro h; exact absurd h (other)

/-! ## C3: settling never overwrites an outcome -/

/-- A recorded outcome is kept; everything else is recorded as not committed. -/
theorem settle_keeps_iff (state : Option RecordState) :
    settle state = .keepOutcome ↔ state = some .committed ∨ state = some .notCommitted := by
  unfold settle
  split
  · exact ⟨fun _ => .inl rfl, fun _ => rfl⟩
  · exact ⟨fun _ => .inr rfl, fun _ => rfl⟩
  · rename_i notCommitted notRecorded
    constructor
    · intro h; cases h
    · rintro (h | h)
      · exact absurd h notCommitted
      · exact absurd h notRecorded

/-- How a host applies a settlement to the record it read. -/
def settled (state : RecordState) : RecordState :=
  match settle (some state) with
  | .keepOutcome => state
  | .recordNotCommitted => .notCommitted

/-- After settling, the record holds an outcome. -/
theorem settled_is_outcome (state : RecordState) :
    settled state = .committed ∨ settled state = .notCommitted := by
  cases state <;> simp [settled, settle]

/-- A committed record stays committed: settling never turns a commit into a failure. -/
theorem settled_keeps_commit : settled .committed = .committed := rfl

/-- Settling twice is settling once. -/
theorem settled_idempotent (state : RecordState) : settled (settled state) = settled state := by
  cases state <;> rfl

/-! ## C4: a missing time or deadline is expired -/

/-- An attempt is fresh only strictly before its deadline, with both times present. -/
theorem fresh_accepts_iff (expiresAt now : Option Time) :
    fresh expiresAt now = none ↔ before now expiresAt = true := by
  unfold fresh
  cases before now expiresAt <;> simp

theorem fresh_missing_time (expiresAt : Option Time) : fresh expiresAt none = some .expired := by
  simp [fresh]

theorem fresh_missing_deadline (now : Option Time) : fresh none now = some .expired := by
  simp [fresh]

end SpoonbillCore.InvocationDecision
