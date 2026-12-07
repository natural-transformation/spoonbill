import SpoonbillCore.BrowserPolicy

/-!
# Browser policy: invariants of names, tokens, scopes and paths

What the character rules accept (M5), and what `parse` and the constructor of
a cookie name, a path and a scope build.
-/

namespace SpoonbillCore.BrowserPolicy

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


/-! ## M5: what `parse` and the constructors build -/

/-- `CookieName.parse` and the constructor build a name exactly from a text that the rule accepts, and keep it. -/
theorem CookieName.parse_some_iff {value : Option Str} {name : CookieName} :
    CookieName.parse value = some name ↔ value = some name.text ∧ IsCookieName value := by
  unfold CookieName.parse
  cases value with
  | none => simp
  | some text =>
    simp only
    split
    · rename_i valid
      constructor
      · intro h; cases h; exact ⟨rfl, valid⟩
      · rintro ⟨same, _⟩; cases name; cases same; rfl
    · rename_i invalid
      constructor
      · intro h; cases h
      · rintro ⟨same, valid⟩; cases same; exact absurd valid invalid

/-- They refuse every other text, a missing one too. -/
theorem CookieName.parse_none_iff {value : Option Str} : CookieName.parse value = none ↔ ¬IsCookieName value := by
  unfold CookieName.parse
  cases value with
  | none => simp [IsCookieName, Present]
  | some text =>
    simp only
    split
    · rename_i valid
      exact ⟨fun h => (by cases h), fun invalid => absurd valid invalid⟩
    · rename_i invalid
      simp only [true_iff]
      exact invalid

/-- A name that `parse` builds has the text that it was given. -/
theorem CookieName.parse_text {value : Option Str} (name : IsCookieName value) :
    (CookieName.parse value).map (·.text) = value := by
  cases found : CookieName.parse value with
  | some made => rw [(CookieName.parse_some_iff.mp found).1]; rfl
  | none => exact absurd name (CookieName.parse_none_iff.mp found)

/-- `BrowserProviderScope.parse` and the constructor build a scope exactly from two valid parts, and keep them. -/
theorem Scope.parse_some_iff {text : ScopeText} {scope : Scope} :
    Scope.parse text = some scope ↔
      text = { realm := some scope.realm, cookieNamespace := some scope.cookieNamespace } ∧ IsScope (some text) := by
  unfold Scope.parse
  split
  · rename_i realm cookieNamespace
    split
    · rename_i valid
      constructor
      · intro h; cases h; exact ⟨rfl, ⟨_, rfl, valid⟩⟩
      · rintro ⟨same, _⟩; cases scope; cases same; rfl
    · rename_i invalid
      constructor
      · intro h; cases h
      · rintro ⟨same, ⟨_, present, valid⟩⟩; cases same; cases present; exact absurd valid invalid
  · rename_i missing
    constructor
    · intro h; cases h
    · rintro ⟨same, _⟩; exact absurd same (missing _ _)

/-- They refuse a scope with a part that is missing or breaks the rule. -/
theorem Scope.parse_none_iff {text : ScopeText} : Scope.parse text = none ↔ ¬IsScope (some text) := by
  unfold Scope.parse
  split
  · rename_i realm cookieNamespace
    split
    · rename_i valid
      exact ⟨fun h => (by cases h), fun invalid => absurd ⟨_, rfl, valid⟩ invalid⟩
    · rename_i invalid
      simp only [true_iff]
      rintro ⟨_, same, parts⟩
      cases same
      exact invalid parts
  · rename_i missing
    simp only [true_iff]
    rintro ⟨_, same, ⟨realm, realmSame, _⟩, ⟨name, nameSame, _⟩⟩
    cases same
    cases text
    simp only at realmSame nameSame
    subst realmSame nameSame
    exact missing realm name rfl

/--
Two cookie names of the model are equal exactly when their texts are, as
`sameName` compares them: the proof that a text is a name adds nothing.
-/
theorem CookieName.eq_iff {left right : CookieName} : left = right ↔ left.text = right.text := by
  cases left
  cases right
  simp

end SpoonbillCore.BrowserPolicy
