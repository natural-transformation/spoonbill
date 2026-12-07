import SpoonbillCore.BrowserPolicy.Configuration

/-!
# Browser policy and configuration: which error each rule reports

Each error of a list that `parse` or `create` returns names the rule that it
reports, and the errors come in the order of the error type, each at most
once (M1). `Invariants.lean` and `ConfigurationInvariants.lean` show that the
list is empty exactly when every rule holds.
-/

namespace SpoonbillCore.BrowserPolicy

/-- The errors of a policy, each once, in the order of `BrowserPolicyError`. -/
def allPolicyErrors : List PolicyError :=
  [.cookieName] ++ [.sameNames] ++ [.deviceCookie] ++ [.hostPrefix] ++ [.lifetime] ++ [.noOrigins] ++ [.origin] ++
    [.logoutRedirect]

/-- The errors of a configuration's own rules, each once, in the order of `BrowserConfigurationError`. -/
def allConfigurationErrors : List ConfigurationError :=
  [.scope] ++ ([.pendingOperations] ++ [.warningPercent]) ++ ([.missingPolicy] ++ [.missingRedirect])

private theorem broken_sublist {α : Type} {condition : Prop} [Decidable condition] {entry : α} :
    (if condition then [entry] else []).Sublist [entry] := by
  split <;> simp

private theorem kept_sublist {α : Type} {condition : Prop} [Decidable condition] {entry : α} :
    (if condition then [] else [entry]).Sublist [entry] := by
  split <;> simp

/-! ## The rules of `BrowserPolicy.parse` -/

/-- The rule that each error of `parse` reports, as a condition on the texts. -/
def Policy.Breaks (policy : Policy) : PolicyError → Prop
  | .cookieName => ¬(IsCookieName policy.bindingCookieName ∧ IsCookieName policy.sessionCookieName)
  | .sameNames => policy.bindingCookieName = policy.sessionCookieName
  | .deviceCookie => policy.bindingCookieName = some deviceCookie ∨ policy.sessionCookieName = some deviceCookie
  | .hostPrefix =>
    policy.secureCookies = false ∧ (HasHostPrefix policy.bindingCookieName ∨ HasHostPrefix policy.sessionCookieName)
  | .lifetime => policy.cookieMaxAgeSeconds ≤ 0 ∨ 31536000 < policy.cookieMaxAgeSeconds
  | .noOrigins => policy.origins = []
  | .origin => ¬∀ origin ∈ policy.origins, IsOrigin origin policy.secureCookies
  | .logoutRedirect => ¬policy.RedirectOk

/-- `parse` reports an error exactly when its rule is broken. -/
theorem Policy.mem_errors_iff {policy : Policy} {rule : PolicyError} :
    rule ∈ policy.errors ↔ policy.Breaks rule := by
  cases rule <;> simp [Policy.errors, Policy.Breaks]

/-- `parse` reports the errors in the order of the error type, each at most once. -/
theorem Policy.errors_sublist (policy : Policy) : policy.errors.Sublist allPolicyErrors := by
  unfold Policy.errors allPolicyErrors
  repeat' first | apply List.Sublist.append | exact broken_sublist | exact kept_sublist

/-! ## The rules of `BrowserPolicy.create` and the constructor -/

/-- The rule that each error of `create` reports, as a condition on the values. -/
def Settings.Breaks (settings : Settings) : PolicyError → Prop
  | .cookieName => ¬(settings.bindingCookieName.isSome ∧ settings.sessionCookieName.isSome)
  | .sameNames => settings.bindingText = settings.sessionText
  | .deviceCookie => settings.bindingText = some deviceCookie ∨ settings.sessionText = some deviceCookie
  | .hostPrefix =>
    settings.secureCookies = false ∧ (HasHostPrefix settings.bindingText ∨ HasHostPrefix settings.sessionText)
  | .lifetime => settings.cookieMaxAgeSeconds ≤ 0 ∨ 31536000 < settings.cookieMaxAgeSeconds
  | .noOrigins => settings.origins = []
  | .origin => ¬∀ origin ∈ settings.origins, AllowedOrigin origin settings.secureCookies
  | .logoutRedirect => ¬settings.RedirectOk

