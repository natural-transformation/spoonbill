import SpoonbillCore.Prelude

/-!
# Records that check their fields

Model of the constructors of `HostPrincipal` and `BrowserChallenge` in
`BrowserModels.scala`, of `HostPrincipal.stamp`, and of
`BrowserChallenge.reconstitute`. Each constructor refuses a value out of range
with `IllegalArgumentException`, and so a missing text or a missing expiry.
`reconstitute` answers `None` where the constructor throws: both read one rule.
-/

namespace SpoonbillCore.Records

/-- A `HostPrincipal` without its value, which no rule reads. Its subject and its expiry are present. -/
structure HostPrincipal where
  subject : Text
  securityVersion : Int
  policyVersion : Int
  expiresAt : Time
  deriving DecidableEq, Repr

/-- `HostPrincipalStamp`, as a principal that exists gives it: the subject and the expiry are present. -/
structure Stamp where
  subject : Text
  securityVersion : Int
  policyVersion : Int
  expiresAt : Time
  deriving DecidableEq, Repr

/-- What the constructor of `HostPrincipal` requires of the values that are present. -/
def HostPrincipal.Valid (principal : HostPrincipal) : Prop :=
  0 < principal.subject.length ∧ principal.subject.length ≤ 256 ∧ 0 ≤ principal.securityVersion ∧
    0 ≤ principal.policyVersion

instance (principal : HostPrincipal) : Decidable principal.Valid := by
  unfold HostPrincipal.Valid; infer_instance

/--
The `HostPrincipal` constructor: `none` when it throws
`IllegalArgumentException`, which it does for a missing subject and a missing
expiry too.
-/
def HostPrincipal.make (subject : Option Text) (securityVersion policyVersion : Int) (expiresAt : Option Time) :
    Option HostPrincipal :=
  match subject, expiresAt with
  | some subject, some expiresAt =>
    let principal : HostPrincipal := { subject, securityVersion, policyVersion, expiresAt }
    if principal.Valid then some principal else none
  | _, _ => none

/-- `HostPrincipal.stamp`: the subject, both versions and the expiry, each in its own place. -/
def HostPrincipal.stamp (principal : HostPrincipal) : Stamp :=
  { subject := principal.subject, securityVersion := principal.securityVersion,
    policyVersion := principal.policyVersion, expiresAt := principal.expiresAt }

/-- The fields of a `BrowserChallenge`. Its subject and its reference are present. -/
structure Challenge where
  subject : Text
  credentialVersion : Int
  policyVersion : Int
  reference : Text
  deriving DecidableEq, Repr

/-- `BrowserChallenge.valid` for the values that are present. -/
def Challenge.Valid (challenge : Challenge) : Prop :=
  0 < challenge.subject.length ∧ challenge.subject.length ≤ 256 ∧ 0 < challenge.reference.length ∧
    challenge.reference.length ≤ 256 ∧ 0 ≤ challenge.credentialVersion ∧ 0 ≤ challenge.policyVersion

instance (challenge : Challenge) : Decidable challenge.Valid := by unfold Challenge.Valid; infer_instance

/--
The `BrowserChallenge` constructor: `none` when it throws
`IllegalArgumentException`, which it does for a missing subject and a missing
reference too.
-/
def Challenge.make (subject : Option Text) (credentialVersion policyVersion : Int) (reference : Option Text) :
    Option Challenge :=
  match subject, reference with
  | some subject, some reference =>
    let challenge : Challenge := { subject, credentialVersion, policyVersion, reference }
    if challenge.Valid then some challenge else none
  | _, _ => none

/--
`BrowserChallenge.reconstitute`: the challenge where the constructor builds
one, `none` where it throws. Both call the one private rule `valid`.
-/
def Challenge.reconstitute (subject : Option Text) (credentialVersion policyVersion : Int)
    (reference : Option Text) : Option Challenge :=
  Challenge.make subject credentialVersion policyVersion reference

/--
L3: a host principal exists exactly when its subject and its expiry are
present and its values are valid, and it holds the values it was given.
-/
theorem HostPrincipal.make_some_iff {subject : Option Text} {securityVersion policyVersion : Int}
    {expiresAt : Option Time} {principal : HostPrincipal} :
    HostPrincipal.make subject securityVersion policyVersion expiresAt = some principal ↔
      subject = some principal.subject ∧ expiresAt = some principal.expiresAt ∧
        principal.securityVersion = securityVersion ∧ principal.policyVersion = policyVersion ∧
        principal.Valid := by
  cases subject with
  | none => simp [HostPrincipal.make]
  | some subject =>
    cases expiresAt with
    | none => simp [HostPrincipal.make]
    | some expiresAt =>
      unfold HostPrincipal.make
      simp only
      split
      · rename_i valid
        constructor
        · intro h; cases h; exact ⟨rfl, rfl, rfl, rfl, valid⟩
        · rintro ⟨same, sameTime, sameSecurity, samePolicy, _⟩
          cases principal
          simp only [Option.some.injEq] at same sameTime sameSecurity samePolicy
          subst same sameTime sameSecurity samePolicy
          rfl
      · rename_i invalid
        constructor
        · intro h; cases h
        · rintro ⟨same, sameTime, sameSecurity, samePolicy, valid⟩
          cases principal
          simp only [Option.some.injEq] at same sameTime sameSecurity samePolicy
          subst same sameTime sameSecurity samePolicy
          exact absurd valid invalid

