import SpoonbillCore.BrowserOrigin

/-!
# Browser origin: what an accepted text is

An accepted text is exactly its scheme, its host and its port, and each part
is in the form that the rule states, in numbers and characters. The model has
no model of the URL Standard: that a browser sends these texts as written is
tested against an engine (`misc/core-formal-probes/origin-soundness.mjs`).
-/

namespace SpoonbillCore.BrowserOrigin

/-! ## The text of an accepted origin -/

theorem schemeOf_some {text rest : Str} {scheme : Scheme} (ok : schemeOf text = some (scheme, rest)) :
    text = schemeText scheme ++ rest := by
  unfold schemeOf at ok
  split at ok
  · rename_i prefixed
    cases ok
    obtain ⟨tail, rfl⟩ := List.isPrefixOf_iff_prefix.mp prefixed
    simp [schemeText, httpsPrefix]
  · split at ok
    · rename_i _ prefixed
      cases ok
      obtain ⟨tail, rfl⟩ := List.isPrefixOf_iff_prefix.mp prefixed
      simp [schemeText, httpPrefix]
    · cases ok

theorem indexOf_some {unit place : Nat} : ∀ {text : Str}, indexOf unit text = some place →
    text = text.take place ++ unit :: text.drop (place + 1) ∧ unit ∉ text.take place
  | [], found => by cases found
  | head :: tail, found => by
    unfold indexOf at found
    split at found
    · rename_i same
      cases found
      simp [same]
    · rename_i other
      cases rest : indexOf unit tail with
      | none => rw [rest] at found; cases found
      | some later =>
        rw [rest] at found
        simp only [Option.map_some, Option.some.injEq] at found
        subst found
        obtain ⟨split, absent⟩ := indexOf_some rest
        refine ⟨?_, ?_⟩
        · simp only [List.take_succ_cons, List.drop_succ_cons, List.cons_append]
          exact congrArg (head :: ·) split
        · simp only [List.take_succ_cons, List.mem_cons, not_or]
          exact ⟨fun same => other same.symm, absent⟩

/-- The host and the port are the text after the scheme, with the colon between them. -/
theorem authority_ok {rest host : Str} {port : Option Str} (ok : authority rest = .ok (host, port)) :
    rest = host ++ portSuffix port := by
  unfold authority at ok
  split at ok
  · split at ok
    · cases ok
    · rename_i close _
      split at ok
      · cases ok
        simp [portSuffix]
      · rename_i unit digits after
        split at ok
        · rename_i isColon
          cases ok
          have whole := List.take_append_drop (close + 1) rest
          rw [after, isColon] at whole
          simpa [portSuffix] using whole.symm
        · cases ok
  · split at ok
    · cases ok
      simp [portSuffix]
    · rename_i place found
      cases ok
      exact (indexOf_some found).1

/-- The port that `portOf` keeps is the text it was given. -/
theorem portOf_ok {scheme : Scheme} {text result : Option Str} (ok : portOf scheme text = .ok result) :
    result = text := by
  unfold portOf at ok
  split at ok
  · cases ok; rfl
  · split at ok
    · split at ok
      · cases ok; rfl
      · cases ok
    · cases ok

/--
An accepted text is exactly its scheme, its host and its port, nothing else.
Its host is valid and its port is one that `portOf` accepts.
-/
theorem parse_ok {text : Str} {origin : Origin} (ok : parse (some text) = .ok origin) :
    text = origin.text ∧ ValidHost origin.host ∧ portOf origin.scheme origin.port = .ok origin.port := by
  unfold parse at ok
  simp only at ok
  cases schemeEq : schemeOf text with
  | none => rw [schemeEq] at ok; cases ok
  | some pair =>
    obtain ⟨scheme, rest⟩ := pair
    rw [schemeEq] at ok
    simp only at ok
    cases authorityEq : authority rest with
    | error refusal => rw [authorityEq] at ok; cases ok
    | ok parts =>
      obtain ⟨host, portText⟩ := parts
      rw [authorityEq] at ok
      simp only at ok
      by_cases valid : ValidHost host
      · rw [if_pos valid] at ok
        cases portEq : portOf scheme portText with
        | error refusal => rw [portEq] at ok; cases ok
        | ok port =>
          rw [portEq] at ok
          simp only [Except.map, Except.ok.injEq] at ok
          subst ok
          have same := portOf_ok portEq
          subst same
          refine ⟨?_, valid, portEq⟩
          rw [schemeOf_some schemeEq, authority_ok authorityEq]
          simp [Origin.text, List.append_assoc]
      · rw [if_neg valid] at ok; cases ok

/-! ## The scheme and the port, in numbers -/

theorem httpsPrefix_eq : httpsPrefix = [104, 116, 116, 112, 115, 58, 47, 47] := rfl

