import SpoonbillCore.BrowserPolicy

/-!
# Browser policy: invariants of the rule on a path

What the rule on a logout redirect accepts (M4), and what `parse` and the
constructor of `OriginRelativePath` build.
-/

namespace SpoonbillCore.BrowserPolicy

/-! ## M4: the rule on a path -/

/-- `OriginRelativePath.parse` and the constructor build a path exactly from a text that the rule accepts. -/
theorem RelativePath.parse_some_iff {value : Option Str} {path : RelativePath} :
    RelativePath.parse value = some path ↔ value = some path.text ∧ IsRelativePath value := by
  unfold RelativePath.parse
  cases value with
  | none => simp
  | some text =>
    simp only
    split
    · rename_i valid
      constructor
      · intro h; cases h; exact ⟨rfl, valid⟩
      · rintro ⟨same, _⟩; cases path; cases same; rfl
    · rename_i invalid
      constructor
      · intro h; cases h
      · rintro ⟨same, valid⟩; cases same; exact absurd valid invalid

/-- They refuse every other text, a missing one too. -/
theorem RelativePath.parse_none_iff {value : Option Str} :
    RelativePath.parse value = none ↔ ¬IsRelativePath value := by
  unfold RelativePath.parse
  cases value with
  | none => simp [IsRelativePath, Present]
  | some text =>
    simp only
    split
    · rename_i valid
      exact ⟨fun h => (by cases h), fun invalid => absurd valid invalid⟩
    · rename_i invalid
      simp only [true_iff]
      exact invalid

/--
A character that the rule on a path allows is visible ASCII: from `!` to `~`,
and neither a backslash, a bracket nor `%`. So a path holds no space, no
control character, no DELETE and nothing beyond ASCII.
-/
theorem pathChar_visible {unit : Nat} (allowed : PathChar unit) :
    33 ≤ unit ∧ unit ≤ 126 ∧ unit ≠ 92 ∧ unit ≠ 91 ∧ unit ≠ 93 ∧ unit ≠ 37 := by
  unfold PathChar Lower Upper Digit at allowed
  simp only [List.mem_cons, List.not_mem_nil, or_false] at allowed
  omega

/--
A path character is a letter, a digit, or one of `-._~!$&'()*+,;=:@/?#`, and
nothing else.
-/
theorem pathChar_iff (unit : Nat) :
    PathChar unit ↔
      (97 ≤ unit ∧ unit ≤ 122) ∨ (65 ≤ unit ∧ unit ≤ 90) ∨ (48 ≤ unit ∧ unit ≤ 57) ∨
        unit ∈ [45, 46, 95, 126, 33, 36, 38, 39, 40, 41, 42, 43, 44, 59, 61, 58, 64, 47, 63, 35] :=
  Iff.rfl

/-- A hex digit of an escape is a digit or one of `a` to `f` in either case, and nothing else. -/
theorem hexChar_iff (unit : Nat) :
    HexChar unit ↔ (48 ≤ unit ∧ unit ≤ 57) ∨ (97 ≤ unit ∧ unit ≤ 102) ∨ (65 ≤ unit ∧ unit ≤ 70) :=
  Iff.rfl

/--
`characters` accepts a `%` exactly when two hex digits follow it and it
accepts the rest: so it accepts every escape of two hex digits.
-/
theorem pathCharacters_escape_iff {high low : Nat} {rest : Str} :
    pathCharacters (37 :: high :: low :: rest) = true ↔ HexChar high ∧ HexChar low ∧ pathCharacters rest = true := by
  simp [pathCharacters, and_assoc]

/--
`characters` accepts a character other than `%` exactly when the rule allows
it and `characters` accepts the rest.
-/
theorem pathCharacters_unit_iff {unit : Nat} {rest : Str} (notPercent : unit ≠ 37) :
    pathCharacters (unit :: rest) = true ↔ PathChar unit ∧ pathCharacters rest = true := by
  rw [pathCharacters.eq_4 unit rest (fun _ _ _ percent _ => notPercent percent) notPercent]
  simp

/-- `characters` accepts every text of characters that the rule allows and that holds no `%`. -/
theorem pathCharacters_of_units {text : Str} (allowed : ∀ unit ∈ text, PathChar unit ∧ unit ≠ 37) :
    pathCharacters text = true := by
  induction text with
  | nil => rfl
  | cons unit rest more =>
    have head := allowed unit (by simp)
    rw [pathCharacters.eq_4 unit rest (fun _ _ _ percent _ => head.2 percent) head.2]
    simp only [Bool.and_eq_true, decide_eq_true_eq]
    exact ⟨head.1, more fun other inside => allowed other (by simp [inside])⟩

