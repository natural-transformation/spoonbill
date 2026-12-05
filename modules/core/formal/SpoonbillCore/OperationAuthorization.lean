import SpoonbillCore.Prelude
import SpoonbillCore.Deadlines
import SpoonbillCore.InvocationDecision

/-!
# Operation authorization

Model of `OperationAuthorization.scala`: a grant for one operation, the
invocation that holds it, and how the grant ends.

The grant's state is a checked value: `Reserved`, `Unknown` and `Committed`
name a present invocation, and an invalidation has a reason. The model's
`State` has no `Option` there, so the type checker shows that no transition
stores a missing id. `reconstitute` reads a `RawState`, in which each of them
may be missing.
-/

namespace SpoonbillCore.OperationAuthorization

open Deadlines
open InvocationDecision (ReservationPolicy)

/-- `OperationBinding` as the JVM passes it: an id may be missing, the generation is any `Long`. -/
structure Binding where
  subjectId : Option Uuid
  realmId : Option Uuid
  sessionId : Option Uuid
  securityGeneration : Int
  purpose : Option Uuid
  resourceScope : Option Uuid
  deriving DecidableEq, Repr

/-- `OperationAuthorization.complete(binding)`, for a binding that is present. -/
def Binding.Complete (binding : Binding) : Prop :=
  binding.subjectId ≠ none ∧ binding.realmId ≠ none ∧ binding.sessionId ≠ none ∧
    0 ≤ binding.securityGeneration ∧ binding.purpose ≠ none ∧ binding.resourceScope ≠ none

instance (binding : Binding) : Decidable binding.Complete := by unfold Binding.Complete; infer_instance

/-- `GrantInvalidation` -/
inductive Invalidation where
  | expired
  | revoked
  | burned
  deriving DecidableEq, Repr

/-- `OperationAuthorizationState`, with every id and reason present. -/
inductive State where
  | available
  | reserved (owner : Uuid) (invalidated : Option Invalidation)
  | unknown (owner : Uuid) (invalidated : Option Invalidation)
  | committed (owner : Uuid)
  | invalidated (reason : Invalidation)
  deriving DecidableEq, Repr

/-- `OperationAuthorizationState` as the JVM passes it to `reconstitute`. -/
inductive RawState where
  | available
  | reserved (owner : Option Uuid) (invalidated : RawOption Invalidation)
  | unknown (owner : Option Uuid) (invalidated : RawOption Invalidation)
  | committed (owner : Option Uuid)
  | invalidated (reason : Option Invalidation)
  deriving DecidableEq, Repr

/-- `OperationAuthorization.complete(state)`: the state when nothing in it is missing. -/
def RawState.clean : Option RawState → Option State
  | none => none
  | some .available => some .available
  | some (.reserved (some owner) mark) => mark.clean.map (State.reserved owner)
  | some (.unknown (some owner) mark) => mark.clean.map (State.unknown owner)
  | some (.committed (some owner)) => some (.committed owner)
  | some (.invalidated (some reason)) => some (.invalidated reason)
  | some _ => none

/-- The raw form of a state. -/
def State.raw : State → RawState
  | .available => .available
  | .reserved owner mark => .reserved (some owner) (RawOption.ofOption mark)
  | .unknown owner mark => .unknown (some owner) (RawOption.ofOption mark)
  | .committed owner => .committed (some owner)
  | .invalidated reason => .invalidated (some reason)

@[simp] theorem clean_raw (state : State) : RawState.clean (some state.raw) = some state := by
  cases state <;> simp [State.raw, RawState.clean]

/-- `OperationAuthorizationError` -/
inductive AuthorizationError where
  | bindingMismatch
  | expired
  | revoked
  | burned
  | competingInvocation
  | notReserved
  | alreadyCommitted
  | reconciliationRequired
  | missingInvocation
  deriving DecidableEq, Repr

/-- `ReservationDecision` -/
inductive Decision where
  | acquired
  | inProgress
  | unknown
  | committed
  deriving DecidableEq, Repr

/-- `GrantDefinition` as the JVM passes it. -/
structure Definition where
  id : Option Uuid
  binding : Option Binding
  expiresAt : Option Time
  policy : Option ReservationPolicy
  deriving DecidableEq, Repr

/-- `OperationAuthorization`. Its id, expiry, policy and state hold no missing value. -/
structure Grant where
  id : Uuid
  binding : Binding
  expiresAt : Time
  policy : ReservationPolicy
  state : State
  deriving DecidableEq, Repr

namespace Grant

/-- `OperationAuthorization.valid`, for a grant whose other values are present by type. -/
def Valid (grant : Grant) : Prop := grant.binding.Complete

instance (grant : Grant) : Decidable grant.Valid := by unfold Valid; infer_instance

/-- `invalidationError` -/
def invalidationError : Invalidation → AuthorizationError
  | .expired => .expired
  | .revoked => .revoked
  | .burned => .burned

/-- `owned` -/
def owned (owner invocation : Uuid) : Except AuthorizationError Unit :=
  if owner = invocation then .ok () else .error .competingInvocation

/-- `retry`: the status of the invocation that already holds the grant. -/
def retry (grant : Grant) (owner invocation : Uuid) (decision : Decision) :
    Except AuthorizationError (Grant × Decision) :=
  if owner = invocation then .ok (grant, decision) else .error .competingInvocation

