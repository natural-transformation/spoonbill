import SpoonbillCore.BrowserOrigin.Reading

/-!
# Browser origin: every text of the rule is accepted, and a refusal says which part is wrong

`Invariants.lean` says what an accepted text is. These say the converse, that
`parse` accepts every text of that form, and which refusal each other text
gets.
-/

namespace SpoonbillCore.BrowserOrigin

/-- No port text is no port. -/
theorem portOf_none (scheme : Scheme) : portOf scheme none = .ok none := rfl

/-- A missing text is refused as missing. -/
theorem parse_none : parse none = .error .missing := rfl

/--
A text is accepted exactly when it is a scheme, a valid host that ends with a
closing bracket when it starts with an opening one, and a port that `portOf`
accepts.
-/
theorem parse_ok_iff {text : Str} {origin : Origin} :
    parse (some text) = .ok origin ↔
      text = origin.text ∧ ValidHost origin.host ∧ (origin.host.head? = some 91 → origin.host.getLast? = some 93) ∧
        portOf origin.scheme origin.port = .ok origin.port := by
  constructor
  · intro ok
    obtain ⟨textEq, valid, port⟩ := parse_ok ok
    refine ⟨textEq, valid, ?_, port⟩
    cases schemeEq : schemeOf text with
    | none => simp [parse, schemeEq] at ok
    | some pair =>
      obtain ⟨scheme, rest⟩ := pair
      simp only [parse, schemeEq] at ok
      cases authorityEq : authority rest with
      | error refusal => rw [authorityEq] at ok; cases ok
      | ok parts =>
        obtain ⟨host, portText⟩ := parts
        rw [authorityEq] at ok
        simp only at ok
        split at ok
        · cases portEq : portOf scheme portText with
          | error refusal => rw [portEq] at ok; cases ok
          | ok kept =>
            rw [portEq] at ok
            simp only [Except.map, Except.ok.injEq] at ok
            subst ok
            exact authority_closed authorityEq
        · cases ok
  · rintro ⟨textEq, valid, closed, port⟩
    rw [textEq, Origin.text, List.append_assoc]
    simp only [parse, schemeOf_text, authority_parts _ valid closed]
    simp only [if_pos valid, port, Except.map]

/-- A text without a scheme is refused for its scheme, and no other text is. -/
theorem parse_scheme_iff {text : Str} :
    parse (some text) = .error .scheme ↔ ¬httpsPrefix <+: text ∧ ¬httpPrefix <+: text := by
  have none_iff : schemeOf text = none ↔ ¬httpsPrefix <+: text ∧ ¬httpPrefix <+: text := by
    unfold schemeOf
    by_cases https : httpsPrefix.isPrefixOf text = true
    · simp [https, List.isPrefixOf_iff_prefix.mp https]
    · by_cases http : httpPrefix.isPrefixOf text = true
      · simp [https, http, List.isPrefixOf_iff_prefix.mp http]
      · simp only [https, http, Bool.false_eq_true, if_false, true_iff]
        exact ⟨fun h => https (List.isPrefixOf_iff_prefix.mpr h), fun h => http (List.isPrefixOf_iff_prefix.mpr h)⟩
  rw [← none_iff]
  cases schemeEq : schemeOf text with
  | none => simp [parse, schemeEq]
  | some pair =>
    obtain ⟨scheme, rest⟩ := pair
    simp only [reduceCtorEq, iff_false]
    simp only [parse, schemeEq]
    intro refused
    cases authorityEq : authority rest with
    | error refusal =>
      rw [authorityEq] at refused
      cases refused
      cases authority_error authorityEq
    | ok parts =>
      obtain ⟨host, portText⟩ := parts
      rw [authorityEq] at refused
      simp only at refused
      split at refused
      · cases portEq : portOf scheme portText with
        | error refusal =>
          rw [portEq] at refused
          cases refused
          cases portOf_error portEq
        | ok kept => rw [portEq] at refused; cases refused
      · cases refused

