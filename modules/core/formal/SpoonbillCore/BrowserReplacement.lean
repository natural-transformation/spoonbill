import SpoonbillCore.Prelude
import SpoonbillCore.Deadlines
import SpoonbillCore.BrowserSlot
import SpoonbillCore.BrowserCeremony

/-!
# Session replacement

Model of `BrowserReplacementModels.scala`: the attempt to replace the current
session of a slot, the reservation that a successful attempt builds, and the
recovery decision of a committed reservation.

A reservation is valid by construction. Its model, `Reservation`, holds every
value that the checks have read, with nothing missing. The inputs of `prepare`
and `reconstitute` are the Scala values as the JVM passes them: each
reference may be missing.
-/

namespace SpoonbillCore.BrowserReplacement

open Deadlines
open BrowserSlot (CeremonyId RawCeremonyId Handoff Slot SlotReservation)
open BrowserCeremony (Record Phase Challenge CeremonyError)

/-! ## The values as the JVM passes them -/

/-- One part of a `BrowserProviderScope`, up to equality, and whether it has the scope syntax. -/
structure ScopePart where
  n : Nat
  wellFormed : Bool
  deriving DecidableEq, Repr

/-- `BrowserProviderScope` as the JVM passes it. -/
structure RawScope where
  realm : Option ScopePart
  cookieNamespace : Option ScopePart
  deriving DecidableEq, Repr

/-- `HostPrincipalStamp` as the JVM passes it. -/
structure Host where
  subject : Option Text
  securityVersion : Int
  policyVersion : Int
  expiresAt : Option Time
  deriving DecidableEq, Repr

/-- `BrowserAuthorityStamp` as the JVM passes it. -/
structure Authority where
  bindingKey : Option Digest
  generation : Int
  sessionId : RawOption Uuid
  host : RawOption Host
  deriving DecidableEq, Repr

/-- `BrowserReplacementPredecessor` as the JVM passes it. A fence checks itself, so only its presence counts. -/
structure Predecessor where
  scope : Option RawScope
  authority : Option Authority
  credentialHash : Option Digest
  viewFence : Bool
  deriving DecidableEq, Repr

/-- `BrowserReplacementSuccessor` as the JVM passes it. -/
structure Successor where
  sessionId : Option Uuid
  credentialHash : Option Digest
  principal : Option Host
  expiresAt : Option Time
  deriving DecidableEq, Repr

/-- `BrowserReplacementAttempt` as the JVM passes it. A ceremony record that is present is valid. -/
structure Attempt where
  ceremony : Option Record
  predecessor : Option Predecessor
  deriving DecidableEq, Repr

/-! ## The checked values -/

/-- A provider scope with both parts present and well formed. -/
structure Scope where
  realm : Nat
  cookieNamespace : Nat
  deriving DecidableEq, Repr

/-- `BrowserProviderScope.valid`: the scope when both parts are present and well formed. -/
def RawScope.clean (scope : RawScope) : Option Scope :=
  match scope.realm, scope.cookieNamespace with
  | some realm, some cookieNamespace =>
    if realm.wellFormed = true ∧ cookieNamespace.wellFormed = true then
      some { realm := realm.n, cookieNamespace := cookieNamespace.n }
    else none
  | _, _ => none

def Scope.raw (scope : Scope) : RawScope :=
  { realm := some ⟨scope.realm, true⟩, cookieNamespace := some ⟨scope.cookieNamespace, true⟩ }

/-- A host principal stamp with every value present. -/
structure Principal where
  subject : Text
  securityVersion : Int
  policyVersion : Int
  expiresAt : Time
  deriving DecidableEq, Repr

def Principal.raw (principal : Principal) : Host :=
  { subject := some principal.subject, securityVersion := principal.securityVersion,
    policyVersion := principal.policyVersion, expiresAt := some principal.expiresAt }

/-- The stamp when its subject and expiry are present. -/
def Host.present (host : Host) : Option Principal :=
  match host.subject, host.expiresAt with
  | some subject, some expiresAt =>
    some { subject, securityVersion := host.securityVersion, policyVersion := host.policyVersion, expiresAt }
  | _, _ => none

/-- `BrowserReplacementAvailability` -/
inductive Availability where
  | deliveryAvailable
  | activationAvailable
  | unavailable
  | alreadyActive
  deriving DecidableEq, Repr

/--
`BrowserReplacementReservation`, as the values that its checks have read: the
committed ceremony, the captured predecessor, the successor and the fixed
deadline. No value in it is missing.
-/
structure Reservation where
  ceremony : Record
  scope : Scope
  bindingKey : Digest
  generation : Int
  predecessorSession : Uuid
  predecessorHost : Principal
  predecessorCredential : Digest
  successorSession : Uuid
  successorCredential : Digest
  successorPrincipal : Principal
  successorExpiresAt : Time
  expiresAt : Time
  deriving DecidableEq, Repr

