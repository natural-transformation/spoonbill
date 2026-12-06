import SpoonbillCore.Prelude
import SpoonbillCore.SensitivePresentation

/-!
# Browser policy and configuration

Model of `BrowserPolicyValidation.scala` and of `BrowserConfiguration` and
`BrowserProviderScope` in `BrowserConfiguration.scala`, together with the
name rule of `RegionId` and `Purpose` (`SensitivePresentation.scala`).

The rules on names and tokens read characters, so their models read code
units. The rules on origins and on the logout redirect read what
`java.net.URI` parsed. The model starts there: a `Uri` holds the parts that
the rule reads, and the tables check, for each sample text, that the JDK
parses it into those parts.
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

/-- `BrowserPolicyValidation.token`: exactly 43 characters of `[A-Za-z0-9_-]`. -/
def IsToken (value : Option Str) : Prop :=
  Present (fun text => text.length = 43 ∧ ∀ unit ∈ text, TokenChar unit) value

/-- `cookieName`: 1 to 80 characters of `[A-Za-z0-9_-]`. -/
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
kinds apart by where it holds them.
-/
def sameName (left right : Str) : Bool := left == right

/--
What `equals` of a region id or a purpose may be given: a name of its own
kind, or anything else, which includes a name of the other kind, its own
text and a missing reference.
-/
inductive NameArgument where
  | name (value : Str)
  | other
  deriving DecidableEq, Repr

/-- `equals` for any argument: a name equals nothing that is no name of its kind. -/
def nameEqualsAny (name : Str) : NameArgument → Bool
  | .name value => sameName name value
  | .other => false

/-- `BrowserProviderScope` as the JVM passes it, with its two parts as texts. -/
structure ScopeText where
  realm : Option Str
  cookieNamespace : Option Str
  deriving DecidableEq, Repr

/-- `BrowserProviderScope.valid`, for a scope that may be missing. -/
def IsScope (scope : Option ScopeText) : Prop :=
  Present (fun present => IsScopePart present.realm ∧ IsScopePart present.cookieNamespace) scope

instance (scope : Option ScopeText) : Decidable (IsScope scope) := by unfold IsScope; infer_instance

/-! ## Origins and the logout redirect -/

/-- `uri.getScheme`: exactly `https`, exactly `http`, or anything else (also none). -/
inductive Scheme where
  | https
  | http
  | other
  deriving DecidableEq, Repr

/-- `uri.getHost`: one of `localhost`, `127.0.0.1`, `[::1]`, or another host. -/
inductive HostKind where
  | loopback
  | other
  deriving DecidableEq, Repr

/-- What the origin rule reads of a parsed `java.net.URI`. -/
structure Uri where
  scheme : Scheme
  /-- `none` when `getHost` is `null`. -/
  host : Option HostKind
  /-- `getRawUserInfo != null` -/
  userInfo : Bool
  /-- `getRawPath` is `null` or empty. -/
  pathEmpty : Bool
  /-- `getRawQuery != null` -/
  query : Bool
  /-- `getRawFragment != null` -/
  fragment : Bool
  /-- `getPort`: `-1` when the text has none. -/
  port : Int
  deriving DecidableEq, Repr

/--
`origin`: an exact HTTPS origin, or with insecure cookies an HTTP or HTTPS
origin on a loopback host. `none` is a text that `java.net.URI` refuses, or a
missing one.
-/
def IsOrigin (uri : Option Uri) (secureCookies : Bool) : Prop :=
  Present
    (fun parsed =>
      (parsed.scheme = .https ∨
        (secureCookies = false ∧ parsed.host = some .loopback ∧ parsed.scheme = .http)) ∧
      parsed.host ≠ none ∧ parsed.userInfo = false ∧ parsed.pathEmpty = true ∧ parsed.query = false ∧
      parsed.fragment = false ∧ (parsed.port = -1 ∨ (0 < parsed.port ∧ parsed.port ≤ 65535)) ∧
      (secureCookies = true ∨ parsed.host = some .loopback))
    uri

instance (uri : Option Uri) (secureCookies : Bool) : Decidable (IsOrigin uri secureCookies) := by
  unfold IsOrigin; infer_instance

/-- A logout redirect: its text, and whether `java.net.URI` parses it without scheme and authority. -/
structure Redirect where
  text : Str
  parsesRelative : Bool
  deriving DecidableEq, Repr

/--
`originRelativePath`: one leading slash and no second one after it, no
backslash, no character at or below the space, and no scheme or authority for
`java.net.URI`.
-/
def IsRelativePath (value : Option Redirect) : Prop :=
  Present
    (fun redirect =>
      redirect.text.head? = some 47 ∧ redirect.text.take 2 ≠ [47, 47] ∧
      (∀ unit ∈ redirect.text, unit ≠ 92 ∧ 32 < unit) ∧ redirect.parsesRelative = true)
    value

instance (value : Option Redirect) : Decidable (IsRelativePath value) := by
  unfold IsRelativePath; infer_instance

/-! ## The rules of `BrowserPolicyValidation.errors` -/

/-- One rule of `errors`, in the order of its messages. -/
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

/-- The inputs of `errors`. A missing origin set is `none`; an origin that is missing or does not parse is `none`. -/
structure Policy where
  bindingCookieName : Option Str
  sessionCookieName : Option Str
  allowedOrigins : Option (List (Option Uri))
  secureCookies : Bool
  cookieMaxAgeSeconds : Int
  logoutRedirect : RawOption Redirect
  deriving DecidableEq, Repr

