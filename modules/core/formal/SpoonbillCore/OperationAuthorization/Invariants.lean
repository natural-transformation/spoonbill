import SpoonbillCore.OperationAuthorization.Decisions

/-!
# Operation authorization: invariants

What holds for a grant after every decision and along every history: its
identity, its holder, and its two final states.
-/

namespace SpoonbillCore.OperationAuthorization

open Deadlines
open InvocationDecision (ReservationPolicy)
open Grant

/-! ## Steps and histories -/

/-- One successful decision on a grant. A revocation always succeeds. -/
inductive Step : Grant → Grant → Prop where
  | reserve {grant result : Grant} (presented : Option Binding) (invocationId : Option Uuid)
      (now : Option Time) (decision : Decision) :
      grant.reserve presented invocationId now = .ok (result, decision) → Step grant result
  | commit {grant result : Grant} (invocationId : Option Uuid) :
      grant.commit invocationId = .ok result → Step grant result
  | markUnknown {grant result : Grant} (invocationId : Option Uuid) :
      grant.markUnknown invocationId = .ok result → Step grant result
  | release {grant result : Grant} (invocationId : Option Uuid) (now : Option Time) :
      grant.release invocationId now = .ok result → Step grant result
  | reconcileNotCommitted {grant result : Grant} (invocationId : Option Uuid) (now : Option Time) :
      grant.reconcileNotCommitted invocationId now = .ok result → Step grant result
  | revoke (grant : Grant) : Step grant grant.revoke

/-! ## D2: a grant keeps its identity, D1: and stays valid -/

theorem revoke_identity (grant : Grant) :
    grant.revoke.id = grant.id ∧ grant.revoke.binding = grant.binding ∧
      grant.revoke.expiresAt = grant.expiresAt ∧ grant.revoke.policy = grant.policy := by
  unfold revoke
  split <;> exact ⟨rfl, rfl, rfl, rfl⟩

/-- No decision changes the id, the binding, the expiry or the policy. -/
theorem Step.identity {grant result : Grant} (step : Step grant result) :
    result.id = grant.id ∧ result.binding = grant.binding ∧ result.expiresAt = grant.expiresAt ∧
      result.policy = grant.policy := by
  cases step with
  | reserve presented invocationId now decision ok => exact reserve_identity ok
  | commit invocationId ok =>
    obtain ⟨_, _, _, rfl⟩ := commit_ok_iff.mp ok
    exact ⟨rfl, rfl, rfl, rfl⟩
  | markUnknown invocationId ok =>
    obtain ⟨_, _, _, _, rfl⟩ := markUnknown_ok_iff.mp ok
    exact ⟨rfl, rfl, rfl, rfl⟩
  | release invocationId now ok =>
    obtain ⟨_, _, _, _, rfl⟩ := release_ok_iff.mp ok
    exact afterDefiniteFailure_identity _ _ _
  | reconcileNotCommitted invocationId now ok =>
    obtain ⟨_, _, _, _, rfl⟩ := reconcile_ok_iff.mp ok
    exact afterDefiniteFailure_identity _ _ _
  | revoke => exact revoke_identity _

theorem history_identity {grant result : Grant} (history : Star Step grant result) :
    result.id = grant.id ∧ result.binding = grant.binding ∧ result.expiresAt = grant.expiresAt ∧
      result.policy = grant.policy := by
  induction history with
  | refl => exact ⟨rfl, rfl, rfl, rfl⟩
  | tail _ last ih =>
    obtain ⟨id, binding, expiresAt, policy⟩ := last.identity
    exact ⟨id.trans ih.1, binding.trans ih.2.1, expiresAt.trans ih.2.2.1, policy.trans ih.2.2.2⟩

/-- D1: a decision on a valid grant gives a valid grant, so its constructor never refuses it. -/
theorem Step.valid {grant result : Grant} (valid : grant.Valid) (step : Step grant result) : result.Valid := by
  unfold Grant.Valid at *
  rw [step.identity.2.1]
  exact valid

/-- A definition matches exactly when its id, binding, expiry and policy are the grant's. -/
theorem matchesDefinition_iff {grant : Grant} {definition : Option Definition} :
    grant.matchesDefinition definition = true ↔
      ∃ present, definition = some present ∧ present.id = some grant.id ∧
        present.binding = some grant.binding ∧ present.expiresAt = some grant.expiresAt ∧
        present.policy = some grant.policy := by
  unfold matchesDefinition
  cases definition with
  | none => simp
  | some present => simp

