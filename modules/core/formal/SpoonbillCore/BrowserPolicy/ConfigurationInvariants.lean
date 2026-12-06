import SpoonbillCore.BrowserPolicy.Invariants

/-!
# Browser configuration: invariants

A configuration without errors satisfies every rule, and what `parse` builds
from texts is what `create` accepts (M1). A valid configuration holds a
logout redirect that the rule on a path accepts (M4).
-/

namespace SpoonbillCore.BrowserPolicy

private theorem singleton_or_nil_eq_nil {α : Type} {condition : Prop} [Decidable condition] {entry : α} :
    (if condition then [entry] else []) = [] ↔ ¬condition := by
  split <;> simp_all

private theorem nil_or_singleton_eq_nil {α : Type} {condition : Prop} [Decidable condition] {entry : α} :
    (if condition then [] else [entry]) = [] ↔ condition := by
  split <;> simp_all

/-! ## M1: no error means every rule holds -/

/-- The configuration has no error exactly when it is valid. -/
theorem Configuration.errors_nil_iff (configuration : Configuration) :
    configuration.errors = [] ↔ configuration.Valid := by
  unfold Configuration.errors Configuration.Valid Configuration.limitErrors
  cases policy : configuration.policy with
  | none =>
    simp only [List.append_eq_nil_iff, reduceCtorEq, and_false, false_iff]
    rintro ⟨_, _, _, ⟨_, missing, _⟩⟩
    cases missing
  | some present =>
    simp only [List.append_eq_nil_iff, singleton_or_nil_eq_nil, nil_or_singleton_eq_nil]
    constructor
    · rintro ⟨⟨scope, ⟨pending, percent⟩⟩, redirect⟩
      exact ⟨scope, by omega, by omega, redirect⟩
    · rintro ⟨scope, pending, percent, redirect⟩
      exact ⟨⟨scope, ⟨by omega, by omega⟩⟩, redirect⟩

/-- A configuration exists only when it is valid: `create` and the constructor refuse every other one. -/
theorem Configuration.create_ok_iff {configuration result : Configuration} :
    configuration.create = .ok result ↔ result = configuration ∧ configuration.Valid := by
  unfold Configuration.create
  split
  · rename_i clean
    constructor
    · intro h; cases h; exact ⟨rfl, (errors_nil_iff configuration).mp clean⟩
    · rintro ⟨rfl, _⟩; rfl
  · rename_i broken
    constructor
    · intro h; cases h
    · rintro ⟨_, valid⟩; exact absurd ((errors_nil_iff configuration).mpr valid) broken

/-- `create` reports the rules that are broken, and at least one. -/
theorem Configuration.create_error_iff {configuration : Configuration} {found : List ConfigurationError} :
    configuration.create = .error found ↔ found = configuration.errors ∧ found ≠ [] := by
  unfold Configuration.create
  split
  · rename_i clean
    constructor
    · intro h; cases h
    · rintro ⟨rfl, broken⟩; exact absurd clean broken
  · rename_i broken
    constructor
    · intro h; cases h; exact ⟨rfl, broken⟩
    · rintro ⟨rfl, _⟩; rfl

/-- The texts of a configuration have no error exactly when they are valid. -/
theorem ConfigurationText.errors_nil_iff (configuration : ConfigurationText) :
    configuration.errors = [] ↔ configuration.Valid := by
  unfold ConfigurationText.errors ConfigurationText.Valid Configuration.limitErrors
  simp only [List.append_eq_nil_iff, singleton_or_nil_eq_nil, nil_or_singleton_eq_nil, List.map_eq_nil_iff,
    Policy.errors_nil_iff]
  constructor
  · rintro ⟨⟨scope, ⟨pending, percent⟩⟩, policy⟩
    exact ⟨scope, by omega, by omega, policy⟩
  · rintro ⟨scope, pending, percent, policy⟩
    exact ⟨⟨scope, ⟨by omega, by omega⟩⟩, policy⟩

/-- `parse` builds the configuration of the texts exactly when they break no rule. -/
theorem ConfigurationText.parse_ok_iff {configuration : ConfigurationText} {result : Configuration} :
    configuration.parse = .ok result ↔ result = configuration.made ∧ configuration.Valid := by
  unfold ConfigurationText.parse
  split
  · rename_i clean
    constructor
    · intro h; cases h; exact ⟨rfl, (errors_nil_iff configuration).mp clean⟩
    · rintro ⟨rfl, _⟩; rfl
  · rename_i broken
    constructor
    · intro h; cases h
    · rintro ⟨_, valid⟩; exact absurd ((errors_nil_iff configuration).mpr valid) broken

/-- `parse` reports the rules that are broken, and at least one. -/
theorem ConfigurationText.parse_error_iff {configuration : ConfigurationText} {found : List ConfigurationError} :
    configuration.parse = .error found ↔ found = configuration.errors ∧ found ≠ [] := by
  unfold ConfigurationText.parse
  split
  · rename_i clean
    constructor
    · intro h; cases h
    · rintro ⟨rfl, broken⟩; exact absurd clean broken
  · rename_i broken
    constructor
    · intro h; cases h; exact ⟨rfl, broken⟩
    · rintro ⟨rfl, _⟩; rfl

/--
What `parse` builds from valid texts is a valid configuration of a valid
policy, so the constructors that `parse` calls never throw.
-/
theorem ConfigurationText.made_valid {configuration : ConfigurationText} (valid : configuration.Valid) :
    configuration.made.Valid ∧ configuration.policy.settings.Valid := by
  obtain ⟨scope, pending, percent, policy⟩ := valid
  refine ⟨⟨?_, pending, percent, ?_⟩, Policy.settings_valid policy⟩
  · cases found : Scope.parse configuration.scope with
    | some _ => simp [ConfigurationText.made, found]
    | none => exact absurd scope (Scope.parse_none_iff.mp found)
  · have redirect : IsRelativePath configuration.logoutRedirect := policy.2.2.2.2.2.2.2
    cases found : RelativePath.parse configuration.logoutRedirect with
    | some path =>
      refine ⟨configuration.policy.settings, rfl, path, ?_⟩
      simp [Policy.settings, ConfigurationText.policy, found]
    | none => exact absurd redirect (RelativePath.parse_none_iff.mp found)

/-! ## M4: the redirect of a configuration -/

/-- A valid configuration's policy holds a logout redirect, and it is a path that the rule accepts. -/
theorem Configuration.redirect_is_relative_path {configuration : Configuration} (valid : configuration.Valid) :
    ∃ policy path, configuration.policy = some policy ∧ policy.logoutRedirect = .some (some path) ∧
      IsRelativePath (some path.text) := by
  obtain ⟨policy, same, path, redirect⟩ := valid.2.2.2
  exact ⟨policy, path, same, redirect, path.valid⟩

/-- The texts of a valid configuration hold a redirect that the rule on a path accepts. -/
theorem ConfigurationText.redirect_is_relative_path {configuration : ConfigurationText}
    (valid : configuration.Valid) : IsRelativePath configuration.logoutRedirect :=
  valid.2.2.2.2.2.2.2.2.2.2

end SpoonbillCore.BrowserPolicy