/-- In a text that `characters` accepts, each `%` starts an escape: two hex digits follow it. -/
theorem pathCharacters_escape {text : Str} (accepted : pathCharacters text = true) :
    ∀ front rest, text = front ++ 37 :: rest →
      ∃ high low tail, rest = high :: low :: tail ∧ HexChar high ∧ HexChar low := by
  induction text using pathCharacters.induct with
  | case1 =>
    intro front rest same
    cases front <;> simp at same
  | case2 high low tail more =>
    simp only [pathCharacters, Bool.and_eq_true, decide_eq_true_eq] at accepted
    obtain ⟨⟨highHex, lowHex⟩, tailOk⟩ := accepted
    intro front rest same
    match front, same with
    | [], same =>
      simp only [List.nil_append, List.cons.injEq] at same
      obtain ⟨_, rfl⟩ := same
      exact ⟨high, low, tail, rfl, highHex, lowHex⟩
    | [_], same =>
      simp only [List.cons_append, List.nil_append, List.cons.injEq] at same
      obtain ⟨_, rfl, _⟩ := same
      exact absurd highHex (by decide)
    | [_, _], same =>
      simp only [List.cons_append, List.nil_append, List.cons.injEq] at same
      obtain ⟨_, _, rfl, _⟩ := same
      exact absurd lowHex (by decide)
    | _ :: _ :: _ :: front', same =>
      simp only [List.cons_append, List.cons.injEq] at same
      obtain ⟨_, _, _, rest'⟩ := same
      exact more tailOk front' rest rest'
  | case3 tail short =>
    simp [pathCharacters] at accepted
  | case4 unit tail notEscape notPercent more =>
    rw [pathCharacters.eq_4 unit tail notEscape notPercent] at accepted
    simp only [Bool.and_eq_true, decide_eq_true_eq] at accepted
    intro front rest same
    match front, same with
    | [], same =>
      simp only [List.nil_append, List.cons.injEq] at same
      exact absurd same.1 notPercent
    | _ :: front', same =>
      simp only [List.cons_append, List.cons.injEq] at same
      exact more accepted.2 front' rest same.2

/-- Each character of a text that `characters` accepts is one that the rule allows, or `%`. -/
theorem pathCharacters_units {text : Str} (accepted : pathCharacters text = true) :
    ∀ unit ∈ text, PathChar unit ∨ unit = 37 := by
  induction text using pathCharacters.induct with
  | case1 => intro unit inside; cases inside
  | case2 high low rest more =>
    simp only [pathCharacters, Bool.and_eq_true, decide_eq_true_eq] at accepted
    obtain ⟨⟨highHex, lowHex⟩, restOk⟩ := accepted
    intro unit inside
    simp only [List.mem_cons] at inside
    have hexAllowed : ∀ {digit : Nat}, HexChar digit → PathChar digit := by
      intro digit hex
      unfold HexChar Digit at hex
      unfold PathChar Lower Upper Digit
      omega
    rcases inside with same | same | same | inside
    · exact .inr same
    · rw [same]; exact .inl (hexAllowed highHex)
    · rw [same]; exact .inl (hexAllowed lowHex)
    · exact more restOk unit inside
  | case3 rest short =>
    simp [pathCharacters] at accepted
  | case4 unit rest notEscape notPercent more =>
    rw [pathCharacters.eq_4 unit rest notEscape notPercent] at accepted
    simp only [Bool.and_eq_true, decide_eq_true_eq] at accepted
    obtain ⟨allowed, restOk⟩ := accepted
    intro other inside
    simp only [List.mem_cons] at inside
    rcases inside with same | inside
    · rw [same]; exact .inl allowed
    · exact more restOk other inside

/--
What the rule on a path accepts: one leading slash and no second one after
it, at most one `#`, and characters that the rule allows or `%`. So by
`pathChar_visible` it holds no backslash, no bracket, no space, no control
character, no DELETE and nothing beyond ASCII. What a browser does with such
a text is not modelled.
-/
theorem redirect_is_relative_path {value : Option Str} (relative : IsRelativePath value) :
    ∃ text rest, value = some text ∧ text = 47 :: rest ∧ rest.head? ≠ some 47 ∧ text.count 35 ≤ 1 ∧
      ∀ unit ∈ text, PathChar unit ∨ unit = 37 := by
  obtain ⟨text, same, head, noDouble, hashes, characters⟩ := relative
  cases text with
  | nil => cases head
  | cons first rest =>
    simp only [List.head?_cons, Option.some.injEq] at head
    subst head
    refine ⟨47 :: rest, rest, same, rfl, ?_, hashes, pathCharacters_units characters⟩
    intro second
    cases rest with
    | nil => cases second
    | cons next tail =>
      simp only [List.head?_cons, Option.some.injEq] at second
      subst second
      exact noDouble rfl

/--
The rule accepts every text that starts with one slash, has no second one
right after it, holds at most one `#`, and holds only characters that the rule
allows and no `%`.
-/
theorem relative_path_of_units {text rest : Str} (start : text = 47 :: rest) (second : rest.head? ≠ some 47)
    (hashes : text.count 35 ≤ 1) (allowed : ∀ unit ∈ text, PathChar unit ∧ unit ≠ 37) :
    IsRelativePath (some text) := by
  refine ⟨text, rfl, by simp [start], ?_, hashes, pathCharacters_of_units allowed⟩
  subst start
  cases rest with
  | nil => simp
  | cons next tail =>
    intro same
    simp only [List.take_succ_cons, List.take_zero, List.cons.injEq] at same
    exact second (by simp [same.2.1])

/-- In a path that the rule accepts, each `%` starts an escape of two hex digits. -/
theorem relative_path_escapes {text : Str} (relative : IsRelativePath (some text)) :
    ∀ front rest, text = front ++ 37 :: rest →
      ∃ high low tail, rest = high :: low :: tail ∧ HexChar high ∧ HexChar low := by
  obtain ⟨_, same, _, _, _, characters⟩ := relative
  cases same
  exact pathCharacters_escape characters

/-- Two paths of the model are equal exactly when their texts are, as `sameName` compares them. -/
theorem RelativePath.eq_iff {left right : RelativePath} : left = right ↔ left.text = right.text := by
  cases left
  cases right
  simp

/--
`OriginRelativePath.Root`: the path `/`. It stands after the theorems on the
rule, so that a change of the rule breaks them before this proof.
-/
def RelativePath.root : RelativePath := { text := [47], valid := by decide }

end SpoonbillCore.BrowserPolicy