/-- A grant matches the definition it was issued from for as long as it exists. -/
theorem history_matchesDefinition {grant result : Grant} (history : Star Step grant result)
    (definition : Option Definition) :
    result.matchesDefinition definition = grant.matchesDefinition definition := by
  obtain ⟨id, binding, expiresAt, policy⟩ := history_identity history
  unfold matchesDefinition
  rw [id, binding, expiresAt, policy]

/-! ## D3 and D10: one holder at a time -/

/-- While an invocation holds the grant, no reservation is `Acquired`. -/
theorem held_never_acquired {grant result : Grant} {presented : Option Binding}
    {invocationId : Option Uuid} {now : Option Time} (held : grant.owner ≠ none) :
    grant.reserve presented invocationId now ≠ .ok (result, .acquired) := by
  intro ok
  obtain ⟨_, _, _, available, _⟩ := acquired_iff.mp ok
  rw [Grant.owner, available] at held
  exact held rfl

/-- An acquired grant is held by the invocation that reserved it. -/
theorem acquired_owner {grant result : Grant} {presented : Option Binding} {invocationId : Option Uuid}
    {now : Option Time} (ok : grant.reserve presented invocationId now = .ok (result, .acquired)) :
    result.owner = invocationId := by
  obtain ⟨invocation, rfl, _, _, _, rfl⟩ := acquired_iff.mp ok
  rfl

/-- The holder changes only by leaving: a step keeps the holder or leaves the grant without one. -/
theorem Step.owner {grant result : Grant} {holder : Uuid} (step : Step grant result)
    (held : grant.owner = some holder) : result.owner = some holder ∨ result.owner = none := by
  cases step with
  | reserve presented invocationId now decision ok =>
    by_cases acquired : decision = .acquired
    · subst acquired
      exact absurd ok (held_never_acquired (by rw [held]; simp))
    · obtain ⟨_, _, _, rfl, _⟩ := (retry_iff acquired).mp ok
      exact .inl held
  | commit invocationId ok =>
    obtain ⟨invocation, _, same, rfl⟩ := commit_ok_iff.mp ok
    rw [held] at same
    cases same
    exact .inl rfl
  | markUnknown invocationId ok =>
    obtain ⟨invocation, invalidated, _, state, rfl⟩ := markUnknown_ok_iff.mp ok
    rcases state with state | state <;>
      · rw [Grant.owner, state] at held
        cases held
        exact .inl rfl
  | release invocationId now ok =>
    obtain ⟨_, invalidated, _, _, rfl⟩ := release_ok_iff.mp ok
    exact .inr (afterDefiniteFailure_owner _ _ _)
  | reconcileNotCommitted invocationId now ok =>
    obtain ⟨_, invalidated, _, _, rfl⟩ := reconcile_ok_iff.mp ok
    exact .inr (afterDefiniteFailure_owner _ _ _)
  | revoke =>
    left
    obtain ⟨id, binding, expiresAt, policy, state⟩ := grant
    cases state <;> simp_all [Grant.owner, Grant.revoke]

/-- D11: while one invocation holds the grant, every decision refuses another invocation. -/
theorem non_holder_refused {grant : Grant} {holder invocation : Uuid} (held : grant.owner = some holder)
    (other : invocation ≠ holder) (presented : Option Binding) (now : Option Time) :
    (∀ result, grant.reserve presented (some invocation) now ≠ .ok result) ∧
      (∀ result, grant.commit (some invocation) ≠ .ok result) ∧
      (∀ result, grant.markUnknown (some invocation) ≠ .ok result) ∧
      (∀ result, grant.release (some invocation) now ≠ .ok result) ∧
      (∀ result, grant.reconcileNotCommitted (some invocation) now ≠ .ok result) := by
  refine ⟨?_, ?_, ?_, ?_, ?_⟩
  · rintro ⟨result, decision⟩ ok
    by_cases acquired : decision = .acquired
    · subst acquired
      exact held_never_acquired (by rw [held]; simp) ok
    · obtain ⟨same, sameId, _, _, states⟩ := (retry_iff acquired).mp ok
      cases sameId
      rcases states with ⟨_, state, _⟩ | ⟨_, state, _⟩ | ⟨state, _⟩ <;>
        · rw [Grant.owner, state] at held
          cases held
          exact other rfl
  · intro result ok
    obtain ⟨same, sameId, owner, _⟩ := commit_ok_iff.mp ok
    cases sameId
    rw [held] at owner
    cases owner
    exact other rfl
  · intro result ok
    obtain ⟨same, _, sameId, state, _⟩ := markUnknown_ok_iff.mp ok
    cases sameId
    rcases state with state | state <;>
      · rw [Grant.owner, state] at held
        cases held
        exact other rfl
  · intro result ok
    obtain ⟨same, _, sameId, state, _⟩ := release_ok_iff.mp ok
    cases sameId
    rw [Grant.owner, state] at held
    cases held
    exact other rfl
  · intro result ok
    obtain ⟨same, _, sameId, state, _⟩ := reconcile_ok_iff.mp ok
    cases sameId
    rw [Grant.owner, state] at held
    cases held
    exact other rfl

