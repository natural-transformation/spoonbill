import SpoonbillCore.BrowserOrigin.Invariants

/-!
# Browser origin: what each part reads back

The steps of `parse` read a valid host and a port text back from the text that
they make: a host in brackets ends with its closing bracket, a host without
brackets holds no colon, and an IPv6 address is read as eight groups. Each
step refuses with its own error. `Converse.lean` builds on these.
-/

namespace SpoonbillCore.BrowserOrigin

/-- In a text whose front does not hold the unit, `indexOf` finds it in the back, after the front. -/
theorem indexOf_append {unit : Nat} {back : Str} : ∀ {front : Str}, unit ∉ front →
    indexOf unit (front ++ back) = (indexOf unit back).map (· + front.length)
  | [], _ => by cases found : indexOf unit back <;> simp [found]
  | head :: tail, absent => by
    simp only [List.mem_cons, not_or] at absent
    simp only [List.cons_append, indexOf, if_neg (Ne.symm absent.1), indexOf_append absent.2, Option.map_map,
      List.length_cons]
    cases indexOf unit back <;> simp [Nat.add_assoc]

/-- A unit other than the separator is in one of the parts between separators. -/
theorem mem_splitOn {separator unit : Nat} (other : unit ≠ separator) :
    ∀ {text : Str}, unit ∈ text → ∃ label ∈ splitOn separator text, unit ∈ label
  | [], found => by cases found
  | head :: tail, found => by
    unfold splitOn
    split
    · rename_i isSeparator
      rcases List.mem_cons.mp found with same | later
      · exact absurd (same.trans isSeparator) other
      · obtain ⟨label, inside, has⟩ := mem_splitOn other later
        exact ⟨label, List.mem_cons_of_mem _ inside, has⟩
    · split
      · rename_i first rest parts
        rcases List.mem_cons.mp found with same | later
        · exact ⟨head :: first, by simp, by simp [same]⟩
        · obtain ⟨label, inside, has⟩ := mem_splitOn other later
          rw [parts] at inside
          rcases List.mem_cons.mp inside with same | elsewhere
          · subst same
            exact ⟨head :: label, by simp, List.mem_cons_of_mem _ has⟩
          · exact ⟨label, List.mem_cons_of_mem _ elsewhere, has⟩
      · rename_i parts
        rcases List.mem_cons.mp found with same | later
        · exact ⟨[head], by simp, by simp [same]⟩
        · obtain ⟨label, inside, _⟩ := mem_splitOn other later
          rw [parts] at inside
          cases inside

/-- A valid host that does not start with a bracket holds no colon. -/
theorem colon_not_mem {host : Str} (valid : ValidHost host) (plain : host.head? ≠ some 91) : 58 ∉ host := by
  intro found
  obtain ⟨label, inside, has⟩ := mem_splitOn (separator := dot) (by decide) found
  unfold ValidHost at valid
  rw [if_neg (by simpa [openBracket] using plain)] at valid
  split at valid
  · rcases (octet_iff label).mp (valid.2 label inside) with ⟨value, number, _⟩ | zero
    · have digit := (decimal_some_iff.mp number).2.2.2.1 58 has
      omega
    · subst zero
      simp at has
  · have unit := (valid.2 label inside).2.2.2.2 58 has
    simp [IsDigit, hyphen] at unit

/-- When `mapM` reads every item, it read each of them. -/
theorem mapM_some_mem {α β : Type} {f : α → Option β} : ∀ {items : List α} {results : List β},
    items.mapM f = some results → ∀ item ∈ items, ∃ value, f item = some value
  | [], _, _, _, found => by cases found
  | head :: tail, results, ok, item, found => by
    rw [List.mapM_cons] at ok
    cases first : f head with
    | none => rw [first] at ok; simp at ok
    | some value =>
      rw [first] at ok
      cases rest : tail.mapM f with
      | none => rw [rest] at ok; simp at ok
      | some others =>
        rcases List.mem_cons.mp found with same | later
        · exact ⟨value, same ▸ first⟩
        · exact mapM_some_mem rest item later

