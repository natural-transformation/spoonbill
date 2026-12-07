import SpoonbillCore.BrowserPolicy.Configuration
import SpoonbillCore.BrowserPolicy.Names
import SpoonbillCore.BrowserPolicy.Paths
import SpoonbillCore.BrowserOrigin.Invariants

/-!
# Browser policy and configuration: invariants

A policy or a configuration without errors satisfies every rule, and what
follows from the rules. What `parse` builds from texts is what `create`
accepts, so the constructor that `parse` calls never throws.
-/

namespace SpoonbillCore.BrowserPolicy

/-! ## M1: no error means every rule holds -/

private theorem singleton_or_nil_eq_nil {α : Type} {condition : Prop} [Decidable condition] {entry : α} :
    (if condition then [entry] else []) = [] ↔ ¬condition := by
  split <;> simp_all

private theorem nil_or_singleton_eq_nil {α : Type} {condition : Prop} [Decidable condition] {entry : α} :
    (if condition then [] else [entry]) = [] ↔ condition := by
  split <;> simp_all

/-- The policy has no error exactly when it is valid. -/
theorem Policy.errors_nil_iff (policy : Policy) : policy.errors = [] ↔ policy.Valid := by
  unfold Policy.errors Policy.Valid
  simp only [List.append_eq_nil_iff, singleton_or_nil_eq_nil, nil_or_singleton_eq_nil]
  constructor
  · rintro ⟨⟨⟨⟨⟨⟨⟨names, distinct⟩, device⟩, host⟩, lifetime⟩, some⟩, origins⟩, redirect⟩
    refine ⟨names, distinct, ⟨fun h => device (.inl h), fun h => device (.inr h)⟩, ?_, by omega, some, origins,
      redirect⟩
    intro insecure
    exact ⟨fun h => host ⟨insecure, .inl h⟩, fun h => host ⟨insecure, .inr h⟩⟩
  · rintro ⟨names, distinct, device, host, lifetime, some, origins, redirect⟩
    refine ⟨⟨⟨⟨⟨⟨⟨names, distinct⟩, ?_⟩, ?_⟩, by omega⟩, some⟩, origins⟩, redirect⟩
    · rintro (h | h)
      · exact device.1 h
      · exact device.2 h
    · rintro ⟨insecure, h | h⟩
      · exact (host insecure).1 h
      · exact (host insecure).2 h

/-- The values have no error exactly when they are valid. -/
theorem Settings.errors_nil_iff (settings : Settings) : settings.errors = [] ↔ settings.Valid := by
  unfold Settings.errors Settings.Valid
  simp only [List.append_eq_nil_iff, singleton_or_nil_eq_nil, nil_or_singleton_eq_nil]
  constructor
  · rintro ⟨⟨⟨⟨⟨⟨⟨names, distinct⟩, device⟩, host⟩, lifetime⟩, some⟩, origins⟩, redirect⟩
    refine ⟨names, distinct, ⟨fun h => device (.inl h), fun h => device (.inr h)⟩, ?_, by omega, some, origins,
      redirect⟩
    intro insecure
    exact ⟨fun h => host ⟨insecure, .inl h⟩, fun h => host ⟨insecure, .inr h⟩⟩
  · rintro ⟨names, distinct, device, host, lifetime, some, origins, redirect⟩
    refine ⟨⟨⟨⟨⟨⟨⟨names, distinct⟩, ?_⟩, ?_⟩, by omega⟩, some⟩, origins⟩, redirect⟩
    · rintro (h | h)
      · exact device.1 h
      · exact device.2 h
    · rintro ⟨insecure, h | h⟩
      · exact (host insecure).1 h
      · exact (host insecure).2 h

/-- A policy exists only when it is valid: `create` and the constructor refuse every other one. -/
theorem Settings.create_ok_iff {settings : Settings} {result : PolicyValue} :
    settings.create = .ok result ↔ result.settings = settings ∧ settings.Valid := by
  unfold Settings.create
  split
  · rename_i clean
    constructor
    · intro h; cases h; exact ⟨rfl, (Settings.errors_nil_iff settings).mp clean⟩
    · rintro ⟨same, _⟩; cases result; cases same; rfl
  · rename_i broken
    constructor
    · intro h; cases h
    · rintro ⟨_, valid⟩; exact absurd ((Settings.errors_nil_iff settings).mpr valid) broken