/-- A challenge, if the ceremony has one, names the predecessor's subject and policy. -/
def challengeAgrees (challenge : Option Challenge) (host : Principal) : Prop :=
  match challenge with
  | none => True
  | some challenge => challenge.subject = host.subject ∧ challenge.policyVersion = host.policyVersion

instance (challenge : Option Challenge) (host : Principal) : Decidable (challengeAgrees challenge host) := by
  unfold challengeAgrees
  cases challenge <;> infer_instance

namespace Reservation

/-- What `BrowserReplacementPredecessor.complete` checks beyond presence. -/
def Complete (reservation : Reservation) : Prop :=
  0 ≤ reservation.generation ∧
    0 < reservation.predecessorHost.subject.length ∧ reservation.predecessorHost.subject.length ≤ 256 ∧
    0 ≤ reservation.predecessorHost.securityVersion ∧ 0 ≤ reservation.predecessorHost.policyVersion

/-- What `BrowserReplacementAttempt.consistent` checks beyond presence and completeness. -/
def Consistent (reservation : Reservation) : Prop :=
  reservation.ceremony.bindingKey = reservation.bindingKey ∧
    reservation.ceremony.generation = reservation.generation ∧
    challengeAgrees reservation.ceremony.challenge reservation.predecessorHost ∧
    reservation.successorPrincipal.subject = reservation.predecessorHost.subject ∧
    reservation.successorSession ≠ reservation.predecessorSession ∧
    reservation.successorCredential ≠ reservation.predecessorCredential ∧
    reservation.predecessorHost.securityVersion ≤ reservation.successorPrincipal.securityVersion ∧
    reservation.predecessorHost.policyVersion ≤ reservation.successorPrincipal.policyVersion ∧
    reservation.successorExpiresAt ≤ reservation.successorPrincipal.expiresAt

/-- `BrowserReplacementReservation.valid` -/
def Valid (reservation : Reservation) : Prop :=
  reservation.Complete ∧ reservation.Consistent ∧ reservation.ceremony.phase = .committed ∧
    reservation.expiresAt ≤ reservation.ceremony.expiresAt ∧
    reservation.expiresAt ≤ reservation.successorExpiresAt

instance (reservation : Reservation) : Decidable reservation.Complete := by unfold Complete; infer_instance

instance (reservation : Reservation) : Decidable reservation.Consistent := by
  unfold Consistent; infer_instance

instance (reservation : Reservation) : Decidable reservation.Valid := by unfold Valid; infer_instance

/-- `BrowserReplacementReservation.slotReservation`: what a slot keeps of a reservation. -/
def held (reservation : Reservation) : SlotReservation :=
  { ceremony := reservation.ceremony.id, successor := reservation.successorSession,
    expiresAt := reservation.expiresAt }

/-- The predecessor of a reservation, as Scala holds it. -/
def rawPredecessor (reservation : Reservation) : Predecessor :=
  { scope := some reservation.scope.raw,
    authority := some
      { bindingKey := some reservation.bindingKey, generation := reservation.generation,
        sessionId := .some (some reservation.predecessorSession),
        host := .some (some reservation.predecessorHost.raw) },
    credentialHash := some reservation.predecessorCredential, viewFence := true }

/-- The successor of a reservation, as Scala holds it. -/
def rawSuccessor (reservation : Reservation) : Successor :=
  { sessionId := some reservation.successorSession,
    credentialHash := some reservation.successorCredential,
    principal := some reservation.successorPrincipal.raw,
    expiresAt := some reservation.successorExpiresAt }

end Reservation

/--
`BrowserReplacementAttempt.consistent`, together with the null checks of
`BrowserReplacementPredecessor.complete`. Instead of `true` it returns the
values it has read, as a reservation with the deadline `expiresAt`; `none` is
`false`. The ceremony keeps its phase here.
-/
def consistent (ceremony : Option Record) (predecessor : Option Predecessor)
    (successor : Option Successor) (expiresAt : Time) : Option Reservation :=
  match ceremony, predecessor, successor with
  | some ceremony, some predecessor, some successor =>
    match predecessor.scope, predecessor.authority, predecessor.credentialHash with
    | some scope, some authority, some predecessorCredential =>
      match scope.clean, authority.bindingKey, authority.sessionId, authority.host with
      | some scope, some bindingKey, .some (some predecessorSession), .some (some host) =>
        match host.present, successor.sessionId, successor.credentialHash, successor.principal,
          successor.expiresAt with
        | some predecessorHost, some successorSession, some successorCredential, some principal,
          some successorExpiresAt =>
          match principal.present with
          | some successorPrincipal =>
            let reservation : Reservation :=
              { ceremony, scope, bindingKey, generation := authority.generation, predecessorSession,
                predecessorHost, predecessorCredential, successorSession, successorCredential,
                successorPrincipal, successorExpiresAt, expiresAt }
            if predecessor.viewFence = true ∧ reservation.Complete ∧ reservation.Consistent then
              some reservation
            else none
          | none => none
        | _, _, _, _, _ => none
      | _, _, _, _ => none
    | _, _, _ => none
  | _, _, _ => none