/-- Text that `hexGroups` reads holds only colons and lower-case hex digits. -/
theorem hexGroups_units {text : Str} {groups : List Nat} (ok : hexGroups text = some groups) :
    ∀ unit ∈ text, unit = 58 ∨ IsHexDigit unit := by
  intro unit found
  unfold hexGroups at ok
  split at ok
  · rename_i empty
    subst empty
    cases found
  · by_cases separator : unit = 58
    · exact .inl separator
    · obtain ⟨label, inside, has⟩ := mem_splitOn (separator := colon) separator found
      obtain ⟨value, one⟩ := mapM_some_mem ok label inside
      exact .inr ((hexGroup_some_iff.mp one).2.2.1 unit has)

/-- `indexOfPair` finds a `::`. -/
theorem indexOfPair_some {place : Nat} : ∀ {text : Str}, indexOfPair text = some place →
    text = text.take place ++ 58 :: 58 :: text.drop (place + 2)
  | [], found => by simp [indexOfPair] at found
  | [_], found => by simp [indexOfPair] at found
  | first :: second :: rest, found => by
    unfold indexOfPair at found
    split at found
    · rename_i pair
      cases found
      simp [pair.1, pair.2, colon]
    · cases later : indexOfPair (second :: rest) with
      | none => rw [later] at found; cases found
      | some inner =>
        rw [later] at found
        simp only [Option.map_some, Option.some.injEq] at found
        subst found
        have split := indexOfPair_some later
        rw [show inner + 1 + 2 = (inner + 2) + 1 by omega, List.take_succ_cons, List.drop_succ_cons, List.cons_append]
        exact congrArg (first :: ·) split

/-- An IPv6 address between brackets holds no closing bracket. -/
theorem closeBracket_not_mem {text : Str} (ipv6 : IsIpv6 text) : 93 ∉ text := by
  obtain ⟨groups, found, _⟩ := (ipv6_iff text).mp ipv6
  have hexOrColon : ∀ {part : Str} {read : List Nat}, hexGroups part = some read → 93 ∉ part := by
    intro part read ok inside
    rcases hexGroups_units ok 93 inside with same | hex
    · cases same
    · simp [IsHexDigit, IsDigit] at hex
  intro inside
  unfold ipv6Groups at found
  split at found
  · split at found
    · rename_i read ok
      exact hexOrColon ok inside
    · cases found
  · rename_i place pair
    split at found
    · rename_i head tail headOk tailOk
      rw [indexOfPair_some pair] at inside
      simp only [List.mem_append, List.mem_cons] at inside
      rcases inside with early | same | same | late
      · exact hexOrColon headOk early
      · cases same
      · cases same
      · exact hexOrColon tailOk late
    · cases found

/-- `ipv6Groups` reads eight groups or none. -/
theorem ipv6Groups_length {text : Str} {groups : List Nat} (ok : ipv6Groups text = some groups) :
    groups.length = 8 := by
  unfold ipv6Groups at ok
  split at ok
  · split at ok
    · split at ok
      · rename_i eight
        cases ok
        exact eight
      · cases ok
    · cases ok
  · split at ok
    · split at ok
      · rename_i fits
        cases ok
        simp only [List.length_append, List.length_replicate]
        omega
      · cases ok
    · cases ok

/-- A host that `authority` reads from an opening bracket ends with its closing bracket. -/
theorem authority_closed {rest host : Str} {port : Option Str} (ok : authority rest = .ok (host, port)) :
    host.head? = some 91 → host.getLast? = some 93 := by
  intro opens
  unfold authority at ok
  split at ok
  · split at ok
    · cases ok
    · rename_i close found
      have whole := (indexOf_some found).1
      have short : close < rest.length := by
        have lengths := congrArg List.length whole
        simp only [List.length_append, List.length_cons, List.length_take, List.length_drop] at lengths
        omega
      split at ok
      · rename_i after
        cases ok
        rw [whole, after]
        simp [closeBracket]
      · rename_i unit digits after
        split at ok
        · cases ok
          rw [whole, List.take_append, List.take_take, List.length_take, Nat.min_eq_left (Nat.le_of_lt short),
            Nat.min_eq_right (Nat.le_succ close), show close + 1 - close = 1 by omega]
          simp [closeBracket]
        · cases ok
  · rename_i plain
    split at ok
    · cases ok
      exact absurd opens (by simpa [openBracket] using plain)
    · cases ok
      rw [List.head?_take] at opens
      split at opens
      · cases opens
      · exact absurd opens (by simpa [openBracket] using plain)

