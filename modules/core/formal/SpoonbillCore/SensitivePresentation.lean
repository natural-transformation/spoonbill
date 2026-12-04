import SpoonbillCore.Prelude
import SpoonbillCore.Deadlines

/-!
# Sensitive presentation

Model of `SensitivePresentation` in `SensitivePresentation.scala`: the delivery
lifecycle of one sensitive value, as metadata only.
-/

namespace SpoonbillCore.SensitivePresentation

open Deadlines

/-- `SensitivePresentation.maximumLifetime`: five minutes, in nanoseconds. -/
def maximumLifetime : Int := 300000000000

/-- `PresentationBinding` as the JVM passes it: each id may be missing. -/
structure Binding where
  connectionId : Option Uuid
  regionId : Option Uuid
  presentationId : Option Uuid
  audience : Option Uuid
  deriving DecidableEq, Repr

/-- `SensitivePresentation.complete`, for a binding that is present. -/
def Binding.Complete (binding : Binding) : Prop :=
  binding.connectionId ≠ none ∧ binding.regionId ≠ none ∧ binding.presentationId ≠ none ∧
    binding.audience ≠ none

instance (binding : Binding) : Decidable binding.Complete := by unfold Binding.Complete; infer_instance

/-- `ClearReason` -/
inductive ClearReason where
  | requested
  | replaced
  | navigation
  | expired
  | disconnected
  | revoked
  | deliveryFailed
  deriving DecidableEq, Repr

/-- `DisclosureOutcome` -/
inductive DisclosureOutcome where
  | notSent
  | uncertain
  | browserProcessed
  deriving DecidableEq, Repr

/-- `PresentationPhase`. A closed phase has its reason and its outcome. -/
inductive Phase where
  | prepared
  | emitted
  | browserAcknowledged
  | closed (reason : ClearReason) (outcome : DisclosureOutcome)
  deriving DecidableEq, Repr

/-- The cases of `SensitiveError` that a presentation answers with. -/
inductive SensitiveError where
  | invalidName
  | invalidDeadline
  | wrongBinding
  | deadlineExceeded
  | notExpired
  | invalidTransition
  | closed
  deriving DecidableEq, Repr

/-- `SensitivePresentation`. Its purpose, times and phase hold no missing value. -/
structure Presentation where
  binding : Binding
  purpose : Uuid
  issuedAt : Time
  expiresAt : Time
  phase : Phase
  deriving DecidableEq, Repr

namespace Presentation

/-- What the constructor requires: `problem` finds nothing. -/
def Valid (presentation : Presentation) : Prop :=
  presentation.binding.Complete ∧ presentation.issuedAt < presentation.expiresAt ∧
    presentation.expiresAt - presentation.issuedAt ≤ maximumLifetime

instance (presentation : Presentation) : Decidable presentation.Valid := by unfold Valid; infer_instance

/-- The private `validate`: the binding, then the phase, then the time window. -/
def check (presentation : Presentation) (presented : Option Binding) (now : Option Time) :
    Except SensitiveError Unit :=
  if presented ≠ some presentation.binding then .error .wrongBinding
  else
    match presentation.phase with
    | .closed _ _ => .error .closed
    | _ =>
      if before now (some presentation.expiresAt) = false ∨ before now (some presentation.issuedAt) = true
      then .error .deadlineExceeded
      else .ok ()

/-- `emitted` -/
def emitted (presentation : Presentation) (presented : Option Binding) (now : Option Time) :
    Except SensitiveError Presentation :=
  match presentation.check presented now with
  | .error refusal => .error refusal
  | .ok () =>
    match presentation.phase with
    | .prepared => .ok { presentation with phase := .emitted }
    | _ => .error .invalidTransition

/-- `acknowledge` -/
def acknowledge (presentation : Presentation) (presented : Option Binding) (now : Option Time) :
    Except SensitiveError Presentation :=
  match presentation.check presented now with
  | .error refusal => .error refusal
  | .ok () =>
    match presentation.phase with
    | .emitted => .ok { presentation with phase := .browserAcknowledged }
    | .browserAcknowledged => .ok presentation
    | _ => .error .invalidTransition

/-- The private `closed`: the terminal phase, with what the browser may have received. -/
def close (presentation : Presentation) (reason : ClearReason) : Presentation :=
  match presentation.phase with
  | .closed _ _ => presentation
  | .prepared => { presentation with phase := .closed reason .notSent }
  | .emitted => { presentation with phase := .closed reason .uncertain }
  | .browserAcknowledged => { presentation with phase := .closed reason .browserProcessed }

/-- `clear`: `none` when it throws `IllegalArgumentException` for a missing reason. -/
def clear (presentation : Presentation) (reason : Option ClearReason) : Option Presentation :=
  reason.map presentation.close

/-- `expire` -/
def expire (presentation : Presentation) (now : Option Time) : Except SensitiveError Presentation :=
  if before now (some presentation.expiresAt) = true then .error .notExpired
  else .ok (presentation.close .expired)

end Presentation

/-- `SensitivePresentation.prepare` -/
def prepare (binding : Option Binding) (purpose : Option Uuid) (issuedAt expiresAt : Option Time) :
    Except SensitiveError Presentation :=
  match binding with
  | none => .error .wrongBinding
  | some binding =>
    if ¬binding.Complete then .error .wrongBinding
    else
      match purpose with
      | none => .error .invalidName
      | some purpose =>
        match issuedAt, expiresAt with
        | some issuedAt, some expiresAt =>
          if ¬(issuedAt < expiresAt) ∨ maximumLifetime < expiresAt - issuedAt then .error .invalidDeadline
          else .ok { binding, purpose, issuedAt, expiresAt, phase := .prepared }
        | _, _ => .error .invalidDeadline

/-- A phase as the JVM passes it to the constructor: it may be missing, and so may each part of a closed one. -/
inductive RawPhase where
  | missing
  | prepared
  | emitted
  | browserAcknowledged
  | closed (reason : Option ClearReason) (outcome : Option DisclosureOutcome)
  deriving DecidableEq, Repr

/-- `SensitivePresentation.known`: the phase when no part of it is missing. -/
def RawPhase.known : RawPhase → Option Phase
  | .prepared => some .prepared
  | .emitted => some .emitted
  | .browserAcknowledged => some .browserAcknowledged
  | .closed (some reason) (some outcome) => some (.closed reason outcome)
  | _ => none

/--
The constructor of `SensitivePresentation`, as Java code can call it: `none`
when it throws `IllegalArgumentException`. It checks what `prepare` checks,
and that no part of the phase is missing.
-/
def construct (binding : Option Binding) (purpose : Option Uuid) (issuedAt expiresAt : Option Time)
    (phase : RawPhase) : Option Presentation :=
  match prepare binding purpose issuedAt expiresAt, phase.known with
  | .ok prepared, some known => some { prepared with phase := known }
  | _, _ => none

end SpoonbillCore.SensitivePresentation
