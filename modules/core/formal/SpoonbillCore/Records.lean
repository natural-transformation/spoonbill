import SpoonbillCore.Prelude

/-!
# Records that check their fields

Model of the constructors of `HostPrincipal` and `BrowserChallenge` in
`BrowserModels.scala`, and of `HostPrincipal.stamp`. Each constructor refuses
a value out of range with `IllegalArgumentException`. The texts are present
here: what the constructors do with a missing text is not part of the model.
-/

namespace SpoonbillCore.Records

/--
A `HostPrincipal` without its value, which no rule reads. The expiry is not
checked, so it may be missing.
-/
structure HostPrincipal where
  subject : Text
  securityVersion : Int
  policyVersion : Int
  expiresAt : Option Time
  deriving DecidableEq, Repr

/-- `HostPrincipalStamp`, as a principal that exists gives it: the subject is present. -/
structure Stamp where
  subject : Text
  securityVersion : Int
  policyVersion : Int
  expiresAt : Option Time
  deriving DecidableEq, Repr

/-- What the constructor of `HostPrincipal` requires. -/
def HostPrincipal.Valid (principal : HostPrincipal) : Prop :=
  0 < principal.subject.length ∧ principal.subject.length ≤ 256 ∧ 0 ≤ principal.securityVersion ∧
    0 ≤ principal.policyVersion

instance (principal : HostPrincipal) : Decidable principal.Valid := by
  unfold HostPrincipal.Valid; infer_instance

/-- The `HostPrincipal` constructor: `none` when it throws `IllegalArgumentException`. -/
def HostPrincipal.make (subject : Text) (securityVersion policyVersion : Int) (expiresAt : Option Time) :
    Option HostPrincipal :=
  let principal : HostPrincipal := { subject, securityVersion, policyVersion, expiresAt }
  if principal.Valid then some principal else none

/-- `HostPrincipal.stamp`: the subject, both versions and the expiry, each in its own place. -/
def HostPrincipal.stamp (principal : HostPrincipal) : Stamp :=
  { subject := principal.subject, securityVersion := principal.securityVersion,
    policyVersion := principal.policyVersion, expiresAt := principal.expiresAt }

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
    {expiresAt : Option Time} {principal : HostPrincipal} :
    HostPrincipal.make subject securityVersion policyVersion expiresAt = some principal ↔
      principal = { subject, securityVersion, policyVersion, expiresAt } ∧ principal.Valid := by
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

/--
L3: the stamp of a principal that exists carries its subject, its two
versions and its expiry unchanged, so its subject has 1 to 256 characters and
its versions are not negative.
-/
theorem HostPrincipal.stamp_of_made {subject : Text} {securityVersion policyVersion : Int}
    {expiresAt : Option Time} {principal : HostPrincipal}
    (made : HostPrincipal.make subject securityVersion policyVersion expiresAt = some principal) :
    principal.stamp = { subject, securityVersion, policyVersion, expiresAt } ∧
      0 < principal.stamp.subject.length ∧ principal.stamp.subject.length ≤ 256 ∧
      0 ≤ principal.stamp.securityVersion ∧ 0 ≤ principal.stamp.policyVersion := by
  obtain ⟨rfl, valid⟩ := HostPrincipal.make_some_iff.mp made
  exact ⟨rfl, valid⟩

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

/--
L3 in the challenge's own terms: one that exists holds the values it was
given, with a subject and a reference of 1 to 256 characters and versions that
are not negative.
-/
theorem Challenge.fields_of_made {subject reference : Text} {credentialVersion policyVersion : Int}
    {challenge : Challenge}
    (made : Challenge.make subject credentialVersion policyVersion reference = some challenge) :
    challenge = { subject, credentialVersion, policyVersion, reference } ∧
      0 < subject.length ∧ subject.length ≤ 256 ∧ 0 < reference.length ∧ reference.length ≤ 256 ∧
      0 ≤ credentialVersion ∧ 0 ≤ policyVersion := by
  obtain ⟨rfl, valid⟩ := Challenge.make_some_iff.mp made
  exact ⟨rfl, valid⟩

end SpoonbillCore.Records
