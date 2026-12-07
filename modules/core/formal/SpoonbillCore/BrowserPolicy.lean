import SpoonbillCore.Prelude
import SpoonbillCore.SensitivePresentation
import SpoonbillCore.BrowserOrigin

/-!
# Browser policy: names, paths and scopes

Model of the rules that `BrowserPolicy.scala` builds on: `CookieName`,
`OriginRelativePath`, the token rule of `BrowserPolicy.validToken`, and
`BrowserProviderScope` in `BrowserConfiguration.scala`, together with the
name rule of `RegionId` and `Purpose` (`SensitivePresentation.scala`).
`BrowserPolicy/Configuration.lean` models the policy and the configuration
that hold them.

The rules on names, tokens, origins and paths read characters, so their
models read code units; the origin is the model of `BrowserOrigin.lean`. The
rule on the logout redirect reads characters only, as the Scala code does: no
URI parser of the JDK takes part.
-/

namespace SpoonbillCore.BrowserPolicy

/-! ## Names and tokens -/

def Lower (unit : Nat) : Prop := 97 ≤ unit ∧ unit ≤ 122

def Upper (unit : Nat) : Prop := 65 ≤ unit ∧ unit ≤ 90

def Digit (unit : Nat) : Prop := 48 ≤ unit ∧ unit ≤ 57

/-- `[A-Za-z0-9_-]` -/
def TokenChar (unit : Nat) : Prop := Lower unit ∨ Upper unit ∨ Digit unit ∨ unit = 95 ∨ unit = 45

/-- `[A-Za-z0-9_.-]` -/
def ScopeChar (unit : Nat) : Prop := TokenChar unit ∨ unit = 46

/-- `[a-z0-9_.-]` -/
def NameChar (unit : Nat) : Prop := Lower unit ∨ Digit unit ∨ unit = 95 ∨ unit = 46 ∨ unit = 45

instance (unit : Nat) : Decidable (Lower unit) := by unfold Lower; infer_instance

instance (unit : Nat) : Decidable (Upper unit) := by unfold Upper; infer_instance

instance (unit : Nat) : Decidable (Digit unit) := by unfold Digit; infer_instance

instance (unit : Nat) : Decidable (TokenChar unit) := by unfold TokenChar; infer_instance

instance (unit : Nat) : Decidable (ScopeChar unit) := by unfold ScopeChar; infer_instance

instance (unit : Nat) : Decidable (NameChar unit) := by unfold NameChar; infer_instance

/--
A value that may be missing has a property when it is present and has it.
Every rule of this file fails closed this way for a missing value.
-/
def Present {α : Type} (property : α → Prop) (value : Option α) : Prop :=
  ∃ present, value = some present ∧ property present

instance {α : Type} (property : α → Prop) [DecidablePred property] (value : Option α) :
    Decidable (Present property value) :=
  match value with
  | none => isFalse (fun ⟨_, missing, _⟩ => by cases missing)
  | some present =>
    decidable_of_iff (property present)
      ⟨fun holds => ⟨present, rfl, holds⟩, fun ⟨_, same, holds⟩ => by cases same; exact holds⟩

/-- `BrowserPolicy.validToken`: exactly 43 characters of `[A-Za-z0-9_-]`. -/
def IsToken (value : Option Str) : Prop :=
  Present (fun text => text.length = 43 ∧ ∀ unit ∈ text, TokenChar unit) value

/-- `CookieName.valid`: 1 to 80 characters of `[A-Za-z0-9_-]`. -/
def IsCookieName (value : Option Str) : Prop :=
  Present (fun text => 0 < text.length ∧ text.length ≤ 80 ∧ ∀ unit ∈ text, TokenChar unit) value

/-- One part of `BrowserProviderScope.valid`: 1 to 96 characters of `[A-Za-z0-9_.-]`. -/
def IsScopePart (value : Option Str) : Prop :=
  Present (fun text => 0 < text.length ∧ text.length ≤ 96 ∧ ∀ unit ∈ text, ScopeChar unit) value