/-- `authority` reads back a valid host, and the port text after it. -/
theorem authority_parts {host : Str} (port : Option Str) (valid : ValidHost host)
    (closed : host.head? = some 91 → host.getLast? = some 93) :
    authority (host ++ portSuffix port) = .ok (host, port) := by
  by_cases bracket : host.head? = some 91
  · obtain ⟨front, frontEq⟩ := List.getLast?_eq_some_iff.mp (closed bracket)
    cases front with
    | nil => simp [frontEq] at bracket
    | cons first middle =>
      have opening : first = 91 := by simpa [frontEq] using bracket
      subst opening
      subst frontEq
      have ipv6 : IsIpv6 middle := by
        have inside := valid
        unfold ValidHost at inside
        rw [if_pos (by simp [openBracket])] at inside
        simpa using inside
      have absent : (93 : Nat) ∉ 91 :: middle := by simp [closeBracket_not_mem ipv6]
      have parts : 91 :: middle ++ [93] ++ portSuffix port = (91 :: middle) ++ 93 :: portSuffix port := by simp
      unfold authority
      rw [if_pos (by simp [openBracket]), parts, show closeBracket = 93 from rfl, indexOf_append absent]
      cases port with
      | none => simp [indexOf, portSuffix]
      | some digits =>
        have dropped : middle.drop (middle.length + 1) = [] := List.drop_eq_nil_of_le (by omega)
        have taken : middle.take (middle.length + 1) = middle := List.take_of_length_le (by omega)
        simp [indexOf, portSuffix, colon, List.take_append, List.drop_append, dropped, taken]
  · have nonempty : host ≠ [] := by
      rintro rfl
      exact absurd valid (by decide)
    have noColon : (58 : Nat) ∉ host := colon_not_mem valid bracket
    obtain ⟨first, rest, rfl⟩ := List.exists_cons_of_ne_nil nonempty
    unfold authority
    rw [if_neg (by simpa [openBracket] using bracket), show colon = 58 from rfl, indexOf_append noColon]
    cases port with
    | none => simp [indexOf, portSuffix]
    | some digits =>
      have dropped : rest.drop (rest.length + 1) = [] := List.drop_eq_nil_of_le (by omega)
      simp [indexOf, portSuffix, colon, List.drop_append, dropped]

/-- A text that starts with a scheme's text is read as that scheme. -/
theorem schemeOf_text (scheme : Scheme) (rest : Str) : schemeOf (schemeText scheme ++ rest) = some (scheme, rest) := by
  cases scheme <;> simp [schemeOf, schemeText, httpsPrefix, httpPrefix, List.isPrefixOf]

/-- `authority` refuses only a host. -/
theorem authority_error {rest : Str} {refusal : OriginError} (refused : authority rest = .error refusal) :
    refusal = .host := by
  unfold authority at refused
  split at refused
  · split at refused
    · cases refused; rfl
    · split at refused
      · cases refused
      · split at refused
        · cases refused
        · cases refused; rfl
  · split at refused <;> cases refused

/-- `portOf` refuses only a port. -/
theorem portOf_error {scheme : Scheme} {text : Option Str} {refusal : OriginError}
    (refused : portOf scheme text = .error refusal) : refusal = .port := by
  unfold portOf at refused
  split at refused
  · cases refused
  · split at refused
    · split at refused
      · cases refused
      · cases refused; rfl
    · cases refused; rfl

end SpoonbillCore.BrowserOrigin