/--
`BrowserReplacementAttempt.prepare`. A ceremony that is present and not
admitted is `Used`. A missing value, an inconsistent attempt, a predecessor
whose principal is not live at `now`, or one that is still authorized after
the mutation is `Denied`. A deadline that has passed, or that is later than
the ceremony's or the successor's, is `Expired`.
-/
def prepare (attempt : Attempt) (successor : Option Successor) (predecessorAuthorizedAfterMutation : Bool)
    (expiresAt now : Option Time) : Except CeremonyError Reservation :=
  if (∃ ceremony, attempt.ceremony = some ceremony ∧ ceremony.phase ≠ .admitted) then .error .used
  else
    match expiresAt with
    | none => .error .denied
    | some deadline =>
      match consistent attempt.ceremony attempt.predecessor successor deadline with
      | none => .error .denied
      | some facts =>
        if before now (some facts.predecessorHost.expiresAt) = false ∨
            predecessorAuthorizedAfterMutation = true then .error .denied
        else if before now (some facts.ceremony.expiresAt) = false ∨
            before now (some facts.successorExpiresAt) = false ∨ before now (some deadline) = false ∨
            facts.ceremony.expiresAt < deadline ∨ facts.successorExpiresAt < deadline then .error .expired
        else
          match facts.ceremony.committed with
          | .error refusal => .error refusal
          | .ok committed => .ok { facts with ceremony := committed }

/-- `BrowserReplacementReservation.reconstitute`. A missing attempt, successor or deadline is `none`. -/
def reconstitute (attempt : Option Attempt) (successor : Option Successor) (expiresAt : Option Time) :
    Option Reservation :=
  match attempt, expiresAt with
  | some attempt, some deadline =>
    match consistent attempt.ceremony attempt.predecessor successor deadline with
    | some facts =>
      if facts.ceremony.phase = .committed ∧ deadline ≤ facts.ceremony.expiresAt ∧
          deadline ≤ facts.successorExpiresAt then some facts
      else none
    | none => none
  | _, _ => none

/--
`BrowserReplacementReservation.recover`. The observations are the caller's:
the slot may be missing, and each `Option` may be missing or hold a missing
value. A slot is checked by construction, so a present one is valid.
-/
def Reservation.recover (reservation : Reservation) (scope : Option RawScope) (bindingKey : Option Digest)
    (slot : Option Slot) (currentSuccessor : RawOption Host) (suppliedCredentialHash : RawOption Digest)
    (materialAvailable : Bool) (deliveriesRemaining : Int) (now : Option Time) :
    Except CeremonyError Availability :=
  let knownCredential : Prop :=
    suppliedCredentialHash = .none ∨
      suppliedCredentialHash = .some (some reservation.predecessorCredential) ∨
      suppliedCredentialHash = .some (some reservation.successorCredential)
  let observed : Prop := slot ≠ none ∧ currentSuccessor ≠ .null
  if scope ≠ some reservation.scope.raw ∨ bindingKey ≠ some reservation.bindingKey ∨ ¬knownCredential ∨
      ¬observed then .error .denied
  else
    let liveSuccessor : Prop :=
      currentSuccessor = .some (some reservation.successorPrincipal.raw) ∧
        before now (some reservation.successorExpiresAt) = true ∧
        before now (some reservation.successorPrincipal.expiresAt) = true
    let holdsCookie : Prop := suppliedCredentialHash = .some (some reservation.successorCredential)
    -- The successor is current one generation on, and nothing is pending.
    let activeSlot : Slot :=
      ⟨ladd reservation.generation 1, some reservation.successorSession, none⟩
    -- At the last generation `ladd` wraps to a generation that no valid slot holds.
    let active : Prop := slot = some activeSlot
    -- This reservation holds its predecessor's slot, before its deadline.
    let pendingSlot : Slot :=
      ⟨reservation.generation, some reservation.predecessorSession, some reservation.held⟩
    let pending : Prop := slot = some pendingSlot ∧ before now (some reservation.expiresAt) = true
    .ok
      (if ¬liveSuccessor then .unavailable
      else if active ∧ holdsCookie then .alreadyActive
      else if ¬pending then .unavailable
      else if holdsCookie then .activationAvailable
      else if materialAvailable = true ∧ 0 < deliveriesRemaining then .deliveryAvailable
      else .unavailable)

end SpoonbillCore.BrowserReplacement
