import SpoonbillCore.OperationAuthorization.Invariants

/-!
# Operation authorization: spent grants

A revoked, expired or burned grant never admits a new execution, and a grant
is issued, burned and read back by its definition.
-/

namespace SpoonbillCore.OperationAuthorization

open Deadlines
open InvocationDecision (ReservationPolicy)
open Grant

/-! ## D7 and D9: a spent grant never admits a new execution -/

/--
A grant that can never be acquired again: committed, invalidated, or held
with an invalidation mark or under the policy that burns on attempt.
-/
def Spent (grant : Grant) : Prop :=
  match grant.state with
  | .available => False
  | .reserved _ invalidated => invalidated ≠ none ∨ grant.policy = .consumeOnAttempt
  | .unknown _ invalidated => invalidated ≠ none ∨ grant.policy = .consumeOnAttempt
  | .committed _ => True
  | .invalidated _ => True

/-- A definite failure of a spent holder leaves the grant invalidated. -/
private theorem afterDefiniteFailure_spent {grant : Grant} {invalidated : Option Invalidation}
    (now : Option Time) (spent : invalidated ≠ none ∨ grant.policy = .consumeOnAttempt) :
    Spent (grant.afterDefiniteFailure invalidated now) := by
  have ended : ∃ reason, (grant.afterDefiniteFailure invalidated now).state = .invalidated reason := by
    rw [afterDefiniteFailure_state]
    cases invalidated with
    | some reason => exact ⟨reason, rfl⟩
    | none =>
      rcases spent with marked | burns
      · exact absurd rfl marked
      · by_cases late : before now (some grant.expiresAt) = false
        · exact ⟨.expired, by simp [late]⟩
        · exact ⟨.burned, by simp [late, burns]⟩
  obtain ⟨reason, state⟩ := ended
  simp [Spent, state]

/-- Every decision keeps a spent grant spent. -/
theorem Step.spent {grant result : Grant} (step : Step grant result) (spent : Spent grant) :
    Spent result := by
  cases step with
  | reserve presented invocationId now decision ok =>
    by_cases acquired : decision = .acquired
    · subst acquired
      obtain ⟨_, _, _, available, _⟩ := acquired_iff.mp ok
      unfold Spent at spent
      rw [available] at spent
      exact spent.elim
    · obtain ⟨_, _, _, rfl, _⟩ := (retry_iff acquired).mp ok
      exact spent
  | commit invocationId ok =>
    obtain ⟨_, _, _, rfl⟩ := commit_ok_iff.mp ok
    simp [Spent]
  | markUnknown invocationId ok =>
    obtain ⟨_, _, _, state, rfl⟩ := markUnknown_ok_iff.mp ok
    unfold Spent at spent ⊢
    rcases state with state | state <;>
      · rw [state] at spent
        exact spent
  | release invocationId now ok =>
    obtain ⟨_, _, _, state, rfl⟩ := release_ok_iff.mp ok
    unfold Spent at spent
    rw [state] at spent
    exact afterDefiniteFailure_spent now spent
  | reconcileNotCommitted invocationId now ok =>
    obtain ⟨_, _, _, state, rfl⟩ := reconcile_ok_iff.mp ok
    unfold Spent at spent
    rw [state] at spent
    exact afterDefiniteFailure_spent now spent
  | revoke =>
    obtain ⟨id, binding, expiresAt, policy, state⟩ := grant
    cases state <;> simp_all [Spent, Grant.revoke]

theorem history_spent {grant result : Grant} (history : Star Step grant result) (spent : Spent grant) :
    Spent result :=
  history.keeps (fun _ _ step spent => step.spent spent) spent

/-- A spent grant is never acquired. -/
theorem spent_never_acquired {grant result : Grant} {presented : Option Binding}
    {invocationId : Option Uuid} {now : Option Time} (spent : Spent grant) :
    grant.reserve presented invocationId now ≠ .ok (result, .acquired) := by
  intro ok
  obtain ⟨_, _, _, available, _⟩ := acquired_iff.mp ok
  unfold Spent at spent
  rw [available] at spent
  exact spent

/-- A revoked grant is spent, whatever its state was. -/
theorem revoke_spent (grant : Grant) : Spent grant.revoke := by
  obtain ⟨id, binding, expiresAt, policy, state⟩ := grant
  cases state <;> simp [Spent, revoke]

/-- D7: after a revocation no reservation is ever `Acquired` again. -/
theorem revoked_never_acquired {grant later result : Grant} {presented : Option Binding}
    {invocationId : Option Uuid} {now : Option Time} (history : Star Step grant.revoke later) :
    later.reserve presented invocationId now ≠ .ok (result, .acquired) :=
  spent_never_acquired (history_spent history (revoke_spent grant))