/-- `create` reports an error exactly when its rule is broken. -/
theorem Settings.mem_errors_iff {settings : Settings} {rule : PolicyError} :
    rule ∈ settings.errors ↔ settings.Breaks rule := by
  cases rule <;> simp [Settings.errors, Settings.Breaks]

/-- `create` reports the errors in the order of the error type, each at most once. -/
theorem Settings.errors_sublist (settings : Settings) : settings.errors.Sublist allPolicyErrors := by
  unfold Settings.errors allPolicyErrors
  repeat' first | apply List.Sublist.append | exact broken_sublist | exact kept_sublist

/-! ## The rules of `BrowserConfiguration.create` and the constructor -/

/-- The rule that each error of `create` reports. A configuration's values report no error of a policy. -/
def Configuration.Breaks (configuration : Configuration) : ConfigurationError → Prop
  | .scope => configuration.scope.isSome = false
  | .pendingOperations => configuration.maxPendingOperations ≤ 0
  | .warningPercent => configuration.capacityWarningPercent ≤ 0 ∨ 100 ≤ configuration.capacityWarningPercent
  | .missingPolicy => configuration.policy = none
  | .missingRedirect => configuration.policy.isSome ∧ ¬HasRedirect configuration.policy
  | .policy _ => False

/-- `create` reports an error exactly when its rule is broken. -/
theorem Configuration.mem_errors_iff {configuration : Configuration} {rule : ConfigurationError} :
    rule ∈ configuration.errors ↔ configuration.Breaks rule := by
  unfold Configuration.errors Configuration.limitErrors
  cases policy : configuration.policy <;> cases rule <;> simp [Configuration.Breaks, policy]

/-- `create` reports the errors in the order of the error type, each at most once. -/
theorem Configuration.errors_sublist (configuration : Configuration) :
    configuration.errors.Sublist allConfigurationErrors := by
  unfold Configuration.errors Configuration.limitErrors allConfigurationErrors
  apply List.Sublist.append
  · repeat' first | apply List.Sublist.append | exact broken_sublist | exact kept_sublist
  · cases configuration.policy with
    | none => simp
    | some _ =>
      simp only
      exact (kept_sublist).trans (by simp)

/-! ## The rules of `BrowserConfiguration.parse` -/

/-- The rule that each error of `parse` reports: its own three, then the policy's. -/
def ConfigurationText.Breaks (configuration : ConfigurationText) : ConfigurationError → Prop
  | .scope => ¬IsScope (some configuration.scope)
  | .pendingOperations => configuration.maxPendingOperations ≤ 0
  | .warningPercent => configuration.capacityWarningPercent ≤ 0 ∨ 100 ≤ configuration.capacityWarningPercent
  | .missingPolicy => False
  | .missingRedirect => False
  | .policy rule => configuration.policy.Breaks rule

/-- `parse` reports an error exactly when its rule is broken; it never reports a missing policy or redirect. -/
theorem ConfigurationText.mem_errors_iff {configuration : ConfigurationText} {rule : ConfigurationError} :
    rule ∈ configuration.errors ↔ configuration.Breaks rule := by
  unfold ConfigurationText.errors Configuration.limitErrors
  cases rule with
  | policy inner =>
    simp only [List.mem_append, List.mem_map, ConfigurationText.Breaks, ← Policy.mem_errors_iff]
    constructor
    · rintro ((h | h) | ⟨found, held, same⟩)
      · split at h <;> simp at h
      · simp at h
      · cases same; exact held
    · intro held; exact .inr ⟨inner, held, rfl⟩
  | _ => simp [ConfigurationText.Breaks]

/-- `parse` reports the errors in the order of the error type, each at most once. -/
theorem ConfigurationText.errors_sublist (configuration : ConfigurationText) :
    configuration.errors.Sublist
      ([.scope] ++ ([.pendingOperations] ++ [.warningPercent]) ++ allPolicyErrors.map .policy) := by
  unfold ConfigurationText.errors Configuration.limitErrors
  apply List.Sublist.append
  · repeat' first | apply List.Sublist.append | exact broken_sublist | exact kept_sublist
  · exact (Policy.errors_sublist configuration.policy).map _

end SpoonbillCore.BrowserPolicy