theorem httpPrefix_eq : httpPrefix = [104, 116, 116, 112, 58, 47, 47] := rfl

theorem defaultPort_eq (scheme : Scheme) :
    defaultPort scheme = match scheme with | .https => 443 | .http => 80 := by
  cases scheme <;> rfl

theorem decimal_some_iff {text : Str} {value : Nat} :
    decimal text = some value ↔
      text ≠ [] ∧ text.length ≤ 5 ∧ text.head? ≠ some 48 ∧ (∀ unit ∈ text, 48 ≤ unit ∧ unit ≤ 57) ∧
        value = digitsValue text := by
  unfold decimal IsDigit
  split
  · rename_i holds
    constructor
    · intro h; cases h; exact ⟨holds.1, holds.2.1, holds.2.2.1, holds.2.2.2, rfl⟩
    · rintro ⟨_, _, _, _, rfl⟩; rfl
  · rename_i fails
    constructor
    · intro h; cases h
    · rintro ⟨empty, long, zero, digits, _⟩; exact absurd ⟨empty, long, zero, digits⟩ fails

/--
A port is 1 to 5 digits, the first not zero, of a value up to 65535 that is not
the scheme's default.
-/
theorem portOf_some_ok_iff {scheme : Scheme} {digits : Str} :
    portOf scheme (some digits) = .ok (some digits) ↔
      digits ≠ [] ∧ digits.length ≤ 5 ∧ digits.head? ≠ some 48 ∧ (∀ unit ∈ digits, 48 ≤ unit ∧ unit ≤ 57) ∧
        digitsValue digits ≤ 65535 ∧ digitsValue digits ≠ defaultPort scheme := by
  unfold portOf
  cases found : decimal digits with
  | none =>
    simp only [found]
    constructor
    · intro h; cases h
    · rintro ⟨empty, long, zero, numbers, _⟩
      have := decimal_some_iff.mpr ⟨empty, long, zero, numbers, rfl⟩
      rw [found] at this; cases this
  | some value =>
    obtain ⟨empty, long, zero, numbers, rfl⟩ := decimal_some_iff.mp found
    simp only [found]
    by_cases inside : digitsValue digits ≤ 65535 ∧ digitsValue digits ≠ defaultPort scheme
    · rw [if_pos inside]
      exact ⟨fun _ => ⟨empty, long, zero, numbers, inside.1, inside.2⟩, fun _ => rfl⟩
    · rw [if_neg inside]
      constructor
      · intro h; cases h
      · rintro ⟨_, _, _, _, small, other⟩; exact absurd ⟨small, other⟩ inside

theorem digitsValue_examples :
    digitsValue [49] = 1 ∧ digitsValue [56, 48] = 80 ∧ digitsValue [52, 52, 51] = 443 ∧
      digitsValue [54, 53, 53, 51, 53] = 65535 ∧ digitsValue [54, 53, 53, 51, 54] = 65536 := by decide

/-! ## The host, in numbers -/

theorem validHost_iff (host : Str) :
    ValidHost host ↔
      (host.head? = some 91 ∧ IsIpv6 ((host.drop 1).dropLast)) ∨
        (host.head? ≠ some 91 ∧ EndsInNumber host ∧ IsIpv4 host) ∨
        (host.head? ≠ some 91 ∧ ¬EndsInNumber host ∧ IsDomain host) := by
  unfold ValidHost openBracket
  split
  · rename_i bracket
    exact ⟨fun ipv6 => .inl ⟨bracket, ipv6⟩, fun
      | .inl ⟨_, ipv6⟩ => ipv6
      | .inr (.inl ⟨other, _⟩) => absurd bracket other
      | .inr (.inr ⟨other, _⟩) => absurd bracket other⟩
  · rename_i plain
    split
    · rename_i number
      exact ⟨fun ipv4 => .inr (.inl ⟨plain, number, ipv4⟩), fun
        | .inl ⟨bracket, _⟩ => absurd bracket plain
        | .inr (.inl ⟨_, _, ipv4⟩) => ipv4
        | .inr (.inr ⟨_, notNumber, _⟩) => absurd number notNumber⟩
    · rename_i notNumber
      exact ⟨fun domain => .inr (.inr ⟨plain, notNumber, domain⟩), fun
        | .inl ⟨bracket, _⟩ => absurd bracket plain
        | .inr (.inl ⟨_, number, _⟩) => absurd number notNumber
        | .inr (.inr ⟨_, _, domain⟩) => domain⟩

/-- A label is 1 to 63 lower-case letters, digits and hyphens, not starting or ending with a hyphen. -/
theorem label_iff (label : Str) :
    IsLabel label ↔
      label ≠ [] ∧ label.length ≤ 63 ∧ label.head? ≠ some 45 ∧ label.getLast? ≠ some 45 ∧
        ∀ unit ∈ label, (97 ≤ unit ∧ unit ≤ 122) ∨ (48 ≤ unit ∧ unit ≤ 57) ∨ unit = 45 :=
  Iff.rfl