/-- D9: a grant that burns on attempt is acquired at most once in its whole history. -/
theorem consume_on_attempt_acquired_once {grant first later result : Grant}
    {presented again : Option Binding} {invocationId other : Option Uuid} {now afterwards : Option Time}
    (burns : grant.policy = .consumeOnAttempt)
    (acquired : grant.reserve presented invocationId now = .ok (first, .acquired))
    (history : Star Step first later) :
    later.reserve again other afterwards ≠ .ok (result, .acquired) := by
  apply spent_never_acquired
  apply history_spent history
  obtain ⟨_, _, _, _, _, rfl⟩ := acquired_iff.mp acquired
  exact .inr burns

/-! ## D8: a definite failure never revives an expired or revoked grant -/

/-- A release or a reconciliation at or after the expiry, or at a missing time, invalidates the grant. -/
theorem definite_failure_after_expiry {grant : Grant} {invalidated : Option Invalidation}
    {now : Option Time} (late : before now (some grant.expiresAt) = false) :
    ∃ reason, (grant.afterDefiniteFailure invalidated now).state = .invalidated reason := by
  rw [afterDefiniteFailure_state]
  cases invalidated with
  | some reason => exact ⟨reason, rfl⟩
  | none => exact ⟨.expired, by simp [late]⟩

/-- An invalidation mark survives a definite failure: a revoked grant is never available again. -/
theorem definite_failure_keeps_mark (grant : Grant) (reason : Invalidation) (now : Option Time) :
    (grant.afterDefiniteFailure (some reason) now).state = .invalidated reason := by
  rw [afterDefiniteFailure_state]

/-! ## D16: grants by definition -/

theorem reconstitute_some_iff {id : Option Uuid} {binding : Option Binding} {expiresAt : Option Time}
    {policy : Option ReservationPolicy} {state : Option RawState} {grant : Grant} :
    reconstitute id binding expiresAt policy state = some grant ↔
      id = some grant.id ∧ binding = some grant.binding ∧ expiresAt = some grant.expiresAt ∧
        policy = some grant.policy ∧ RawState.clean state = some grant.state ∧ grant.Valid := by
  unfold reconstitute
  split
  · rename_i cleanId cleanBinding cleanExpiry cleanPolicy cleanState stateEq
    split
    · rename_i complete
      constructor
      · intro h
        cases h
        exact ⟨rfl, rfl, rfl, rfl, stateEq, complete⟩
      · rintro ⟨sameId, sameBinding, sameExpiry, samePolicy, sameState, _⟩
        rw [stateEq] at sameState
        cases sameId
        cases sameBinding
        cases sameExpiry
        cases samePolicy
        cases sameState
        rfl
    · rename_i incomplete
      constructor
      · intro h; cases h
      · rintro ⟨_, sameBinding, _, _, _, valid⟩
        cases sameBinding
        exact absurd valid incomplete
  · rename_i missing
    constructor
    · intro h; cases h
    · rintro ⟨sameId, sameBinding, sameExpiry, samePolicy, sameState, _⟩
      exact absurd sameState (missing _ _ _ _ _ sameId sameBinding sameExpiry samePolicy)

/-- Every valid grant reads back as itself: the decisions handle every state the type allows. -/
theorem reconstitute_of_valid {grant : Grant} (valid : grant.Valid) :
    reconstitute (some grant.id) (some grant.binding) (some grant.expiresAt) (some grant.policy)
      (some grant.state.raw) = some grant :=
  reconstitute_some_iff.mpr ⟨rfl, rfl, rfl, rfl, by simp, valid⟩

/-- A newly issued grant is available and matches its definition. -/
theorem create_some {definition : Definition} {grant : Grant} (ok : create (some definition) = some grant) :
    grant.state = .available ∧ grant.Valid ∧ grant.matchesDefinition (some definition) = true := by
  unfold create at ok
  obtain ⟨id, binding, expiresAt, policy, state, valid⟩ := reconstitute_some_iff.mp ok
  simp [RawState.clean] at state
  refine ⟨state.symm, valid, ?_⟩
  simp [matchesDefinition, id, binding, expiresAt, policy]

/--
A conditional grant that is burned before it was prepared exists only under
the policy that burns on attempt, and is invalidated: it never admits an attempt.
-/
theorem burnedConditional_some {definition : Option Definition} {grant : Grant}
    (ok : burnedConditional definition = some grant) :
    grant.state = .invalidated .burned ∧ grant.policy = .consumeOnAttempt ∧ grant.Valid ∧ Spent grant := by
  unfold burnedConditional at ok
  cases definition with
  | none => cases ok
  | some definition =>
    simp only at ok
    split at ok
    · rename_i burns
      obtain ⟨_, _, _, policy, state, valid⟩ := reconstitute_some_iff.mp ok
      simp [RawState.clean] at state
      rw [burns] at policy
      exact ⟨state.symm, (Option.some.inj policy).symm, valid, by simp [Spent, ← state]⟩
    · cases ok

end SpoonbillCore.OperationAuthorization
