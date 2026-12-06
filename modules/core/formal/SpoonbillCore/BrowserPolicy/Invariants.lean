import SpoonbillCore.BrowserPolicy
import SpoonbillCore.BrowserOrigin.Invariants

/-!
# Browser policy and configuration: invariants

A configuration without errors satisfies every rule, and what follows from the rules.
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

/-- The configuration has no error exactly when it is valid. -/
theorem Configuration.errors_nil_iff (configuration : Configuration) :
    configuration.errors = [] ↔ configuration.Valid := by
  unfold Configuration.errors Configuration.Valid
  simp only [List.append_eq_nil_iff, singleton_or_nil_eq_nil, nil_or_singleton_eq_nil, List.map_eq_nil_iff,
    Policy.errors_nil_iff]
  constructor
  · rintro ⟨⟨⟨scope, pending⟩, percent⟩, policy⟩
    exact ⟨scope, by omega, by omega, policy⟩
  · rintro ⟨scope, pending, percent, policy⟩
    exact ⟨⟨⟨scope, by omega⟩, by omega⟩, policy⟩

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

/-- A valid policy has at least one origin, two different cookie names, and a lifetime of at most a year. -/
theorem valid_policy_basics {policy : Policy} (valid : policy.Valid) :
    policy.origins ≠ [] ∧ policy.bindingCookieName ≠ policy.sessionCookieName ∧
      0 < policy.cookieMaxAgeSeconds ∧ policy.cookieMaxAgeSeconds ≤ 31536000 :=
  ⟨valid.2.2.2.2.2.1, valid.2.1, valid.2.2.2.2.1.1, valid.2.2.2.2.1.2⟩

/--
What the rule on a logout redirect accepts is a path as the rule reads one:
one leading slash and no second one after it, no backslash, no character at
or below the space, and no scheme or authority for `java.net.URI`. What a
browser does with such a text is not modelled.
-/
theorem redirect_is_relative_path {redirect : Option Redirect} (relative : IsRelativePath redirect) :
    ∃ value rest, redirect = some value ∧ value.text = 47 :: rest ∧ rest.head? ≠ some 47 ∧
      (∀ unit ∈ value.text, unit ≠ 92 ∧ 32 < unit) ∧ value.parsesRelative = true := by
  obtain ⟨value, same, head, noDouble, clean, parses⟩ := relative
  cases text : value.text with
  | nil => rw [text] at head; cases head
  | cons first rest =>
    rw [text] at head noDouble clean
    simp at head
    subst head
    refine ⟨value, rest, same, text, ?_, fun unit inside => clean unit (by rw [← text] at *; exact inside),
      parses⟩
    intro second
    cases rest with
    | nil => cases second
    | cons next tail =>
      simp at second
      subst second
      exact noDouble rfl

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
A valid configuration has a logout redirect, and it is a path as the rule
reads one: one leading slash and no second one after it, no backslash, no
character at or below the space, and no scheme or authority for
`java.net.URI`.
-/
theorem Configuration.redirect_is_relative_path {configuration : Configuration} (valid : configuration.Valid) :
    ∃ value rest, configuration.logoutRedirect = some value ∧ value.text = 47 :: rest ∧
      rest.head? ≠ some 47 ∧ (∀ unit ∈ value.text, unit ≠ 92 ∧ 32 < unit) ∧ value.parsesRelative = true := by
  have accepted : configuration.policy.RedirectOk := valid.2.2.2.2.2.2.2.2.2.2
  exact BrowserPolicy.redirect_is_relative_path accepted

/-! ## M5: names and tokens -/

/-- A token character is an ASCII letter, a digit, `_` or `-`, and nothing else. -/
theorem tokenChar_iff (unit : Nat) :
    TokenChar unit ↔
      (97 ≤ unit ∧ unit ≤ 122) ∨ (65 ≤ unit ∧ unit ≤ 90) ∨ (48 ≤ unit ∧ unit ≤ 57) ∨ unit = 95 ∨ unit = 45 :=
  Iff.rfl

/-- A token is exactly 43 token characters. -/
theorem token_iff (value : Option Str) :
    IsToken value ↔ ∃ text, value = some text ∧ text.length = 43 ∧ ∀ unit ∈ text, TokenChar unit :=
  Iff.rfl

/-- A cookie name is 1 to 80 token characters. -/
theorem cookieName_iff (value : Option Str) :
    IsCookieName value ↔
      ∃ text, value = some text ∧ 0 < text.length ∧ text.length ≤ 80 ∧ ∀ unit ∈ text, TokenChar unit :=
  Iff.rfl

/--
A scope is present, and each of its two parts is 1 to 96 characters that are
token characters or the full stop.
-/
theorem scope_iff (scope : Option ScopeText) :
    IsScope scope ↔
      ∃ present, scope = some present ∧
        (∃ realm, present.realm = some realm ∧ 0 < realm.length ∧ realm.length ≤ 96 ∧
          ∀ unit ∈ realm, TokenChar unit ∨ unit = 46) ∧
        (∃ name, present.cookieNamespace = some name ∧ 0 < name.length ∧ name.length ≤ 96 ∧
          ∀ unit ∈ name, TokenChar unit ∨ unit = 46) :=
  Iff.rfl

