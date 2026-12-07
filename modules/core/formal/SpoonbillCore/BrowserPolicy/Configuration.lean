import SpoonbillCore.BrowserPolicy
import SpoonbillCore.BrowserOrigin.Invariants

/-!
# Browser policy and configuration

Model of `BrowserPolicy.scala` and of `BrowserConfiguration` in
`BrowserConfiguration.scala`. Each has two factories: `parse` reads texts,
and `create` takes values that their own constructors checked. The
constructor of each checks what `create` checks.
-/

namespace SpoonbillCore.BrowserPolicy

/-! ## `BrowserPolicy.parse`: the rules on texts -/

/-- The inputs of `BrowserPolicy.parse`. A missing origin set is `none`; a missing origin is `none`. -/
structure Policy where
  bindingCookieName : Option Str
  sessionCookieName : Option Str
  allowedOrigins : Option (List (Option Str))
  secureCookies : Bool
  cookieMaxAgeSeconds : Int
  logoutRedirect : RawOption Str
  deriving DecidableEq, Repr

namespace Policy

/-- `Option(allowedOrigins).getOrElse(Set.empty)` -/
def origins (policy : Policy) : List (Option Str) := policy.allowedOrigins.getD []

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

/--
The rules of `BrowserPolicy.parse`: one entry for each rule that the texts
break, in order. The two names are compared as texts.
-/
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

/-! ## `BrowserPolicy.create` and the constructor: the rules on values -/

/-- An origin that `BrowserOrigin.parse` built from a text is the one it builds from its own text. -/
theorem parse_own_text {text : Option Str} {origin : BrowserOrigin.Origin}
    (found : BrowserOrigin.parse text = .ok origin) : BrowserOrigin.parse (some origin.text) = .ok origin := by
  cases text with
  | none => cases found
  | some value =>
    obtain ⟨same, _, _⟩ := BrowserOrigin.parse_ok found
    rw [← same]
    exact found

/--
A `BrowserOrigin` as a policy holds one: the origin that `parse` builds from
its own text, as the constructor of `BrowserOrigin` checks.
-/
structure PolicyOrigin where
  origin : BrowserOrigin.Origin
  parsed : BrowserOrigin.parse (some origin.text) = .ok origin
  deriving DecidableEq, Repr

/-- `BrowserOrigin.parse` and the constructor, as a policy holds the origin: `none` where it refuses the text. -/
def PolicyOrigin.parse (text : Option Str) : Option PolicyOrigin :=
  match found : BrowserOrigin.parse text with
  | .ok origin => some { origin, parsed := parse_own_text found }
  | .error _ => none

/-- An allowed origin as `create` takes it: `none` for a missing one. -/
def AllowedOrigin (origin : Option PolicyOrigin) (secureCookies : Bool) : Prop :=
  Present (fun present => present.origin.AllowedWith secureCookies) origin

instance (origin : Option PolicyOrigin) (secureCookies : Bool) :
    Decidable (AllowedOrigin origin secureCookies) := by
  unfold AllowedOrigin; infer_instance

/-- The fields of a `BrowserPolicy`, as `create` and the constructor take them. -/
structure Settings where
  bindingCookieName : Option CookieName
  sessionCookieName : Option CookieName
  allowedOrigins : Option (List (Option PolicyOrigin))
  secureCookies : Bool
  cookieMaxAgeSeconds : Int
  logoutRedirect : RawOption RelativePath
  deriving DecidableEq, Repr

namespace Settings

/-- The texts of the two names, which the rules compare: `none` for a missing name. -/
def bindingText (settings : Settings) : Option Str := settings.bindingCookieName.map (·.text)

def sessionText (settings : Settings) : Option Str := settings.sessionCookieName.map (·.text)

def origins (settings : Settings) : List (Option PolicyOrigin) := settings.allowedOrigins.getD []

/-- `Option(logoutRedirect).filterNot(_.contains(null))` is present. -/
def RedirectOk (settings : Settings) : Prop :=
  match settings.logoutRedirect with
  | .null => False
  | .none => True
  | .some value => value.isSome

instance (settings : Settings) : Decidable settings.RedirectOk := by
  unfold RedirectOk
  cases settings.logoutRedirect <;> infer_instance

/-- What a policy satisfies: the negation of each rule. -/
def Valid (settings : Settings) : Prop :=
  (settings.bindingCookieName.isSome ∧ settings.sessionCookieName.isSome) ∧
    settings.bindingText ≠ settings.sessionText ∧
    (settings.bindingText ≠ some deviceCookie ∧ settings.sessionText ≠ some deviceCookie) ∧
    (settings.secureCookies = false →
      ¬HasHostPrefix settings.bindingText ∧ ¬HasHostPrefix settings.sessionText) ∧
    (0 < settings.cookieMaxAgeSeconds ∧ settings.cookieMaxAgeSeconds ≤ 31536000) ∧
    settings.origins ≠ [] ∧ (∀ origin ∈ settings.origins, AllowedOrigin origin settings.secureCookies) ∧
    settings.RedirectOk