/-- `Names.valid`: a lower-case letter, then up to 63 characters of `[a-z0-9_.-]`. -/
def IsName (value : Option Str) : Prop :=
  match value with
  | some (first :: rest) => Lower first ∧ rest.length ≤ 63 ∧ ∀ unit ∈ rest, NameChar unit
  | _ => False

instance (value : Option Str) : Decidable (IsToken value) := by unfold IsToken; infer_instance

instance (value : Option Str) : Decidable (IsCookieName value) := by unfold IsCookieName; infer_instance

instance (value : Option Str) : Decidable (IsScopePart value) := by unfold IsScopePart; infer_instance

instance (value : Option Str) : Decidable (IsName value) := by
  unfold IsName
  split <;> infer_instance

/--
`RegionId.parse` and `Purpose.parse`: the name itself, or the refusal
`SensitiveError.InvalidName`. A missing text is refused like any other.
-/
def parseName (value : Option Str) : Except SensitivePresentation.SensitiveError Str :=
  match value with
  | some name => if IsName value then .ok name else .error .invalidName
  | none => .error .invalidName

/--
The constructor of `RegionId` and of `Purpose`, as Java code can call it: the
name, or `none` where it throws `IllegalArgumentException`.
-/
def constructName (value : Option Str) : Option Str :=
  if IsName value then value else none

/--
`equals` of `RegionId` and of `Purpose`: two names of one kind are equal when
their texts are. A region id never equals a purpose; the model keeps the two
kinds apart by where it holds them. `equals` of `CookieName` and of
`OriginRelativePath` compares their texts the same way, and the tables ask
it of both.
-/
def sameName (left right : Str) : Bool := left == right

/--
What `equals` of a region id or a purpose may be given: a name of its own
kind, or anything else, which includes a name of the other kind, its own
text and a missing reference. The same holds for a cookie name and a path: a
value of its own type, or anything else.
-/
inductive NameArgument where
  | name (value : Str)
  | other
  deriving DecidableEq, Repr

/-- `equals` for any argument: a name equals nothing that is no name of its kind. -/
def nameEqualsAny (name : Str) : NameArgument → Bool
  | .name value => sameName name value
  | .other => false

/-- The two parts of a `BrowserProviderScope` as texts, as `parse` and the constructor take them. -/
structure ScopeText where
  realm : Option Str
  cookieNamespace : Option Str
  deriving DecidableEq, Repr

/-- `BrowserProviderScope.valid`, for a scope that may be missing. -/
def IsScope (scope : Option ScopeText) : Prop :=
  Present (fun present => IsScopePart present.realm ∧ IsScopePart present.cookieNamespace) scope

instance (scope : Option ScopeText) : Decidable (IsScope scope) := by unfold IsScope; infer_instance

/-- A `BrowserProviderScope`: two parts that the rule accepts, as its constructor builds one. -/
structure Scope where
  realm : Str
  cookieNamespace : Str
  valid : IsScopePart (some realm) ∧ IsScopePart (some cookieNamespace)
  deriving DecidableEq, Repr

/--
`BrowserProviderScope.parse` and the constructor: the scope, or `none` where
`parse` reports `InvalidScope` and the constructor throws.
-/
def Scope.parse (text : ScopeText) : Option Scope :=
  match text with
  | { realm := some realm, cookieNamespace := some cookieNamespace } =>
    if valid : IsScopePart (some realm) ∧ IsScopePart (some cookieNamespace) then
      some { realm, cookieNamespace, valid }
    else none
  | _ => none

/-- A cookie name, as the constructor of `CookieName` builds one. -/
structure CookieName where
  text : Str
  valid : IsCookieName (some text)
  deriving DecidableEq, Repr

/--
`CookieName.parse` and the constructor: the name, or `none` where `parse`
reports `InvalidCookieName` and the constructor throws.
-/
def CookieName.parse (value : Option Str) : Option CookieName :=
  match value with
  | some text => if valid : IsCookieName (some text) then some { text, valid } else none
  | none => none

