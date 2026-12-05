import SpoonbillCore.OperationAuthorization

/-!
# Operation authorization: what each decision does

For each decision of `OperationAuthorization.lean`: the exact condition under
which it succeeds, and what it then returns.
-/

namespace SpoonbillCore.OperationAuthorization

open Deadlines
open InvocationDecision (ReservationPolicy)
open Grant

/-! ## D1: what a grant holds -/

/--
A valid grant has a complete binding: its subject, realm, session, purpose
and resource scope are present, and its security generation is not negative.
-/
theorem valid_binding {grant : Grant} (valid : grant.Valid) :
    grant.binding.subjectId ≠ none ∧ grant.binding.realmId ≠ none ∧ grant.binding.sessionId ≠ none ∧
      0 ≤ grant.binding.securityGeneration ∧ grant.binding.purpose ≠ none ∧
      grant.binding.resourceScope ≠ none :=
  valid

/-! ## What each decision does -/

/-- D12: every decision that takes an invocation id refuses a missing one first, whatever the state. -/
theorem missing_invocation_refused (grant : Grant) (presented : Option Binding) (now : Option Time) :
    grant.reserve presented none now = .error .missingInvocation ∧
      grant.commit none = .error .missingInvocation ∧
      grant.markUnknown none = .error .missingInvocation ∧
      grant.release none now = .error .missingInvocation ∧
      grant.reconcileNotCommitted none now = .error .missingInvocation :=
  ⟨rfl, rfl, rfl, rfl, rfl⟩

/--
D4: a reservation is `Acquired` only for the grant's binding, a present
invocation, an available grant and a time strictly before the expiry. It then
names that invocation as the holder.
-/
theorem acquired_iff {grant result : Grant} {presented : Option Binding} {invocationId : Option Uuid}
    {now : Option Time} :
    grant.reserve presented invocationId now = .ok (result, .acquired) ↔
      ∃ invocation, invocationId = some invocation ∧ presented = some grant.binding ∧
        grant.state = .available ∧ before now (some grant.expiresAt) = true ∧
        result = { grant with state := .reserved invocation none } := by
  obtain ⟨id, binding, expiresAt, policy, state⟩ := grant
  cases invocationId with
  | none => simp [reserve]
  | some invocation =>
    by_cases same : presented = some binding
    · cases state <;> simp [reserve, retry, same]
      · cases before now (some expiresAt) <;> simp
        exact eq_comm
      all_goals
        intro h
        split at h <;> simp at h
    · simp [reserve, same]

/-- D15: every other successful reservation is a retry of the holder: it changes nothing. -/
theorem retry_iff {grant result : Grant} {presented : Option Binding} {invocationId : Option Uuid}
    {now : Option Time} {decision : Decision} (notAcquired : decision ≠ .acquired) :
    grant.reserve presented invocationId now = .ok (result, decision) ↔
      ∃ invocation, invocationId = some invocation ∧ presented = some grant.binding ∧ result = grant ∧
        ((∃ invalidated, grant.state = .reserved invocation invalidated ∧ decision = .inProgress) ∨
          (∃ invalidated, grant.state = .unknown invocation invalidated ∧ decision = .unknown) ∨
          (grant.state = .committed invocation ∧ decision = .committed)) := by
  obtain ⟨id, binding, expiresAt, policy, state⟩ := grant
  cases invocationId with
  | none => simp [reserve]
  | some invocation =>
    by_cases same : presented = some binding
    · cases state <;> simp [reserve, retry, same]
      · cases before now (some expiresAt) <;> simp
        intro _ h
        exact absurd h.symm notAcquired
      all_goals
        constructor
        · intro h
          split at h
          · rename_i sameOwner
            simp at h
            subst sameOwner
            simp [h.1.symm, h.2.symm]
          · simp at h
        · rintro ⟨rfl, sameOwner, rfl⟩
          simp [sameOwner]
    · simp [reserve, same]

/-- A successful reservation never changes who the grant is for or when it ends. -/
theorem reserve_identity {grant result : Grant} {presented : Option Binding} {invocationId : Option Uuid}
    {now : Option Time} {decision : Decision}
    (ok : grant.reserve presented invocationId now = .ok (result, decision)) :
    result.id = grant.id ∧ result.binding = grant.binding ∧ result.expiresAt = grant.expiresAt ∧
      result.policy = grant.policy := by
  by_cases acquired : decision = .acquired
  · subst acquired
    obtain ⟨_, _, _, _, _, rfl⟩ := acquired_iff.mp ok
    exact ⟨rfl, rfl, rfl, rfl⟩
  · obtain ⟨_, _, _, rfl, _⟩ := (retry_iff acquired).mp ok
    exact ⟨rfl, rfl, rfl, rfl⟩