/-- The rules of `create` and of the constructor: those of `parse`, read on values. -/
def errors (settings : Settings) : List PolicyError :=
  (if settings.bindingCookieName.isSome ∧ settings.sessionCookieName.isSome then [] else [.cookieName]) ++
    (if settings.bindingText = settings.sessionText then [.sameNames] else []) ++
    (if settings.bindingText = some deviceCookie ∨ settings.sessionText = some deviceCookie then
      [.deviceCookie] else []) ++
    (if settings.secureCookies = false ∧
        (HasHostPrefix settings.bindingText ∨ HasHostPrefix settings.sessionText) then
      [.hostPrefix] else []) ++
    (if settings.cookieMaxAgeSeconds ≤ 0 ∨ 31536000 < settings.cookieMaxAgeSeconds then [.lifetime] else []) ++
    (if settings.origins = [] then [.noOrigins] else []) ++
    (if ∀ origin ∈ settings.origins, AllowedOrigin origin settings.secureCookies then [] else [.origin]) ++
    (if settings.RedirectOk then [] else [.logoutRedirect])

/--
`BrowserPolicy.allowsOrigin`: an `Origin` header is allowed exactly when it is
the text of one of the origins. A missing header is not.
-/
def allowsOrigin (settings : Settings) (header : Option Str) : Bool :=
  match header with
  | none => false
  | some text => settings.origins.any fun origin => origin.map (·.origin.text) == some text

end Settings

/-- A `BrowserPolicy`: values that break no rule, as its constructor checks them. -/
structure PolicyValue where
  settings : Settings
  valid : settings.errors = []
  deriving DecidableEq, Repr

/-- `BrowserPolicy.create`: the policy of the values, or each rule that they break. The constructor checks the same rules. -/
def Settings.create (settings : Settings) : Except (List PolicyError) PolicyValue :=
  if valid : settings.errors = [] then .ok { settings, valid } else .error settings.errors

/-- An origin text that `parse` reads and the cookie setting allows, or `none`. -/
def allowedOrigin (text : Option Str) (secureCookies : Bool) : Option PolicyOrigin :=
  match PolicyOrigin.parse text with
  | some origin => if origin.origin.AllowedWith secureCookies then some origin else none
  | none => none

namespace Policy

/-- What `parse` builds from the texts: each part as its own factory reads it. -/
def settings (policy : Policy) : Settings :=
  { bindingCookieName := CookieName.parse policy.bindingCookieName,
    sessionCookieName := CookieName.parse policy.sessionCookieName,
    allowedOrigins := some (policy.origins.map fun origin => allowedOrigin origin policy.secureCookies),
    secureCookies := policy.secureCookies, cookieMaxAgeSeconds := policy.cookieMaxAgeSeconds,
    logoutRedirect :=
      match policy.logoutRedirect with
      | .null => .null
      | .none => .none
      | .some value => .some (RelativePath.parse value) }

/--
`BrowserPolicy.parse`: the policy of the texts, or each rule that they break.
Texts that break no rule give values that the constructor checks again, as
`create` does.
-/
def parse (policy : Policy) : Except (List PolicyError) PolicyValue :=
  if policy.errors = [] then policy.settings.create else .error policy.errors

end Policy

/-! ## `BrowserConfiguration` -/

/-- One rule of a configuration: its own five, then the policy's. -/
inductive ConfigurationError where
  | scope
  | pendingOperations
  | warningPercent
  | missingPolicy
  | missingRedirect
  | policy (rule : PolicyError)
  deriving DecidableEq, Repr

/--
The fields of a `BrowserConfiguration`, as `create` and the constructor take
them. A scope and a policy here are ones that their own constructors built.
-/
structure Configuration where
  scope : Option Scope
  policy : Option PolicyValue
  maxPendingOperations : Int
  capacityWarningPercent : Int
  deriving DecidableEq, Repr

namespace Configuration

/-- The rules that the two numbers break, in order. -/
def limitErrors (pending percent : Int) : List ConfigurationError :=
  (if pending ≤ 0 then [.pendingOperations] else []) ++
    (if percent ≤ 0 ∨ 100 ≤ percent then [.warningPercent] else [])

/-- The policy is present and holds a logout redirect. -/
def HasRedirect (policy : Option PolicyValue) : Prop :=
  Present (fun present => ∃ path, present.settings.logoutRedirect = .some (some path)) policy