/-- L3: a missing subject or a missing expiry is refused, whatever the other values are. -/
theorem HostPrincipal.make_missing {subject : Option Text} {securityVersion policyVersion : Int}
    {expiresAt : Option Time} :
    HostPrincipal.make none securityVersion policyVersion expiresAt = none ∧
      HostPrincipal.make subject securityVersion policyVersion none = none := by
  constructor
  · rfl
  · cases subject <;> rfl

/--
L3: the stamp of a principal that exists carries its subject, its two
versions and its expiry unchanged, so its subject has 1 to 256 characters and
its versions are not negative.
-/
theorem HostPrincipal.stamp_of_made {subject : Text} {securityVersion policyVersion : Int}
    {expiresAt : Time} {principal : HostPrincipal}
    (made : HostPrincipal.make (some subject) securityVersion policyVersion (some expiresAt) = some principal) :
    principal.stamp = { subject, securityVersion, policyVersion, expiresAt } ∧
      0 < principal.stamp.subject.length ∧ principal.stamp.subject.length ≤ 256 ∧
      0 ≤ principal.stamp.securityVersion ∧ 0 ≤ principal.stamp.policyVersion := by
  obtain ⟨same, sameTime, sameSecurity, samePolicy, valid⟩ := HostPrincipal.make_some_iff.mp made
  cases principal
  simp only [Option.some.injEq] at same sameTime sameSecurity samePolicy
  subst same sameTime sameSecurity samePolicy
  exact ⟨rfl, valid⟩

/--
L3: a challenge exists exactly when its subject and its reference are present
and its values are valid, and it holds the values it was given.
-/
theorem Challenge.make_some_iff {subject reference : Option Text} {credentialVersion policyVersion : Int}
    {challenge : Challenge} :
    Challenge.make subject credentialVersion policyVersion reference = some challenge ↔
      subject = some challenge.subject ∧ reference = some challenge.reference ∧
        challenge.credentialVersion = credentialVersion ∧ challenge.policyVersion = policyVersion ∧
        challenge.Valid := by
  cases subject with
  | none => simp [Challenge.make]
  | some subject =>
    cases reference with
    | none => simp [Challenge.make]
    | some reference =>
      unfold Challenge.make
      simp only
      split
      · rename_i valid
        constructor
        · intro h; cases h; exact ⟨rfl, rfl, rfl, rfl, valid⟩
        · rintro ⟨same, sameReference, sameCredential, samePolicy, _⟩
          cases challenge
          simp only [Option.some.injEq] at same sameReference sameCredential samePolicy
          subst same sameReference sameCredential samePolicy
          rfl
      · rename_i invalid
        constructor
        · intro h; cases h
        · rintro ⟨same, sameReference, sameCredential, samePolicy, valid⟩
          cases challenge
          simp only [Option.some.injEq] at same sameReference sameCredential samePolicy
          subst same sameReference sameCredential samePolicy
          exact absurd valid invalid

/-- L3: a missing subject or a missing reference is refused, whatever the other values are. -/
theorem Challenge.make_missing {subject reference : Option Text} {credentialVersion policyVersion : Int} :
    Challenge.make none credentialVersion policyVersion reference = none ∧
      Challenge.make subject credentialVersion policyVersion none = none := by
  constructor
  · rfl
  · cases subject <;> rfl

/--
L3 in the challenge's own terms: one that exists holds the values it was
given, with a subject and a reference of 1 to 256 characters and versions that
are not negative.
-/
theorem Challenge.fields_of_made {subject reference : Text} {credentialVersion policyVersion : Int}
    {challenge : Challenge}
    (made : Challenge.make (some subject) credentialVersion policyVersion (some reference) = some challenge) :
    challenge = { subject, credentialVersion, policyVersion, reference } ∧
      0 < subject.length ∧ subject.length ≤ 256 ∧ 0 < reference.length ∧ reference.length ≤ 256 ∧
      0 ≤ credentialVersion ∧ 0 ≤ policyVersion := by
  obtain ⟨same, sameReference, sameCredential, samePolicy, valid⟩ := Challenge.make_some_iff.mp made
  cases challenge
  simp only [Option.some.injEq] at same sameReference sameCredential samePolicy
  subst same sameReference sameCredential samePolicy
  exact ⟨rfl, valid⟩

/-- L3: a stored challenge is read back exactly where the constructor would build it. -/
theorem Challenge.reconstitute_eq_make {subject reference : Option Text} {credentialVersion policyVersion : Int} :
    Challenge.reconstitute subject credentialVersion policyVersion reference =
      Challenge.make subject credentialVersion policyVersion reference := rfl

end SpoonbillCore.Records
