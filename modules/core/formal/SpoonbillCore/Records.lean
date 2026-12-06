import SpoonbillCore.Prelude

/-!
# Records that check their fields

Model of the constructors of `HostPrincipalStamp`, `HostPrincipal` and
`BrowserChallenge` in `BrowserModels.scala`, and of the `reconstitute` of the
stamp and of the challenge. Each constructor refuses a value out of range with
`IllegalArgumentException`, and so a missing text or a missing expiry.
`reconstitute` answers `None` where the constructor throws: both read one rule.
A principal is its stamp, which checks itself; the principal checks only that
its stamp is present.
-/

namespace SpoonbillCore.Records

/--
`HostPrincipalStamp.valid`, for the values that are present: a subject of 1 to
256 characters and versions that are not negative.
-/
def StampValid (subject : Text) (securityVersion policyVersion : Int) : Prop :=
  0 < subject.length ∧ subject.length ≤ 256 ∧ 0 ≤ securityVersion ∧ 0 ≤ policyVersion

instance (subject : Text) (securityVersion policyVersion : Int) :
    Decidable (StampValid subject securityVersion policyVersion) := by
  unfold StampValid; infer_instance

/--
`HostPrincipalStamp`, which checks itself: its subject and its expiry are
present, and `valid` is the rule that its constructor checks.
-/
structure Stamp where
  subject : Text
  securityVersion : Int
  policyVersion : Int
  expiresAt : Time
  valid : StampValid subject securityVersion policyVersion
  deriving DecidableEq, Repr

/--
The `HostPrincipalStamp` constructor: `none` when it throws
`IllegalArgumentException`, which it does for a missing subject and a missing
expiry too.
-/
def Stamp.make (subject : Option Text) (securityVersion policyVersion : Int) (expiresAt : Option Time) :
    Option Stamp :=
  match subject, expiresAt with
  | some subject, some expiresAt =>
    if valid : StampValid subject securityVersion policyVersion then
      some { subject, securityVersion, policyVersion, expiresAt, valid }
    else none
  | _, _ => none

/--
`HostPrincipalStamp.reconstitute`: the stamp where the constructor builds one,
`none` where it throws. Both call the one private rule `valid`.
-/
def Stamp.reconstitute (subject : Option Text) (securityVersion policyVersion : Int)
    (expiresAt : Option Time) : Option Stamp :=
  Stamp.make subject securityVersion policyVersion expiresAt

/-- A `HostPrincipal` without its value, which no rule reads: its stamp. -/
structure HostPrincipal where
  stamp : Stamp
  deriving DecidableEq, Repr

/-- The `HostPrincipal` constructor: `none` for a missing stamp, which it refuses. -/
def HostPrincipal.ofStamp (stamp : Option Stamp) : Option HostPrincipal :=
  stamp.map fun stamp => { stamp }

/--
`HostPrincipal.apply` of a subject, both versions and an expiry: the stamp's
constructor, then the principal's. `none` where either throws.
-/
def HostPrincipal.make (subject : Option Text) (securityVersion policyVersion : Int) (expiresAt : Option Time) :
    Option HostPrincipal :=
  HostPrincipal.ofStamp (Stamp.make subject securityVersion policyVersion expiresAt)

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
L3: a stamp exists exactly when its subject and its expiry are present and its
values are valid, and it holds the values it was given.
-/
theorem Stamp.make_some_iff {subject : Option Text} {securityVersion policyVersion : Int}
    {expiresAt : Option Time} {stamp : Stamp} :
    Stamp.make subject securityVersion policyVersion expiresAt = some stamp ↔
      subject = some stamp.subject ∧ expiresAt = some stamp.expiresAt ∧
        stamp.securityVersion = securityVersion ∧ stamp.policyVersion = policyVersion := by
  cases subject with
  | none => simp [Stamp.make]
  | some subject =>
    cases expiresAt with
    | none => simp [Stamp.make]
    | some expiresAt =>
      unfold Stamp.make
      simp only
      split
      · constructor
        · intro h; cases h; exact ⟨rfl, rfl, rfl, rfl⟩
        · rintro ⟨same, sameTime, sameSecurity, samePolicy⟩
          cases stamp
          simp only [Option.some.injEq] at same sameTime sameSecurity samePolicy
          subst same sameTime sameSecurity samePolicy
          rfl
      · rename_i invalid
        constructor
        · intro h; cases h
        · rintro ⟨same, sameTime, sameSecurity, samePolicy⟩
          cases stamp
          simp only [Option.some.injEq] at same sameTime sameSecurity samePolicy
          subst same sameTime sameSecurity samePolicy
          rename_i valid
          exact absurd valid invalid

/-- L3: a stamp of a present subject and expiry is refused exactly when its values are not valid. -/
theorem Stamp.make_none_iff {subject : Text} {securityVersion policyVersion : Int} {expiresAt : Time} :
    Stamp.make (some subject) securityVersion policyVersion (some expiresAt) = none ↔
      ¬StampValid subject securityVersion policyVersion := by
  unfold Stamp.make
  simp only
  split
  · rename_i valid; simp [valid]
  · rename_i invalid; simp [invalid]

/-- L3: a missing subject or a missing expiry is refused, whatever the other values are. -/
theorem Stamp.make_missing {subject : Option Text} {securityVersion policyVersion : Int}
    {expiresAt : Option Time} :
    Stamp.make none securityVersion policyVersion expiresAt = none ∧
      Stamp.make subject securityVersion policyVersion none = none := by
  constructor
  · rfl
  · cases subject <;> rfl

/--
L3 in the stamp's own terms: every stamp that exists, however it was built,
has a subject of 1 to 256 characters and versions that are not negative.
-/
theorem Stamp.bounds (stamp : Stamp) :
    0 < stamp.subject.length ∧ stamp.subject.length ≤ 256 ∧ 0 ≤ stamp.securityVersion ∧
      0 ≤ stamp.policyVersion :=
  stamp.valid

/-- L3: a stored stamp is read back exactly where the constructor would build it. -/
theorem Stamp.reconstitute_eq_make {subject : Option Text} {securityVersion policyVersion : Int}
    {expiresAt : Option Time} :
    Stamp.reconstitute subject securityVersion policyVersion expiresAt =
      Stamp.make subject securityVersion policyVersion expiresAt := rfl

/-- L3: a principal exists exactly when its stamp does, and it is that stamp; a missing stamp is refused. -/
theorem HostPrincipal.make_some_iff {subject : Option Text} {securityVersion policyVersion : Int}
    {expiresAt : Option Time} {principal : HostPrincipal} :
    HostPrincipal.make subject securityVersion policyVersion expiresAt = some principal ↔
      Stamp.make subject securityVersion policyVersion expiresAt = some principal.stamp := by
  unfold HostPrincipal.make HostPrincipal.ofStamp
  cases Stamp.make subject securityVersion policyVersion expiresAt with
  | none => simp
  | some stamp =>
    cases principal
    simp

/-- L3: the principal's constructor refuses a missing stamp and keeps a present one. -/
theorem HostPrincipal.ofStamp_eq (stamp : Stamp) :
    HostPrincipal.ofStamp none = none ∧ HostPrincipal.ofStamp (some stamp) = some { stamp } :=
  ⟨rfl, rfl⟩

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