instance (policy : Option PolicyValue) : Decidable (HasRedirect policy) := by
  unfold HasRedirect Present
  match policy with
  | none => exact isFalse (fun ⟨_, missing, _⟩ => by cases missing)
  | some present =>
    match given : present.settings.logoutRedirect with
    | .some (some path) => exact isTrue ⟨present, rfl, path, given⟩
    | .some none => exact isFalse (fun ⟨_, same, _, has⟩ => by cases same; rw [given] at has; cases has)
    | .none => exact isFalse (fun ⟨_, same, _, has⟩ => by cases same; rw [given] at has; cases has)
    | .null => exact isFalse (fun ⟨_, same, _, has⟩ => by cases same; rw [given] at has; cases has)

/-- What a configuration satisfies. -/
def Valid (configuration : Configuration) : Prop :=
  configuration.scope.isSome ∧ 0 < configuration.maxPendingOperations ∧
    (0 < configuration.capacityWarningPercent ∧ configuration.capacityWarningPercent < 100) ∧
    HasRedirect configuration.policy

/--
The rules of `create` and of the constructor: a scope and a policy check
themselves, so what is left is that both are present and the policy holds a
redirect.
-/
def errors (configuration : Configuration) : List ConfigurationError :=
  (if configuration.scope.isSome then [] else [.scope]) ++
    limitErrors configuration.maxPendingOperations configuration.capacityWarningPercent ++
    (match configuration.policy with
      | none => [.missingPolicy]
      | some _ => if HasRedirect configuration.policy then [] else [.missingRedirect])

/-- `BrowserConfiguration.create`: the configuration, or its errors. -/
def create (configuration : Configuration) : Except (List ConfigurationError) Configuration :=
  if configuration.errors = [] then .ok configuration else .error configuration.errors

end Configuration

/--
The inputs of `BrowserConfiguration.parse`: the two parts of the scope, the
texts of the policy, the two numbers, and the redirect as a plain reference,
which may be missing but is never an empty option.
-/
structure ConfigurationText where
  scope : ScopeText
  allowedOrigins : Option (List (Option Str))
  bindingCookieName : Option Str
  sessionCookieName : Option Str
  secureCookies : Bool
  cookieMaxAgeSeconds : Int
  maxPendingOperations : Int
  logoutRedirect : Option Str
  capacityWarningPercent : Int
  deriving DecidableEq, Repr

namespace ConfigurationText

/-- What `parse` gives to `BrowserPolicy.parse`: its own texts, and `Some(logoutRedirect)`. -/
def policy (configuration : ConfigurationText) : Policy :=
  { bindingCookieName := configuration.bindingCookieName, sessionCookieName := configuration.sessionCookieName,
    allowedOrigins := configuration.allowedOrigins, secureCookies := configuration.secureCookies,
    cookieMaxAgeSeconds := configuration.cookieMaxAgeSeconds, logoutRedirect := .some configuration.logoutRedirect }

/-- What texts without errors satisfy. -/
def Valid (configuration : ConfigurationText) : Prop :=
  IsScope (some configuration.scope) ∧ 0 < configuration.maxPendingOperations ∧
    (0 < configuration.capacityWarningPercent ∧ configuration.capacityWarningPercent < 100) ∧
    configuration.policy.Valid

/-- The rules of `BrowserConfiguration.parse`: the scope, the two numbers, then the policy's. -/
def errors (configuration : ConfigurationText) : List ConfigurationError :=
  (if IsScope (some configuration.scope) then [] else [.scope]) ++
    Configuration.limitErrors configuration.maxPendingOperations configuration.capacityWarningPercent ++
    configuration.policy.errors.map .policy

/-- What `parse` builds of a policy: the scope as its own factory reads it, the policy, and the two numbers. -/
def made (configuration : ConfigurationText) (policy : PolicyValue) : Configuration :=
  { scope := Scope.parse configuration.scope, policy := some policy,
    maxPendingOperations := configuration.maxPendingOperations,
    capacityWarningPercent := configuration.capacityWarningPercent }

/--
`BrowserConfiguration.parse`: the configuration of the texts, or each rule
that they break. Texts that break no rule give the policy that
`BrowserPolicy.parse` builds of them.
-/
def parse (configuration : ConfigurationText) : Except (List ConfigurationError) Configuration :=
  if configuration.errors = [] then
    match configuration.policy.parse with
    | .ok policy => .ok (configuration.made policy)
    | .error broken => .error (broken.map .policy)
  else .error configuration.errors

end ConfigurationText

end SpoonbillCore.BrowserPolicy