/-- `afterDefiniteFailure` -/
def afterDefiniteFailure (grant : Grant) (invalidated : Option Invalidation) (now : Option Time) : Grant :=
  let expired : Option Invalidation :=
    if before now (some grant.expiresAt) = false then some .expired else none
  let burned : Option Invalidation :=
    if grant.policy = .consumeOnAttempt then some .burned else none
  match invalidated.orElse (fun _ => expired.orElse fun _ => burned) with
  | none => { grant with state := .available }
  | some reason => { grant with state := .invalidated reason }

/-- `reserve`. A missing binding or invocation id is `none`. -/
def reserve (grant : Grant) (presented : Option Binding) (invocationId : Option Uuid) (now : Option Time) :
    Except AuthorizationError (Grant × Decision) :=
  match invocationId with
  | none => .error .missingInvocation
  | some invocation =>
    if presented ≠ some grant.binding then .error .bindingMismatch
    else
      match grant.state with
      | .available =>
        if before now (some grant.expiresAt) = false then .error .expired
        else .ok ({ grant with state := .reserved invocation none }, .acquired)
      | .reserved owner _ => grant.retry owner invocation .inProgress
      | .unknown owner _ => grant.retry owner invocation .unknown
      | .committed owner => grant.retry owner invocation .committed
      | .invalidated reason => .error (invalidationError reason)

/-- `commit` -/
def commit (grant : Grant) (invocationId : Option Uuid) : Except AuthorizationError Grant :=
  match invocationId with
  | none => .error .missingInvocation
  | some invocation =>
    match grant.state with
    | .reserved owner _ => (owned owner invocation).map fun _ => { grant with state := .committed owner }
    | .unknown owner _ => (owned owner invocation).map fun _ => { grant with state := .committed owner }
    | .committed owner => (owned owner invocation).map fun _ => grant
    | .available => .error .notReserved
    | .invalidated reason => .error (invalidationError reason)

/-- `markUnknown` -/
def markUnknown (grant : Grant) (invocationId : Option Uuid) : Except AuthorizationError Grant :=
  match invocationId with
  | none => .error .missingInvocation
  | some invocation =>
    match grant.state with
    | .reserved owner invalidated =>
      (owned owner invocation).map fun _ => { grant with state := .unknown owner invalidated }
    | .unknown owner _ => (owned owner invocation).map fun _ => grant
    | .committed _ => .error .alreadyCommitted
    | .available => .error .notReserved
    | .invalidated reason => .error (invalidationError reason)

/-- `release` -/
def release (grant : Grant) (invocationId : Option Uuid) (now : Option Time) :
    Except AuthorizationError Grant :=
  match invocationId with
  | none => .error .missingInvocation
  | some invocation =>
    match grant.state with
    | .reserved owner invalidated =>
      (owned owner invocation).map fun _ => grant.afterDefiniteFailure invalidated now
    | .unknown _ _ => .error .reconciliationRequired
    | .committed _ => .error .alreadyCommitted
    | .available => .error .notReserved
    | .invalidated reason => .error (invalidationError reason)

/-- `reconcileNotCommitted` -/
def reconcileNotCommitted (grant : Grant) (invocationId : Option Uuid) (now : Option Time) :
    Except AuthorizationError Grant :=
  match invocationId with
  | none => .error .missingInvocation
  | some invocation =>
    match grant.state with
    | .unknown owner invalidated =>
      (owned owner invocation).map fun _ => grant.afterDefiniteFailure invalidated now
    | .reserved _ _ => .error .reconciliationRequired
    | .committed _ => .error .alreadyCommitted
    | .available => .error .notReserved
    | .invalidated reason => .error (invalidationError reason)

/-- `revoke` -/
def revoke (grant : Grant) : Grant :=
  match grant.state with
  | .available => { grant with state := .invalidated .revoked }
  | .reserved owner _ => { grant with state := .reserved owner (some .revoked) }
  | .unknown owner _ => { grant with state := .unknown owner (some .revoked) }
  | .committed _ | .invalidated _ => grant

/-- `matchesDefinition`. A missing definition is `none`. -/
def matchesDefinition (grant : Grant) (definition : Option Definition) : Bool :=
  match definition with
  | none => false
  | some definition =>
    decide (definition.id = some grant.id ∧ definition.binding = some grant.binding ∧
      definition.expiresAt = some grant.expiresAt ∧ definition.policy = some grant.policy)

/-- The invocation that holds the grant, if one does. -/
def owner (grant : Grant) : Option Uuid :=
  match grant.state with
  | .reserved owner _ | .unknown owner _ | .committed owner => some owner
  | .available | .invalidated _ => none

end Grant

/-- `OperationAuthorization.reconstitute` -/
def reconstitute (id : Option Uuid) (binding : Option Binding) (expiresAt : Option Time)
    (policy : Option ReservationPolicy) (state : Option RawState) : Option Grant :=
  match id, binding, expiresAt, policy, RawState.clean state with
  | some id, some binding, some expiresAt, some policy, some state =>
    if binding.Complete then some { id, binding, expiresAt, policy, state } else none
  | _, _, _, _, _ => none

/--
`OperationAuthorization.create`: `none` when it throws `IllegalArgumentException`,
for a missing definition or a missing value in it.
-/
def create (definition : Option Definition) : Option Grant :=
  match definition with
  | none => none
  | some definition =>
    reconstitute definition.id definition.binding definition.expiresAt definition.policy (some .available)

/-- `OperationAuthorization.burnedConditional` -/
def burnedConditional (definition : Option Definition) : Option Grant :=
  match definition with
  | none => none
  | some definition =>
    if definition.policy = some .consumeOnAttempt then
      reconstitute definition.id definition.binding definition.expiresAt definition.policy
        (some (.invalidated (some .burned)))
    else none

end SpoonbillCore.OperationAuthorization
