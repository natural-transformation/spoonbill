import SpoonbillCore.Prelude

/-!
# Records that check their fields

Model of the constructors of `HostPrincipal` and `BrowserChallenge` in
`BrowserModels.scala`. Each refuses a value out of range with
`IllegalArgumentException`. The texts are present here: what the constructors
do with a missing text is not part of the model.
-/

namespace SpoonbillCore.Records

/-- The checked fields of a `HostPrincipal`. Its value and its expiry are not checked. -/
structure HostPrincipal where
  subject : Text
  securityVersion : Int
  policyVersion : Int
  deriving DecidableEq, Repr

/-- What the constructor of `HostPrincipal` requires. -/
def HostPrincipal.Valid (principal : HostPrincipal) : Prop :=
  0 < principal.subject.length ∧ principal.subject.length ≤ 256 ∧ 0 ≤ principal.securityVersion ∧
    0 ≤ principal.policyVersion

instance (principal : HostPrincipal) : Decidable principal.Valid := by
  unfold HostPrincipal.Valid; infer_instance

/-- The `HostPrincipal` constructor: `none` when it throws `IllegalArgumentException`. -/
def HostPrincipal.make (subject : Text) (securityVersion policyVersion : Int) : Option HostPrincipal :=
  let principal : HostPrincipal := { subject, securityVersion, policyVersion }
  if principal.Valid then some principal else none

/-- The fields of a `BrowserChallenge`. -/
structure Challenge where
  subject : Text
  credentialVersion : Int
  policyVersion : Int
  reference : Text
  deriving DecidableEq, Repr

/-- What the constructor of `BrowserChallenge` requires. -/
def Challenge.Valid (challenge : Challenge) : Prop :=
  0 < challenge.subject.length ∧ challenge.subject.length ≤ 256 ∧ 0 < challenge.reference.length ∧
    challenge.reference.length ≤ 256 ∧ 0 ≤ challenge.credentialVersion ∧ 0 ≤ challenge.policyVersion

instance (challenge : Challenge) : Decidable challenge.Valid := by unfold Challenge.Valid; infer_instance

/-- The `BrowserChallenge` constructor: `none` when it throws `IllegalArgumentException`. -/
def Challenge.make (subject : Text) (credentialVersion policyVersion : Int) (reference : Text) :
    Option Challenge :=
  let challenge : Challenge := { subject, credentialVersion, policyVersion, reference }
  if challenge.Valid then some challenge else none

/-- L3: a host principal that exists has a subject of 1 to 256 characters and versions that are not negative. -/
theorem HostPrincipal.make_some_iff {subject : Text} {securityVersion policyVersion : Int}
    {principal : HostPrincipal} :
    HostPrincipal.make subject securityVersion policyVersion = some principal ↔
      principal = { subject, securityVersion, policyVersion } ∧ principal.Valid := by
  unfold HostPrincipal.make
  simp only
  split
  · rename_i valid
    constructor
    · intro h; cases h; exact ⟨rfl, valid⟩
    · rintro ⟨rfl, _⟩; rfl
  · rename_i invalid
    constructor
    · intro h; cases h
    · rintro ⟨rfl, valid⟩; exact absurd valid invalid

/-- L3: a challenge that exists has a subject and a reference of 1 to 256 characters and versions that are not negative. -/
theorem Challenge.make_some_iff {subject reference : Text} {credentialVersion policyVersion : Int}
    {challenge : Challenge} :
    Challenge.make subject credentialVersion policyVersion reference = some challenge ↔
      challenge = { subject, credentialVersion, policyVersion, reference } ∧ challenge.Valid := by
  unfold Challenge.make
  simp only
  split
  · rename_i valid
    constructor
    · intro h; cases h; exact ⟨rfl, valid⟩
    · rintro ⟨rfl, _⟩; rfl
  · rename_i invalid
    constructor
    · intro h; cases h
    · rintro ⟨rfl, valid⟩; exact absurd valid invalid

end SpoonbillCore.Records