/-- `create` reports the rules that are broken, and at least one. -/
theorem Settings.create_error_iff {settings : Settings} {found : List PolicyError} :
    settings.create = .error found ↔ found = settings.errors ∧ found ≠ [] := by
  unfold Settings.create
  split
  · rename_i clean
    constructor
    · intro h; cases h
    · rintro ⟨rfl, broken⟩; exact absurd clean broken
  · rename_i broken
    constructor
    · intro h; cases h; exact ⟨rfl, broken⟩
    · rintro ⟨rfl, _⟩; rfl

/-- Every policy is valid: its constructor checks its values. -/
theorem PolicyValue.settings_valid (policy : PolicyValue) : policy.settings.Valid :=
  (Settings.errors_nil_iff policy.settings).mp policy.valid

/-- An origin that `BrowserOrigin.parse` reads, as a policy holds it. -/
theorem PolicyOrigin.parse_of_ok {text : Option Str} {origin : BrowserOrigin.Origin}
    (found : BrowserOrigin.parse text = .ok origin) :
    ∃ held, PolicyOrigin.parse text = some held ∧ held.origin = origin := by
  unfold PolicyOrigin.parse
  split
  · rename_i other same
    rw [found] at same
    cases same
    exact ⟨_, rfl, rfl⟩
  · rename_i refusal same
    rw [found] at same
    cases same

/-- An origin that the rule on texts allows is one that the rule on values allows. -/
theorem allowedOrigin_of_isOrigin {text : Option Str} {secureCookies : Bool} (allowed : IsOrigin text secureCookies) :
    AllowedOrigin (allowedOrigin text secureCookies) secureCookies := by
  unfold IsOrigin at allowed
  split at allowed
  · rename_i origin found
    obtain ⟨held, parsed, same⟩ := PolicyOrigin.parse_of_ok found
    unfold allowedOrigin
    rw [parsed]
    subst same
    simp only [allowed, ↓reduceIte]
    exact ⟨held, rfl, allowed⟩
  · exact allowed.elim

/--
What `parse` builds from valid texts is a valid policy: `create` accepts it,
so the constructor that `parse` calls never throws.
-/
theorem Policy.settings_valid {policy : Policy} (valid : policy.Valid) : policy.settings.Valid := by
  obtain ⟨⟨bindingName, sessionName⟩, distinct, ⟨bindingDevice, sessionDevice⟩, host, lifetime, present, origins,
    redirect⟩ := valid
  have bindingText : policy.settings.bindingText = policy.bindingCookieName := CookieName.parse_text bindingName
  have sessionText : policy.settings.sessionText = policy.sessionCookieName := CookieName.parse_text sessionName
  have someOf : ∀ {value : Option Str}, IsCookieName value → (CookieName.parse value).isSome := by
    intro value name
    have := CookieName.parse_text name
    cases found : CookieName.parse value with
    | some _ => rfl
    | none => rw [found] at this; obtain ⟨_, same, _⟩ := name; rw [same] at this; cases this
  refine ⟨⟨someOf bindingName, someOf sessionName⟩, ?_, ?_, ?_, lifetime, ?_, ?_, ?_⟩
  · rw [bindingText, sessionText]; exact distinct
  · rw [bindingText, sessionText]; exact ⟨bindingDevice, sessionDevice⟩
  · rw [bindingText, sessionText]; exact host
  · intro empty
    apply present
    have : policy.settings.origins = policy.origins.map fun origin => allowedOrigin origin policy.secureCookies := rfl
    rw [this, List.map_eq_nil_iff] at empty
    exact empty
  · intro origin inside
    have : policy.settings.origins = policy.origins.map fun origin => allowedOrigin origin policy.secureCookies := rfl
    rw [this, List.mem_map] at inside
    obtain ⟨text, given, rfl⟩ := inside
    exact allowedOrigin_of_isOrigin (origins text given)
  · unfold Settings.RedirectOk
    unfold Policy.RedirectOk at redirect
    unfold Policy.settings
    cases given : policy.logoutRedirect with
    | null => rw [given] at redirect; exact redirect.elim
    | none => simp
    | some value =>
      rw [given] at redirect
      simp only
      cases found : RelativePath.parse value with
      | some _ => rfl
      | none => exact absurd redirect (RelativePath.parse_none_iff.mp found)