/-- A domain name has at most 253 characters, and every part between full stops is a label. -/
theorem domain_iff (host : Str) :
    IsDomain host ↔ host.length ≤ 253 ∧ ∀ label ∈ splitOn 46 host, IsLabel label :=
  Iff.rfl

/-- A host ends in a number when its last label is digits, or `0x` and lower-case hex digits. -/
theorem endsInNumber_iff (host : Str) :
    EndsInNumber host ↔
      ∃ last, (splitOn 46 host).getLast? = some last ∧
        ((last ≠ [] ∧ ∀ unit ∈ last, 48 ≤ unit ∧ unit ≤ 57) ∨
          (last.take 2 = [48, 120] ∧
            ∀ unit ∈ last.drop 2, (48 ≤ unit ∧ unit ≤ 57) ∨ (97 ≤ unit ∧ unit ≤ 102))) := by
  unfold EndsInNumber IsHexDigit IsDigit dot
  split
  · rename_i last found
    exact ⟨fun holds => ⟨last, found, holds⟩, fun ⟨other, same, holds⟩ => by
      rw [found] at same; cases same; exact holds⟩
  · rename_i none
    exact ⟨fun f => f.elim, fun ⟨_, same, _⟩ => absurd same (by rw [none]; simp)⟩

/-- An octet is `0`, or a number from 1 to 255 of up to five digits without a leading zero. -/
theorem octet_iff (label : Str) :
    IsOctet label ↔ (∃ value, decimal label = some value ∧ value ≤ 255) ∨ label = [48] := by
  unfold IsOctet
  cases decimal label with
  | none => simp
  | some value => simp

/-- An IPv4 address is four octets between full stops. -/
theorem ipv4_iff (host : Str) :
    IsIpv4 host ↔ (splitOn 46 host).length = 4 ∧ ∀ label ∈ splitOn 46 host, IsOctet label :=
  Iff.rfl

/-- A group of an IPv6 address is 1 to 4 lower-case hex digits. -/
theorem hexGroup_some_iff {group : Str} {value : Nat} :
    hexGroup group = some value ↔
      group ≠ [] ∧ group.length ≤ 4 ∧ (∀ unit ∈ group, (48 ≤ unit ∧ unit ≤ 57) ∨ (97 ≤ unit ∧ unit ≤ 102)) ∧
        value = hexValue group := by
  unfold hexGroup IsHexDigit IsDigit
  split
  · rename_i holds
    constructor
    · intro h; cases h; exact ⟨holds.1, holds.2.1, holds.2.2, rfl⟩
    · rintro ⟨_, _, _, rfl⟩; rfl
  · rename_i fails
    constructor
    · intro h; cases h
    · rintro ⟨empty, long, digits, _⟩; exact absurd ⟨empty, long, digits⟩ fails

/-- The text between the brackets must match the canonical spelling of the eight groups it represents. -/
theorem ipv6_iff (text : Str) :
    IsIpv6 text ↔ ∃ groups, ipv6Groups text = some groups ∧ canonical groups = text := by
  unfold IsIpv6
  split
  · rename_i groups found
    exact ⟨fun same => ⟨groups, found, same⟩, fun ⟨other, same, holds⟩ => by
      rw [found] at same; cases same; exact holds⟩
  · rename_i none
    exact ⟨fun f => f.elim, fun ⟨_, same, _⟩ => absurd same (by rw [none]; simp)⟩

/-! ## What the computing parts do, on examples -/

theorem splitOn_examples :
    splitOn 46 [] = [[]] ∧ splitOn 46 [97, 46, 98, 46] = [[97], [98], []] ∧ splitOn 46 [46] = [[], []] ∧
      splitOn 58 [49, 58, 50] = [[49], [50]] := by decide

/-- `authority` takes an IPv6 host to its closing bracket, and any other host to its first colon. -/
theorem authority_examples :
    authority [91, 58, 58, 49, 93, 58, 56, 48] = .ok ([91, 58, 58, 49, 93], some [56, 48]) ∧
      authority [91, 58, 58, 49, 93] = .ok ([91, 58, 58, 49, 93], none) ∧
      authority [91, 58, 58, 49] = .error .host ∧ authority [91, 58, 58, 49, 93, 120] = .error .host ∧
      authority [97, 58, 56, 48] = .ok ([97], some [56, 48]) ∧ authority [97, 58, 49, 58, 50] = .ok ([97], some [49, 58, 50]) ∧
      authority [97] = .ok ([97], none) :=
  ⟨rfl, rfl, rfl, rfl, rfl, rfl, rfl⟩