/-! ## D5 and D6: a committed or invalidated grant is final -/

/-- A committed grant stays committed by the same invocation. -/
theorem Step.committed_final {grant result : Grant} {holder : Uuid} (step : Step grant result)
    (committed : grant.state = .committed holder) : result.state = .committed holder := by
  cases step with
  | reserve presented invocationId now decision ok =>
    by_cases acquired : decision = .acquired
    · subst acquired
      obtain ⟨_, _, _, available, _⟩ := acquired_iff.mp ok
      rw [committed] at available
      cases available
    · obtain ⟨_, _, _, rfl, _⟩ := (retry_iff acquired).mp ok
      exact committed
  | commit invocationId ok =>
    obtain ⟨invocation, _, same, rfl⟩ := commit_ok_iff.mp ok
    rw [Grant.owner, committed] at same
    cases same
    rfl
  | markUnknown invocationId ok =>
    obtain ⟨_, _, _, state, _⟩ := markUnknown_ok_iff.mp ok
    rw [committed] at state
    rcases state with state | state <;> cases state
  | release invocationId now ok =>
    obtain ⟨_, _, _, state, _⟩ := release_ok_iff.mp ok
    rw [committed] at state
    cases state
  | reconcileNotCommitted invocationId now ok =>
    obtain ⟨_, _, _, state, _⟩ := reconcile_ok_iff.mp ok
    rw [committed] at state
    cases state
  | revoke =>
    unfold Grant.revoke
    rw [committed]
    exact committed

/-- An invalidated grant stays invalidated for the same reason. -/
theorem Step.invalidated_final {grant result : Grant} {reason : Invalidation} (step : Step grant result)
    (invalidated : grant.state = .invalidated reason) : result.state = .invalidated reason := by
  cases step with
  | reserve presented invocationId now decision ok =>
    by_cases acquired : decision = .acquired
    · subst acquired
      obtain ⟨_, _, _, available, _⟩ := acquired_iff.mp ok
      rw [invalidated] at available
      cases available
    · obtain ⟨_, _, _, rfl, _⟩ := (retry_iff acquired).mp ok
      exact invalidated
  | commit invocationId ok =>
    obtain ⟨invocation, _, same, _⟩ := commit_ok_iff.mp ok
    rw [Grant.owner, invalidated] at same
    cases same
  | markUnknown invocationId ok =>
    obtain ⟨_, _, _, state, _⟩ := markUnknown_ok_iff.mp ok
    rw [invalidated] at state
    rcases state with state | state <;> cases state
  | release invocationId now ok =>
    obtain ⟨_, _, _, state, _⟩ := release_ok_iff.mp ok
    rw [invalidated] at state
    cases state
  | reconcileNotCommitted invocationId now ok =>
    obtain ⟨_, _, _, state, _⟩ := reconcile_ok_iff.mp ok
    rw [invalidated] at state
    cases state
  | revoke =>
    unfold Grant.revoke
    rw [invalidated]
    exact invalidated

theorem history_committed_final {grant result : Grant} {holder : Uuid} (history : Star Step grant result)
    (committed : grant.state = .committed holder) : result.state = .committed holder :=
  history.keeps (P := fun grant => grant.state = .committed holder)
    (fun _ _ step state => step.committed_final state) committed

theorem history_invalidated_final {grant result : Grant} {reason : Invalidation}
    (history : Star Step grant result) (invalidated : grant.state = .invalidated reason) :
    result.state = .invalidated reason :=
  history.keeps (P := fun grant => grant.state = .invalidated reason)
    (fun _ _ step state => step.invalidated_final state) invalidated

end SpoonbillCore.OperationAuthorization