/--
A text is refused for its port exactly when it is a scheme, a valid host and a
colon, and the text after the colon is no port that `portOf` accepts.
-/
theorem parse_port_iff {text : Str} :
    parse (some text) = .error .port ↔
      ∃ scheme host digits, text = schemeText scheme ++ host ++ colon :: digits ∧ ValidHost host ∧
        (host.head? = some 91 → host.getLast? = some 93) ∧ portOf scheme (some digits) ≠ .ok (some digits) := by
  constructor
  · intro refused
    cases schemeEq : schemeOf text with
    | none => simp [parse, schemeEq] at refused
    | some pair =>
      obtain ⟨scheme, rest⟩ := pair
      simp only [parse, schemeEq] at refused
      cases authorityEq : authority rest with
      | error refusal =>
        rw [authorityEq] at refused
        cases refused
        cases authority_error authorityEq
      | ok parts =>
        obtain ⟨host, portText⟩ := parts
        rw [authorityEq] at refused
        simp only at refused
        split at refused
        · rename_i valid
          cases portEq : portOf scheme portText with
          | ok kept => rw [portEq] at refused; cases refused
          | error refusal =>
            cases portText with
            | none => cases portEq
            | some digits =>
              refine ⟨scheme, host, digits, ?_, valid, authority_closed authorityEq, by simp [portEq]⟩
              rw [schemeOf_some schemeEq, authority_ok authorityEq]
              simp [portSuffix]
        · cases refused
  · rintro ⟨scheme, host, digits, textEq, valid, closed, refused⟩
    have parts : text = schemeText scheme ++ (host ++ portSuffix (some digits)) := by simp [textEq, portSuffix]
    rw [parts]
    simp only [parse, schemeOf_text, authority_parts _ valid closed]
    simp only [if_pos valid]
    cases portEq : portOf scheme (some digits) with
    | ok kept =>
      cases portOf_ok portEq
      exact absurd portEq refused
    | error refusal =>
      cases portOf_error portEq
      rfl

/--
A text with a scheme is refused for its host exactly when no valid host follows
the scheme: one that ends with a closing bracket when it starts with an opening
one, and after it nothing or a colon and any text.
-/
theorem parse_host_iff {text : Str} :
    parse (some text) = .error .host ↔
      (httpsPrefix <+: text ∨ httpPrefix <+: text) ∧
        ¬∃ scheme host port, text = schemeText scheme ++ host ++ portSuffix port ∧ ValidHost host ∧
          (host.head? = some 91 → host.getLast? = some 93) := by
  constructor
  · intro refused
    refine ⟨?_, ?_⟩
    · rcases Classical.em (httpsPrefix <+: text ∨ httpPrefix <+: text) with prefixed | neither
      · exact prefixed
      · rw [parse_scheme_iff.mpr (not_or.mp neither)] at refused
        cases refused
    · rintro ⟨scheme, host, port, textEq, valid, closed⟩
      rw [textEq, List.append_assoc] at refused
      simp only [parse, schemeOf_text, authority_parts _ valid closed] at refused
      simp only [if_pos valid] at refused
      cases portEq : portOf scheme port with
      | ok kept => rw [portEq] at refused; cases refused
      | error refusal =>
        rw [portEq] at refused
        cases refused
        cases portOf_error portEq
  · rintro ⟨prefixed, noSplit⟩
    cases schemeEq : schemeOf text with
    | none =>
      have := (parse_scheme_iff (text := text)).mp (by simp [parse, schemeEq])
      rcases prefixed with https | http
      · exact absurd https this.1
      · exact absurd http this.2
    | some pair =>
      obtain ⟨scheme, rest⟩ := pair
      simp only [parse, schemeEq]
      cases authorityEq : authority rest with
      | error refusal =>
        simp only
        cases authority_error authorityEq
        rfl
      | ok parts =>
        obtain ⟨host, portText⟩ := parts
        simp only
        by_cases valid : ValidHost host
        · exact absurd ⟨scheme, host, portText, by rw [schemeOf_some schemeEq, authority_ok authorityEq,
            List.append_assoc], valid, authority_closed authorityEq⟩ noSplit
        · simp [if_neg valid]

/-- A port text is refused exactly when it is no port as `portOf_some_ok_iff` states one. -/
theorem portOf_some_error_iff {scheme : Scheme} {digits : Str} :
    portOf scheme (some digits) = .error .port ↔ portOf scheme (some digits) ≠ .ok (some digits) := by
  cases portEq : portOf scheme (some digits) with
  | ok kept =>
    cases portOf_ok portEq
    simp
  | error refusal =>
    cases portOf_error portEq
    simp

end SpoonbillCore.BrowserOrigin