/-! ## Origins and the logout redirect -/

/--
`origin`: an origin as a browser writes it (`BrowserOrigin.parse`, modelled in
`BrowserOrigin.lean`) that the cookie setting allows (`allowedWith`). A
missing text is refused like any other.
-/
def IsOrigin (text : Option Str) (secureCookies : Bool) : Prop :=
  match BrowserOrigin.parse text with
  | .ok origin => origin.AllowedWith secureCookies
  | .error _ => False

instance (text : Option Str) (secureCookies : Bool) : Decidable (IsOrigin text secureCookies) := by
  unfold IsOrigin
  split <;> infer_instance

/--
`OriginRelativePath.allowed`: an unreserved character (a letter, a digit,
`-`, `.`, `_` or `~`), a sub-delimiter (`!$&'()*+,;=`), or one of `:@/?#`.
-/
def PathChar (unit : Nat) : Prop :=
  Lower unit ∨ Upper unit ∨ Digit unit ∨
    unit ∈ [45, 46, 95, 126, 33, 36, 38, 39, 40, 41, 42, 43, 44, 59, 61, 58, 64, 47, 63, 35]

/-- `OriginRelativePath.hex`: a hex digit in either case. -/
def HexChar (unit : Nat) : Prop := Digit unit ∨ (97 ≤ unit ∧ unit ≤ 102) ∨ (65 ≤ unit ∧ unit ≤ 70)

instance (unit : Nat) : Decidable (PathChar unit) := by unfold PathChar; infer_instance

instance (unit : Nat) : Decidable (HexChar unit) := by unfold HexChar; infer_instance

/--
`OriginRelativePath.characters`: every character is one that the rule
allows, and every `%` starts an escape of two hex digits.
-/
def pathCharacters : Str → Bool
  | [] => true
  | 37 :: high :: low :: rest => decide (HexChar high) && decide (HexChar low) && pathCharacters rest
  | 37 :: _ => false
  | unit :: rest => decide (PathChar unit) && pathCharacters rest

/--
`OriginRelativePath.valid`: one leading slash and no second one after it, at
most one `#`, and the characters of a path, a query and a fragment.
-/
def IsRelativePath (value : Option Str) : Prop :=
  Present
    (fun text => text.head? = some 47 ∧ text.take 2 ≠ [47, 47] ∧ text.count 35 ≤ 1 ∧ pathCharacters text = true)
    value

instance (value : Option Str) : Decidable (IsRelativePath value) := by
  unfold IsRelativePath; infer_instance

/-- An origin-relative path, as the constructor of `OriginRelativePath` builds one. -/
structure RelativePath where
  text : Str
  valid : IsRelativePath (some text)
  deriving DecidableEq, Repr

/--
`OriginRelativePath.parse` and the constructor: the path, or `none` where
`parse` reports `InvalidLogoutRedirect` and the constructor throws.
-/
def RelativePath.parse (value : Option Str) : Option RelativePath :=
  match value with
  | some text => if valid : IsRelativePath (some text) then some { text, valid } else none
  | none => none

/-! ## The rules of a policy -/

/-- One rule of a policy, in the order of `BrowserPolicyError`. -/
inductive PolicyError where
  | cookieName
  | sameNames
  | deviceCookie
  | hostPrefix
  | lifetime
  | noOrigins
  | origin
  | logoutRedirect
  deriving DecidableEq, Repr

/-- The text `deviceId`: the name of the device cookie. -/
def deviceCookie : Str := [100, 101, 118, 105, 99, 101, 73, 100]

/-- The text `__Host-`. -/
def hostPrefix : Str := [95, 95, 72, 111, 115, 116, 45]

/-- `name != null && name.startsWith("__Host-")` -/
def HasHostPrefix (name : Option Str) : Prop := Present (fun text => text.take 7 = hostPrefix) name

instance (name : Option Str) : Decidable (HasHostPrefix name) := by unfold HasHostPrefix; infer_instance

end SpoonbillCore.BrowserPolicy