/--
A region id or a purpose starts with a lower-case letter. Up to 63 characters
follow, each a lower-case letter, a digit, `_`, `.` or `-`. So a name holds no
upper-case letter, no space and no control character.
-/
theorem name_iff (value : Option Str) :
    IsName value ↔
      ∃ first rest, value = some (first :: rest) ∧ (97 ≤ first ∧ first ≤ 122) ∧ rest.length ≤ 63 ∧
        ∀ unit ∈ rest, (97 ≤ unit ∧ unit ≤ 122) ∨ (48 ≤ unit ∧ unit ≤ 57) ∨ unit = 95 ∨ unit = 46 ∨ unit = 45 := by
  unfold IsName
  constructor
  · intro name
    split at name
    · rename_i first rest
      exact ⟨first, rest, rfl, name⟩
    · exact name.elim
  · rintro ⟨first, rest, rfl, name⟩
    exact name

/-- A token has exactly 43 characters, so it is never empty and never missing. -/
theorem token_length {value : Option Str} (token : IsToken value) : ∃ text, value = some text ∧ text.length = 43 := by
  obtain ⟨text, same, length, _⟩ := token
  exact ⟨text, same, length⟩

/-- A cookie name is a token character sequence: it holds none of the characters a cookie header separates on. -/
theorem cookieName_has_no_separator {value : Option Str} (name : IsCookieName value) :
    ∃ text, value = some text ∧ ∀ unit ∈ text, unit ≠ 59 ∧ unit ≠ 61 ∧ unit ≠ 44 ∧ unit ≠ 32 := by
  obtain ⟨text, same, _, _, characters⟩ := name
  refine ⟨text, same, fun unit inside => ?_⟩
  have allowed := characters unit inside
  unfold TokenChar Lower Upper Digit at allowed
  omega

/-- A region id or purpose has 1 to 64 characters. -/
theorem name_length {value : Option Str} (name : IsName value) :
    ∃ text, value = some text ∧ 0 < text.length ∧ text.length ≤ 64 := by
  obtain ⟨first, rest, same, _, short, _⟩ := (name_iff value).mp name
  exact ⟨first :: rest, same, by simp, by simp; omega⟩

/-- `parse` returns the text itself, and only for a name. -/
theorem parseName_ok_iff {value : Option Str} {name : Str} :
    parseName value = .ok name ↔ value = some name ∧ IsName value := by
  unfold parseName
  cases value with
  | none =>
    constructor
    · intro h; cases h
    · rintro ⟨h, _⟩; cases h
  | some text =>
    simp only
    split
    · rename_i valid
      constructor
      · intro h; cases h; exact ⟨rfl, valid⟩
      · rintro ⟨h, _⟩; cases h; rfl
    · rename_i invalid
      constructor
      · intro h; cases h
      · rintro ⟨h, valid⟩; cases h; exact absurd valid invalid

/-- `parse` refuses everything else, and always with `InvalidName`. -/
theorem parseName_error_iff {value : Option Str} {refusal : SensitivePresentation.SensitiveError} :
    parseName value = .error refusal ↔ refusal = .invalidName ∧ ¬IsName value := by
  unfold parseName
  cases value with
  | none =>
    constructor
    · intro h; cases h; exact ⟨rfl, fun name => name.elim⟩
    · rintro ⟨rfl, _⟩; rfl
  | some text =>
    simp only
    split
    · rename_i valid
      constructor
      · intro h; cases h
      · rintro ⟨_, invalid⟩; exact absurd valid invalid
    · rename_i invalid
      constructor
      · intro h; cases h; exact ⟨rfl, invalid⟩
      · rintro ⟨rfl, _⟩; rfl

/--
The constructor of a region id or a purpose builds exactly the names that
`parse` returns, so Java code that calls it builds no other text.
-/
theorem constructName_some_iff {value : Option Str} {name : Str} :
    constructName value = some name ↔ parseName value = .ok name := by
  rw [parseName_ok_iff]
  unfold constructName
  split
  · rename_i valid
    constructor
    · intro same; exact ⟨same, valid⟩
    · rintro ⟨same, _⟩; exact same
  · rename_i invalid
    constructor
    · intro h; cases h
    · rintro ⟨_, valid⟩; exact absurd valid invalid

/-- The constructor throws for every text that is not a name, also a missing one. -/
theorem constructName_none_iff {value : Option Str} : constructName value = none ↔ ¬IsName value := by
  unfold constructName
  split
  · rename_i valid
    constructor
    · intro missing
      subst missing
      exact absurd valid (fun name => name.elim)
    · intro invalid; exact absurd valid invalid
  · rename_i invalid
    exact ⟨fun _ => invalid, fun _ => rfl⟩

/-- Two region ids, or two purposes, are equal exactly when their names are. -/
theorem sameName_iff {left right : Str} : sameName left right = true ↔ left = right := by
  simp [sameName]

/--
A name equals an argument only when that is a name of its kind with the same
text: never a name of the other kind, its own text or a missing reference.
-/
theorem nameEqualsAny_iff {name : Str} {argument : NameArgument} :
    nameEqualsAny name argument = true ↔ argument = .name name := by
  cases argument with
  | name value =>
    simp only [nameEqualsAny, sameName_iff]
    constructor
    · intro same; rw [same]
    · intro same; cases same; rfl
  | other => simp [nameEqualsAny]

end SpoonbillCore.BrowserPolicy