/--
`parse` builds the policy of the texts exactly when they break no rule: the
values that `parse` reads from them, which the constructor accepts.
-/
theorem Policy.parse_ok_iff {policy : Policy} {result : PolicyValue} :
    policy.parse = .ok result ↔ result.settings = policy.settings ∧ policy.Valid := by
  unfold Policy.parse
  split
  · rename_i clean
    have valid := (Policy.errors_nil_iff policy).mp clean
    rw [Settings.create_ok_iff]
    exact ⟨fun ⟨same, _⟩ => ⟨same, valid⟩, fun ⟨same, _⟩ => ⟨same, Policy.settings_valid valid⟩⟩
  · rename_i broken
    constructor
    · intro h; cases h
    · rintro ⟨_, valid⟩; exact absurd ((Policy.errors_nil_iff policy).mpr valid) broken

/-- `parse` reports the rules that are broken, and at least one. -/
theorem Policy.parse_error_iff {policy : Policy} {found : List PolicyError} :
    policy.parse = .error found ↔ found = policy.errors ∧ found ≠ [] := by
  unfold Policy.parse
  split
  · rename_i clean
    have created : policy.settings.errors = [] :=
      (Settings.errors_nil_iff policy.settings).mpr (Policy.settings_valid ((Policy.errors_nil_iff policy).mp clean))
    unfold Settings.create
    rw [dif_pos created]
    constructor
    · intro h; cases h
    · rintro ⟨rfl, broken⟩; exact absurd clean broken
  · rename_i broken
    constructor
    · intro h; cases h; exact ⟨rfl, broken⟩
    · rintro ⟨rfl, _⟩; rfl

/-- Texts that break no rule give a policy: the constructor that `parse` calls never throws. -/
theorem Policy.parse_of_valid {policy : Policy} (valid : policy.Valid) :
    ∃ result, policy.parse = .ok result ∧ result.settings = policy.settings := by
  have created : policy.settings.errors = [] :=
    (Settings.errors_nil_iff policy.settings).mpr (Policy.settings_valid valid)
  exact ⟨⟨policy.settings, created⟩, Policy.parse_ok_iff.mpr ⟨rfl, valid⟩, rfl⟩

/-! ## M2 to M4: what a valid configuration guarantees -/

/--
An allowed origin is one that `BrowserOrigin.parse` accepts: with secure
cookies an HTTPS origin, without them one on a loopback host.
-/
theorem origin_iff {text : Option Str} {secureCookies : Bool} :
    IsOrigin text secureCookies ↔
      ∃ origin, BrowserOrigin.parse text = .ok origin ∧
        ((secureCookies = true ∧ origin.scheme = .https) ∨
          (secureCookies = false ∧ origin.host ∈ BrowserOrigin.loopbackHosts)) := by
  unfold IsOrigin
  split
  · rename_i origin found
    rw [BrowserOrigin.allowedWith_iff]
    exact ⟨fun allowed => ⟨origin, found, allowed⟩, fun ⟨other, same, allowed⟩ => by
      rw [found] at same; cases same; exact allowed⟩
  · rename_i refusal found
    exact ⟨fun f => f.elim, fun ⟨_, same, _⟩ => by rw [found] at same; cases same⟩

/-- With secure cookies every allowed origin is an HTTPS origin as a browser writes it. -/
theorem secure_origins_are_https {policy : Policy} (valid : policy.Valid) (secure : policy.secureCookies = true)
    {text : Option Str} (allowed : text ∈ policy.origins) :
    ∃ origin, BrowserOrigin.parse text = .ok origin ∧ origin.scheme = .https := by
  obtain ⟨origin, found, rule⟩ := origin_iff.mp (valid.2.2.2.2.2.2.1 text allowed)
  refine ⟨origin, found, ?_⟩
  rcases rule with ⟨_, https⟩ | ⟨insecure, _⟩
  · exact https
  · rw [secure] at insecure; cases insecure