theorem indexOf_examples :
    indexOf 58 [97, 58, 98, 58] = some 1 ∧ indexOf 58 [97] = none ∧ indexOf 93 [91, 93, 93] = some 1 := by decide

theorem hexValue_examples :
    hexValue [48] = 0 ∧ hexValue [97] = 10 ∧ hexValue [102, 102, 102, 102] = 65535 ∧ hexValue [49, 48] = 16 ∧
      hexValue [57] = 9 := by decide

/-- `::` in the middle, at the start, alone, for one group; eight groups; and texts that read as more or fewer. -/
theorem ipv6Groups_examples :
    ipv6Groups [49, 58, 58, 50] = some [1, 0, 0, 0, 0, 0, 0, 2] ∧
      ipv6Groups [58, 58, 49] = some [0, 0, 0, 0, 0, 0, 0, 1] ∧ ipv6Groups [58, 58] = some [0, 0, 0, 0, 0, 0, 0, 0] ∧
      ipv6Groups [49, 58, 50, 58, 51, 58, 52, 58, 53, 58, 54, 58, 55, 58, 56] = some [1, 2, 3, 4, 5, 6, 7, 8] ∧
      ipv6Groups [49, 58, 50, 58, 51, 58, 52, 58, 53, 58, 54, 58, 55] = none ∧
      ipv6Groups [49, 58, 50, 58, 51, 58, 52, 58, 53, 58, 54, 58, 55, 58, 58, 56] = none ∧
      ipv6Groups [49, 58, 58, 50, 58, 58, 51] = none ∧
      ipv6Groups [49, 58, 50, 58, 51, 58, 52, 58, 53, 58, 54, 58, 58, 55] = some [1, 2, 3, 4, 5, 6, 0, 7] := by decide

/--
The writer leaves isolated zeros as `0` and compresses the longest run of
two or more zero groups, choosing the first run in a tie.
-/
theorem canonical_examples :
    canonical [0, 0, 0, 0, 0, 0, 0, 0] = [58, 58] ∧ canonical [0, 0, 0, 0, 0, 0, 0, 1] = [58, 58, 49] ∧
      canonical [1, 0, 0, 0, 0, 0, 0, 0] = [49, 58, 58] ∧
      canonical [1, 0, 2, 0, 3, 0, 4, 0] = [49, 58, 48, 58, 50, 58, 48, 58, 51, 58, 48, 58, 52, 58, 48] ∧
      canonical [1, 0, 0, 2, 0, 0, 0, 3] = [49, 58, 48, 58, 48, 58, 50, 58, 58, 51] ∧
      canonical [1, 0, 0, 2, 0, 0, 3, 4] = [49, 58, 58, 50, 58, 48, 58, 48, 58, 51, 58, 52] ∧
      canonical [65535, 10, 1, 1, 1, 1, 1, 1] =
        [102, 102, 102, 102, 58, 97, 58, 49, 58, 49, 58, 49, 58, 49, 58, 49, 58, 49] := by decide

/-! ## Loopback hosts, and what a configuration allows -/

theorem loopbackHosts_eq :
    loopbackHosts = [[108, 111, 99, 97, 108, 104, 111, 115, 116], [49, 50, 55, 46, 48, 46, 48, 46, 49],
      [91, 58, 58, 49, 93]] := rfl

/-- With secure cookies every HTTPS origin; without them only a loopback host, with either scheme. -/
theorem allowedWith_iff (origin : Origin) (secureCookies : Bool) :
    origin.AllowedWith secureCookies ↔
      (secureCookies = true ∧ origin.scheme = .https) ∨ (secureCookies = false ∧ origin.host ∈ loopbackHosts) := by
  unfold Origin.AllowedWith Origin.IsLoopback
  cases secureCookies <;> simp

/-- The constructor builds exactly what `parse` accepts. -/
theorem construct_some_iff {text : Option Str} {origin : Origin} :
    construct text = some origin ↔ parse text = .ok origin := by
  unfold construct
  split
  · rename_i found same
    rw [same]
    exact ⟨fun h => (by cases h; rfl), fun h => (by cases h; rfl)⟩
  · rename_i refusal same
    rw [same]
    exact ⟨fun h => (by cases h), fun h => (by cases h)⟩

/-- An origin equals exactly the origins with its text: never its text alone or a missing reference. -/
theorem equalsAny_iff {origin : Origin} {argument : Argument} :
    origin.equalsAny argument = true ↔ ∃ other, argument = .origin other ∧ other.text = origin.text := by
  cases argument with
  | origin other =>
    simp only [Origin.equalsAny, beq_iff_eq]
    constructor
    · intro same
      exact ⟨other, rfl, same.symm⟩
    · rintro ⟨found, same, text⟩
      cases same
      exact text.symm
  | other => simp [Origin.equalsAny]

end SpoonbillCore.BrowserOrigin