/-- D13: the holder's commit is recorded from `Reserved` and `Unknown`, also after an invalidation. -/
theorem commit_ok_iff {grant result : Grant} {invocationId : Option Uuid} :
    grant.commit invocationId = .ok result ↔
      ∃ invocation, invocationId = some invocation ∧ grant.owner = some invocation ∧
        result = { grant with state := .committed invocation } := by
  obtain ⟨id, binding, expiresAt, policy, state⟩ := grant
  cases invocationId with
  | none => simp [commit]
  | some invocation =>
    cases state <;> simp [commit, owned, Grant.owner]
    all_goals
      constructor
      · intro h
        split at h
        · rename_i sameOwner
          simp [Except.map] at h
          subst sameOwner
          exact ⟨rfl, h.symm⟩
        · simp [Except.map] at h
      · rintro ⟨rfl, rfl⟩
        simp [Except.map]

/-- Only the holder of a reserved grant marks it unknown; the invalidation mark stays. -/
theorem markUnknown_ok_iff {grant result : Grant} {invocationId : Option Uuid} :
    grant.markUnknown invocationId = .ok result ↔
      ∃ invocation invalidated, invocationId = some invocation ∧
        (grant.state = .reserved invocation invalidated ∨ grant.state = .unknown invocation invalidated) ∧
        result = { grant with state := .unknown invocation invalidated } := by
  obtain ⟨id, binding, expiresAt, policy, state⟩ := grant
  cases invocationId with
  | none => simp [markUnknown]
  | some invocation =>
    cases state <;> simp [markUnknown, owned]
    all_goals
      constructor
      · intro h
        split at h
        · rename_i sameOwner
          simp [Except.map] at h
          subst sameOwner
          exact ⟨_, ⟨rfl, rfl⟩, h.symm⟩
        · simp [Except.map] at h
      · rintro ⟨_, ⟨rfl, rfl⟩, rfl⟩
        simp [Except.map]

/-- D14: only the holder of a reserved grant releases it. An unknown outcome is never released. -/
theorem release_ok_iff {grant result : Grant} {invocationId : Option Uuid} {now : Option Time} :
    grant.release invocationId now = .ok result ↔
      ∃ invocation invalidated, invocationId = some invocation ∧
        grant.state = .reserved invocation invalidated ∧
        result = grant.afterDefiniteFailure invalidated now := by
  obtain ⟨id, binding, expiresAt, policy, state⟩ := grant
  cases invocationId with
  | none => simp [release]
  | some invocation =>
    cases state <;> simp [release, owned]
    constructor
    · intro h
      split at h
      · rename_i sameOwner
        simp [Except.map] at h
        subst sameOwner
        exact ⟨_, ⟨rfl, rfl⟩, h.symm⟩
      · simp [Except.map] at h
    · rintro ⟨_, ⟨rfl, rfl⟩, rfl⟩
      simp [Except.map]

/-- D14: only the holder of an unknown outcome reconciles it as not committed. -/
theorem reconcile_ok_iff {grant result : Grant} {invocationId : Option Uuid} {now : Option Time} :
    grant.reconcileNotCommitted invocationId now = .ok result ↔
      ∃ invocation invalidated, invocationId = some invocation ∧
        grant.state = .unknown invocation invalidated ∧
        result = grant.afterDefiniteFailure invalidated now := by
  obtain ⟨id, binding, expiresAt, policy, state⟩ := grant
  cases invocationId with
  | none => simp [reconcileNotCommitted]
  | some invocation =>
    cases state <;> simp [reconcileNotCommitted, owned]
    constructor
    · intro h
      split at h
      · rename_i sameOwner
        simp [Except.map] at h
        subst sameOwner
        exact ⟨_, ⟨rfl, rfl⟩, h.symm⟩
      · simp [Except.map] at h
    · rintro ⟨_, ⟨rfl, rfl⟩, rfl⟩
      simp [Except.map]

/--
D8: what a definite failure leaves. The grant is available again only when
nothing invalidated it, the time is strictly before the expiry and the policy
releases; otherwise it is invalidated for good.
-/
theorem afterDefiniteFailure_state (grant : Grant) (invalidated : Option Invalidation) (now : Option Time) :
    (grant.afterDefiniteFailure invalidated now).state =
      match invalidated with
      | some reason => .invalidated reason
      | none =>
        if before now (some grant.expiresAt) = false then .invalidated .expired
        else if grant.policy = .consumeOnAttempt then .invalidated .burned
        else .available := by
  unfold afterDefiniteFailure
  cases invalidated with
  | some reason => simp [Option.orElse]
  | none =>
    cases before now (some grant.expiresAt) <;> simp [Option.orElse]
    split <;> simp_all

theorem afterDefiniteFailure_identity (grant : Grant) (invalidated : Option Invalidation)
    (now : Option Time) :
    let result := grant.afterDefiniteFailure invalidated now
    result.id = grant.id ∧ result.binding = grant.binding ∧ result.expiresAt = grant.expiresAt ∧
      result.policy = grant.policy := by
  unfold afterDefiniteFailure
  simp only
  split <;> exact ⟨rfl, rfl, rfl, rfl⟩

/-- After a definite failure no invocation holds the grant. -/
theorem afterDefiniteFailure_owner (grant : Grant) (invalidated : Option Invalidation)
    (now : Option Time) : (grant.afterDefiniteFailure invalidated now).owner = none := by
  unfold afterDefiniteFailure
  simp only
  split <;> rfl

end SpoonbillCore.OperationAuthorization