namespace Policy

/-- `Option(allowedOrigins).getOrElse(Set.empty)` -/
def origins (policy : Policy) : List (Option Uri) := policy.allowedOrigins.getD []

/-- `logoutRedirect == null || !logoutRedirect.forall(originRelativePath)`, negated. -/
def RedirectOk (policy : Policy) : Prop :=
  match policy.logoutRedirect with
  | .null => False
  | .none => True
  | .some value => IsRelativePath value

instance (policy : Policy) : Decidable policy.RedirectOk := by
  unfold RedirectOk
  cases policy.logoutRedirect <;> infer_instance

/-- What a policy without errors satisfies: the negation of each rule. -/
def Valid (policy : Policy) : Prop :=
  (IsCookieName policy.bindingCookieName ∧ IsCookieName policy.sessionCookieName) ∧
    policy.bindingCookieName ≠ policy.sessionCookieName ∧
    (policy.bindingCookieName ≠ some deviceCookie ∧ policy.sessionCookieName ≠ some deviceCookie) ∧
    (policy.secureCookies = false →
      ¬HasHostPrefix policy.bindingCookieName ∧ ¬HasHostPrefix policy.sessionCookieName) ∧
    (0 < policy.cookieMaxAgeSeconds ∧ policy.cookieMaxAgeSeconds ≤ 31536000) ∧
    policy.origins ≠ [] ∧ (∀ origin ∈ policy.origins, IsOrigin origin policy.secureCookies) ∧
    policy.RedirectOk

/-- `BrowserPolicyValidation.errors`: one entry for each rule that the settings break, in order. -/
def errors (policy : Policy) : List PolicyError :=
  (if IsCookieName policy.bindingCookieName ∧ IsCookieName policy.sessionCookieName then [] else [.cookieName]) ++
    (if policy.bindingCookieName = policy.sessionCookieName then [.sameNames] else []) ++
    (if policy.bindingCookieName = some deviceCookie ∨ policy.sessionCookieName = some deviceCookie then
      [.deviceCookie] else []) ++
    (if policy.secureCookies = false ∧
        (HasHostPrefix policy.bindingCookieName ∨ HasHostPrefix policy.sessionCookieName) then
      [.hostPrefix] else []) ++
    (if policy.cookieMaxAgeSeconds ≤ 0 ∨ 31536000 < policy.cookieMaxAgeSeconds then [.lifetime] else []) ++
    (if policy.origins = [] then [.noOrigins] else []) ++
    (if ∀ origin ∈ policy.origins, IsOrigin origin policy.secureCookies then [] else [.origin]) ++
    (if policy.RedirectOk then [] else [.logoutRedirect])

end Policy

/-- One rule of `BrowserConfiguration.errors`: its own three, then the policy's. -/
inductive ConfigurationError where
  | scope
  | pendingOperations
  | warningPercent
  | policy (rule : PolicyError)
  deriving DecidableEq, Repr

/--
The fields of a `BrowserConfiguration`. Its logout redirect is a plain
reference: it may be missing, but it is never an empty option.
-/
structure Configuration where
  scope : Option ScopeText
  allowedOrigins : Option (List (Option Uri))
  bindingCookieName : Option Str
  sessionCookieName : Option Str
  secureCookies : Bool
  cookieMaxAgeSeconds : Int
  maxPendingOperations : Int
  logoutRedirect : Option Redirect
  capacityWarningPercent : Int
  deriving DecidableEq, Repr

namespace Configuration

/--
What `BrowserConfiguration.errors` gives to `BrowserPolicyValidation.errors`:
its own settings, and `Some(logoutRedirect)`.
-/
def policy (configuration : Configuration) : Policy :=
  { bindingCookieName := configuration.bindingCookieName, sessionCookieName := configuration.sessionCookieName,
    allowedOrigins := configuration.allowedOrigins, secureCookies := configuration.secureCookies,
    cookieMaxAgeSeconds := configuration.cookieMaxAgeSeconds, logoutRedirect := .some configuration.logoutRedirect }

/-- What a configuration without errors satisfies. -/
def Valid (configuration : Configuration) : Prop :=
  IsScope configuration.scope ∧ 0 < configuration.maxPendingOperations ∧
    (0 < configuration.capacityWarningPercent ∧ configuration.capacityWarningPercent < 100) ∧
    configuration.policy.Valid

/-- `BrowserConfiguration.errors` -/
def errors (configuration : Configuration) : List ConfigurationError :=
  (if IsScope configuration.scope then [] else [.scope]) ++
    (if configuration.maxPendingOperations ≤ 0 then [.pendingOperations] else []) ++
    (if configuration.capacityWarningPercent ≤ 0 ∨ 100 ≤ configuration.capacityWarningPercent then
      [.warningPercent] else []) ++
    configuration.policy.errors.map .policy

/-- `BrowserConfiguration.create`: the configuration, or its errors. The constructor checks the same rules. -/
def create (configuration : Configuration) : Except (List ConfigurationError) Configuration :=
  if configuration.errors = [] then .ok configuration else .error configuration.errors

end Configuration

end SpoonbillCore.BrowserPolicy