/-- Insecure cookies are allowed only when every origin is a loopback host, and never with a `__Host-` cookie. -/
theorem insecure_only_on_loopback {policy : Policy} (valid : policy.Valid)
    (insecure : policy.secureCookies = false) :
    (∀ text ∈ policy.origins, ∃ origin, BrowserOrigin.parse text = .ok origin ∧
      origin.host ∈ BrowserOrigin.loopbackHosts) ∧
      ¬HasHostPrefix policy.bindingCookieName ∧ ¬HasHostPrefix policy.sessionCookieName := by
  refine ⟨?_, valid.2.2.2.1 insecure⟩
  intro text allowed
  obtain ⟨origin, found, rule⟩ := origin_iff.mp (valid.2.2.2.2.2.2.1 text allowed)
  refine ⟨origin, found, ?_⟩
  rcases rule with ⟨secure, _⟩ | ⟨_, loopback⟩
  · rw [insecure] at secure; cases secure
  · exact loopback

/--
An allowed origin is exactly the text of its scheme, its host and its port: a
valid host and a port that the rule accepts, nothing else.
-/
theorem origin_is_exact {text : Option Str} {secureCookies : Bool} (allowed : IsOrigin text secureCookies) :
    ∃ value origin, text = some value ∧ BrowserOrigin.parse text = .ok origin ∧ value = origin.text ∧
      BrowserOrigin.ValidHost origin.host ∧
      BrowserOrigin.portOf origin.scheme origin.port = .ok origin.port := by
  obtain ⟨origin, found, _⟩ := origin_iff.mp allowed
  cases text with
  | none => cases found
  | some value =>
    obtain ⟨same, host, port⟩ := BrowserOrigin.parse_ok found
    exact ⟨value, origin, rfl, found, same, host, port⟩

/-- A name has the host prefix exactly when it is present and starts with `__Host-`. -/
theorem hasHostPrefix_iff (name : Option Str) :
    HasHostPrefix name ↔ ∃ rest, name = some (hostPrefix ++ rest) := by
  unfold HasHostPrefix Present
  constructor
  · rintro ⟨text, rfl, starts⟩
    exact ⟨text.drop 7, by rw [← starts, List.take_append_drop]⟩
  · rintro ⟨rest, rfl⟩
    exact ⟨hostPrefix ++ rest, rfl, by simp [hostPrefix]⟩

theorem hostPrefix_eq : hostPrefix = "__Host-".toList.map Char.toNat := by decide

/-- A valid policy has at least one origin, two different cookie names, and a lifetime of at most a year. -/
theorem valid_policy_basics {policy : Policy} (valid : policy.Valid) :
    policy.origins ≠ [] ∧ policy.bindingCookieName ≠ policy.sessionCookieName ∧
      0 < policy.cookieMaxAgeSeconds ∧ policy.cookieMaxAgeSeconds ≤ 31536000 :=
  ⟨valid.2.2.2.2.2.1, valid.2.1, valid.2.2.2.2.1.1, valid.2.2.2.2.1.2⟩

/--
A valid policy has a logout redirect option, which may be empty: the
completion transport has no redirect. One that it holds is accepted by the
rule on a redirect.
-/
theorem valid_policy_redirect {policy : Policy} (valid : policy.Valid) :
    policy.logoutRedirect = .none ∨ ∃ value, policy.logoutRedirect = .some value ∧ IsRelativePath value := by
  have accepted : policy.RedirectOk := valid.2.2.2.2.2.2.2
  unfold Policy.RedirectOk at accepted
  cases given : policy.logoutRedirect with
  | null => rw [given] at accepted; exact accepted.elim
  | none => exact .inl rfl
  | some value => rw [given] at accepted; exact .inr ⟨value, rfl, accepted⟩

/--
The rule on a policy's redirect accepts an empty option, and an option that
holds a path that the rule on paths accepts; nothing else.
-/
theorem Policy.redirectOk_iff (policy : Policy) :
    policy.RedirectOk ↔
      policy.logoutRedirect = .none ∨ ∃ value, policy.logoutRedirect = .some value ∧ IsRelativePath value := by
  unfold Policy.RedirectOk
  cases policy.logoutRedirect <;> simp

