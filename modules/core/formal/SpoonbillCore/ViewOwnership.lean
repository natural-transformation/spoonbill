import SpoonbillCore.Prelude
import SpoonbillCore.Versions

/-!
# View ownership

Model of `ViewOwnership.scala`: the record of one view (its key, the digest of
its browser binding, its epoch and its owner) and the fence that an owner
presents.

A view key is a canonical string (`ViewKey.lean`). Ownership only asks whether
a key is present and whether two keys are equal, so here a key is a `View`,
and a key as the JVM passes it is a `RawView`.
-/

namespace SpoonbillCore.ViewOwnership

/-- A canonical view key, up to equality. -/
structure View where
  n : Nat
  deriving DecidableEq, Repr

/--
A `ViewKey` as the JVM passes it: a key, or a missing one. A key is a class
that checked itself when it was built, so no other text can arrive.
-/
inductive RawView where
  | missing
  | canonical (view : View)
  deriving DecidableEq, Repr

/-- `view != null`: the key when it is present. -/
def RawView.clean : RawView → Option View
  | .canonical view => some view
  | _ => none

/-- `OwnershipError` -/
inductive OwnershipError where
  | staleEpoch
  | wrongView
  | wrongOwner
  | wrongBinding
  | missingOwner
  | unowned
  | epochExhausted
  deriving DecidableEq, Repr

/-- `ViewFence`. A checked record: no value in it is missing. -/
structure Fence where
  view : View
  owner : Uuid
  epoch : Int
  deriving DecidableEq, Repr

/-- `ViewFence.valid`, for a fence without missing values. -/
def Fence.Valid (fence : Fence) : Prop := 1 ≤ fence.epoch ∧ fence.epoch ≤ maxLong

instance (fence : Fence) : Decidable fence.Valid := by unfold Fence.Valid; infer_instance

/-- The `ViewFence` constructor: `none` when it throws `IllegalArgumentException`. -/
def Fence.make (view : RawView) (owner : Option Uuid) (epoch : Int) : Option Fence :=
  match view.clean, owner with
  | some view, some owner => if 1 ≤ epoch then some { view, owner, epoch } else none
  | _, _ => none

/-- `ViewOwnership`. A checked record: no value in it is missing. -/
structure Ownership where
  view : View
  binding : Digest
  epoch : Int
  owner : Option Uuid
  deriving DecidableEq, Repr

namespace Ownership

/-- `ViewOwnership.valid`, for a record without missing values. -/
def Valid (record : Ownership) : Prop :=
  0 ≤ record.epoch ∧ record.epoch ≤ maxLong ∧ (record.owner ≠ none → 1 ≤ record.epoch)

instance (record : Ownership) : Decidable record.Valid := by unfold Valid; infer_instance

/-- `acquire`. A missing binding or owner is `none`. -/
def acquire (record : Ownership) (binding : Option Digest) (expectedEpoch : Int)
    (newOwner : Option Uuid) : Except OwnershipError Ownership :=
  match newOwner with
  | none => .error .missingOwner
  | some owner =>
    if binding ≠ some record.binding then .error .wrongBinding
    else if record.epoch ≠ expectedEpoch then .error .staleEpoch
    else
      match Versions.next record.epoch with
      | .error _ => .error .epochExhausted
      | .ok next => .ok { record with epoch := next, owner := some owner }

/-- `fence` -/
def fence (record : Ownership) : Except OwnershipError Fence :=
  match record.owner with
  | none => .error .unowned
  | some owner => .ok { view := record.view, owner, epoch := record.epoch }

/-- `validate`. A missing fence is `none`. -/
def validate (record : Ownership) (presented : Option Fence) : Except OwnershipError Unit :=
  match presented with
  | none => .error .wrongView
  | some fence =>
    if record.view ≠ fence.view then .error .wrongView
    else if record.epoch ≠ fence.epoch then .error .staleEpoch
    else
      match record.owner with
      | none => .error .unowned
      | some owner => if owner ≠ fence.owner then .error .wrongOwner else .ok ()

/-- `epoch.next.getOrElse(epoch)`: the next epoch, or the same one at the last. -/
def releasedEpoch (epoch : Int) : Int :=
  match Versions.next epoch with
  | .ok next => next
  | .error _ => epoch

/-- `release` -/
def release (record : Ownership) (presented : Option Fence) : Except OwnershipError Ownership :=
  match record.validate presented with
  | .error refusal => .error refusal
  | .ok () => .ok { record with epoch := releasedEpoch record.epoch, owner := none }

end Ownership

/-- `ViewOwnership.create`: `none` when the constructor throws `IllegalArgumentException`. -/
def create (view : RawView) (binding : Option Digest) (floor : Int) : Option Ownership :=
  match view.clean, binding with
  | some view, some binding => if 0 ≤ floor then some { view, binding, epoch := floor, owner := none } else none
  | _, _ => none

/-- `ViewOwnership.firstClaim` -/
def firstClaim (view : RawView) (binding : Option Digest) (floor : Int) (owner : Option Uuid) :
    Except OwnershipError Ownership :=
  match view.clean with
  | none => .error .wrongView
  | some view =>
    match binding with
    | none => .error .wrongBinding
    | some binding =>
      match owner with
      | none => .error .missingOwner
      | some owner =>
        if floor < 1 then .error .staleEpoch
        else .ok { view, binding, epoch := floor, owner := some owner }

/-- `ViewOwnership.reconstitute` -/
def reconstitute (view : RawView) (binding : Option Digest) (epoch : Int) (owner : RawOption Uuid) :
    Option Ownership :=
  match view.clean, binding, owner.clean with
  | some view, some binding, some owner =>
    let record : Ownership := { view, binding, epoch, owner }
    if record.Valid then some record else none
  | _, _, _ => none

end SpoonbillCore.ViewOwnership