/-- The rule on the redirect of the values accepts an empty option, and an option that holds a path; nothing else. -/
theorem Settings.redirectOk_iff (settings : Settings) :
    settings.RedirectOk ↔
      settings.logoutRedirect = .none ∨ ∃ path, settings.logoutRedirect = .some (some path) := by
  unfold Settings.RedirectOk
  cases settings.logoutRedirect with
  | some value => cases value <;> simp
  | _ => simp

/-- With secure cookies every origin of a policy is an HTTPS origin. -/
theorem Settings.secure_origins_are_https {settings : Settings} (valid : settings.Valid)
    (secure : settings.secureCookies = true) {origin : Option PolicyOrigin} (held : origin ∈ settings.origins) :
    ∃ present, origin = some present ∧ present.origin.scheme = .https := by
  obtain ⟨present, same, allowed⟩ := valid.2.2.2.2.2.2.1 origin held
  rw [secure, BrowserOrigin.allowedWith_iff] at allowed
  rcases allowed with ⟨_, https⟩ | ⟨insecure, _⟩
  · exact ⟨present, same, https⟩
  · cases insecure

/-- Without secure cookies every origin of a policy is on a loopback host, and no name has the host prefix. -/
theorem Settings.insecure_only_on_loopback {settings : Settings} (valid : settings.Valid)
    (insecure : settings.secureCookies = false) :
    (∀ origin ∈ settings.origins, ∃ present, origin = some present ∧ present.origin.host ∈ BrowserOrigin.loopbackHosts) ∧
      ¬HasHostPrefix settings.bindingText ∧ ¬HasHostPrefix settings.sessionText := by
  refine ⟨?_, valid.2.2.2.1 insecure⟩
  intro origin held
  obtain ⟨present, same, allowed⟩ := valid.2.2.2.2.2.2.1 origin held
  rw [insecure, BrowserOrigin.allowedWith_iff] at allowed
  rcases allowed with ⟨secure, _⟩ | ⟨_, loopback⟩
  · cases secure
  · exact ⟨present, same, loopback⟩

/--
An `Origin` header is allowed exactly when it is the text of one of the
policy's origins, as a browser writes it (M2): no other spelling of the same
origin is.
-/
theorem Settings.allowsOrigin_iff {settings : Settings} {header : Option Str} :
    settings.allowsOrigin header = true ↔
      ∃ text origin, header = some text ∧ some origin ∈ settings.origins ∧ origin.origin.text = text := by
  cases header with
  | none => simp [Settings.allowsOrigin]
  | some text =>
    simp only [Settings.allowsOrigin, List.any_eq_true, beq_iff_eq, Option.some.injEq]
    constructor
    · rintro ⟨found, held, same⟩
      cases found with
      | none => cases same
      | some origin => exact ⟨text, origin, rfl, held, Option.some.inj same⟩
    · rintro ⟨_, origin, same, held, text⟩
      cases same
      exact ⟨some origin, held, by simp [text]⟩

/--
Every origin that a policy holds is one that `BrowserOrigin.parse` accepts as
its own text: a text as a browser writes it, with a valid host and a port that
the rule accepts (M2), so no two of them are spellings of one origin.
-/
theorem PolicyOrigin.is_exact (origin : PolicyOrigin) :
    BrowserOrigin.parse (some origin.origin.text) = .ok origin.origin ∧ BrowserOrigin.ValidHost origin.origin.host ∧
      BrowserOrigin.portOf origin.origin.scheme origin.origin.port = .ok origin.origin.port := by
  obtain ⟨_, host, port⟩ := BrowserOrigin.parse_ok origin.parsed
  exact ⟨origin.parsed, host, port⟩

/-- A policy has at least one origin, two different cookie names and a lifetime of at most a year. -/
theorem Settings.valid_basics {settings : Settings} (valid : settings.Valid) :
    settings.origins ≠ [] ∧ settings.bindingText ≠ settings.sessionText ∧
      0 < settings.cookieMaxAgeSeconds ∧ settings.cookieMaxAgeSeconds ≤ 31536000 :=
  ⟨valid.2.2.2.2.2.1, valid.2.1, valid.2.2.2.2.1.1, valid.2.2.2.2.1.2⟩

end SpoonbillCore.BrowserPolicy
