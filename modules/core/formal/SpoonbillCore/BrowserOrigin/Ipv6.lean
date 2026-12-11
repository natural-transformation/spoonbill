import SpoonbillCore.BrowserOrigin.Reading

/-!
# The text of an IPv6 address

The writer's groups are nonempty lower-case hexadecimal, separated by single
colons, with at most one double colon between two such sequences.
-/

namespace SpoonbillCore.BrowserOrigin

private theorem digitChar_hex {value : Nat} (small : value < 16) :
    IsHexDigit (Nat.digitChar value).toNat := by
  have all : ∀ digit : Fin 16, IsHexDigit (Nat.digitChar digit.val).toNat := by decide
  exact all ⟨value, small⟩

private theorem digitsCore_hex (fuel value : Nat) (acc : List Char)
    (valid : ∀ ch ∈ acc, IsHexDigit ch.toNat) :
    ∀ ch ∈ Nat.toDigitsCore 16 fuel value acc, IsHexDigit ch.toNat := by
  induction fuel generalizing value acc with
  | zero => exact valid
  | succ fuel ih =>
    have next : ∀ ch ∈ Nat.digitChar (value % 16) :: acc, IsHexDigit ch.toNat := by
      intro ch member
      rcases List.mem_cons.mp member with rfl | member
      · exact digitChar_hex (Nat.mod_lt _ (by decide))
      · exact valid ch member
    simp only [Nat.toDigitsCore]
    split
    · exact next
    · exact ih _ _ next

private theorem digitsCore_length_ge (fuel value : Nat) (acc : List Char) :
    acc.length ≤ (Nat.toDigitsCore 16 fuel value acc).length := by
  induction fuel generalizing value acc with
  | zero => exact Nat.le_refl _
  | succ fuel ih =>
    simp only [Nat.toDigitsCore]
    split
    · simp
    · exact Nat.le_trans (by simp) (ih _ _)

private theorem digitsCore_length_le (places fuel value : Nat) (acc : List Char)
    (small : value < 16 ^ (places + 1)) :
    (Nat.toDigitsCore 16 fuel value acc).length ≤ acc.length + places + 1 := by
  induction places generalizing fuel value acc with
  | zero =>
    cases fuel with
    | zero => simp [Nat.toDigitsCore]
    | succ fuel =>
      have ends : value / 16 = 0 := Nat.div_eq_of_lt (by simpa using small)
      simp [Nat.toDigitsCore, ends]
  | succ places ih =>
    cases fuel with
    | zero => simp [Nat.toDigitsCore]; omega
    | succ fuel =>
      simp only [Nat.toDigitsCore]
      split
      · simp
      · have smaller : value / 16 < 16 ^ (places + 1) := by
          apply (Nat.div_lt_iff_lt_mul (by decide)).mpr
          simpa [Nat.pow_succ, Nat.mul_comm] using small
        have bounded := ih fuel (value / 16) (Nat.digitChar (value % 16) :: acc) smaller
        simpa [List.length_cons, Nat.add_assoc, Nat.add_comm, Nat.add_left_comm] using bounded

/-- A 16-bit group is written as 1 to 4 lower-case hex digits. -/
theorem hexText_form {value : Nat} (small : value < 65536) :
    (hexText value).length ≥ 1 ∧ (hexText value).length ≤ 4 ∧
      ∀ unit ∈ hexText value, (48 ≤ unit ∧ unit ≤ 57) ∨ (97 ≤ unit ∧ unit ≤ 102) := by
  have bounded := digitsCore_length_le 3 (value + 1) value [] small
  have nonempty : 1 ≤ (Nat.toDigitsCore 16 (value + 1) value []).length := by
    simp only [Nat.toDigitsCore]
    split
    · simp
    · exact digitsCore_length_ge _ _ [_]
  refine ⟨?_, ?_, ?_⟩
  · simpa [hexText, Nat.toDigits] using nonempty
  · simpa [hexText, Nat.toDigits] using bounded
  · intro unit member
    obtain ⟨ch, inside, rfl⟩ := List.mem_map.mp member
    exact digitsCore_hex _ _ [] (by simp) ch inside

private theorem digitChar_ne_zero {value : Nat} (positive : 0 < value) (small : value < 16) :
    Nat.digitChar value ≠ '0' := by
  have all : ∀ digit : Fin 16, 0 < digit.val → Nat.digitChar digit.val ≠ '0' := by decide
  exact all ⟨value, small⟩ positive

private theorem digitsCore_head_ne_zero (fuel value : Nat) (acc : List Char)
    (positive : 0 < value) (enough : value < fuel) :
    (Nat.toDigitsCore 16 fuel value acc).head? ≠ some '0' := by
  induction fuel generalizing value acc with
  | zero => omega
  | succ fuel ih =>
    simp only [Nat.toDigitsCore]
    split
    · rename_i last
      have small : value < 16 := by have := Nat.div_eq_zero_iff.mp last; omega
      simpa [Nat.mod_eq_of_lt small] using digitChar_ne_zero positive small
    · rename_i more
      have smaller : value / 16 < value := Nat.div_lt_self positive (by decide)
      exact ih _ _ (by omega) (by omega)

/-- Zero is `0`; every other group is written without a leading zero. -/
theorem hexText_no_leading_zero (value : Nat) :
    (value = 0 ∧ hexText value = [48]) ∨ (value ≠ 0 ∧ (hexText value).head? ≠ some 48) := by
  by_cases zero : value = 0
  · exact .inl ⟨zero, zero ▸ rfl⟩
  · refine .inr ⟨zero, ?_⟩
    have head := digitsCore_head_ne_zero (value + 1) value [] (by omega) (by omega)
    intro starts
    simp only [hexText, Nat.toDigits, List.head?_map] at starts
    cases first : (Nat.toDigitsCore 16 (value + 1) value []).head? with
    | none => simp [first] at starts
    | some ch =>
      simp only [first, Option.map_some, Option.some.injEq] at starts
      have same : ch = '0' := by simpa using congrArg Char.ofNat starts
      exact head (same ▸ first)

/-- Reading a nonempty group sequence runs `hexGroup` on every colon-separated group, in order. -/
theorem hexGroups_some_iff {text : Str} {groups : List Nat} :
    hexGroups text = some groups ↔
      (text = [] ∧ groups = []) ∨ (text ≠ [] ∧ (splitOn 58 text).mapM hexGroup = some groups) := by
  by_cases empty : text = []
  · subst empty; simp [hexGroups, eq_comm]
  · simp [hexGroups, empty, colon]

/-- IPv6 reads either eight explicit groups, or two sequences with zero groups inserted at `::`. -/
theorem ipv6Groups_some_iff {text : Str} {groups : List Nat} :
    ipv6Groups text = some groups ↔
      (indexOfPair text = none ∧ hexGroups text = some groups ∧ groups.length = 8) ∨
      ∃ place head tail, indexOfPair text = some place ∧
        hexGroups (text.take place) = some head ∧ hexGroups (text.drop (place + 2)) = some tail ∧
        head.length + tail.length ≤ 7 ∧ groups = head ++ List.replicate (8 - head.length - tail.length) 0 ++ tail := by
  cases pair : indexOfPair text with
  | none =>
    cases read : hexGroups text with
    | none => simp [ipv6Groups, pair, read]
    | some found =>
      by_cases eight : found.length = 8
      · simp [ipv6Groups, pair, read, eight, eq_comm]
        intro same
        simpa [same] using eight
      · simp [ipv6Groups, pair, read, eight]
        intro same
        subst same
        exact eight
  | some place =>
    cases early : hexGroups (text.take place) with
    | none => simp [ipv6Groups, pair, early]
    | some head =>
      cases late : hexGroups (text.drop (place + 2)) with
      | none => simp [ipv6Groups, pair, early, late]
      | some tail =>
        by_cases fits : head.length + tail.length ≤ 7
        · simp [ipv6Groups, pair, early, late, fits, eq_comm]
        · simp [ipv6Groups, pair, early, late, fits]

private theorem hexDigitValue_lt {unit : Nat} (valid : IsHexDigit unit) : hexDigitValue unit < 16 := by
  unfold hexDigitValue
  simp only [IsHexDigit, IsDigit] at valid
  split <;> omega

private theorem hexFold_lt (group : Str) (acc : Nat) (valid : ∀ unit ∈ group, IsHexDigit unit) :
    group.foldl (fun value unit => value * 16 + hexDigitValue unit) acc < (acc + 1) * 16 ^ group.length := by
  induction group generalizing acc with
  | nil => simp
  | cons unit rest ih =>
    have digit := hexDigitValue_lt (valid unit (by simp))
    have later := ih (acc * 16 + hexDigitValue unit) (fun u member => valid u (by simp [member]))
    simp only [List.foldl_cons, List.length_cons]
    apply Nat.lt_of_lt_of_le later
    calc
      (acc * 16 + hexDigitValue unit + 1) * 16 ^ rest.length ≤
          ((acc + 1) * 16) * 16 ^ rest.length := Nat.mul_le_mul_right _ (by omega)
      _ = (acc + 1) * 16 ^ (rest.length + 1) := by simp [Nat.pow_succ, Nat.mul_assoc, Nat.mul_comm]

/-- Reading a group of 1 to 4 hex digits produces a 16-bit value. -/
theorem hexGroup_lt {group : Str} {value : Nat} (ok : hexGroup group = some value) : value < 65536 := by
  obtain ⟨_, length, digits, rfl⟩ := hexGroup_some_iff.mp ok
  have bound : hexValue group < 16 ^ group.length := by simpa [hexValue] using hexFold_lt group 0 digits
  exact Nat.lt_of_lt_of_le bound (by simpa using Nat.pow_le_pow_right (by decide : 0 < 16) length)

private theorem mapM_values {α β : Type} {f : α → Option β} {predicate : β → Prop}
    (valid : ∀ item value, f item = some value → predicate value) :
    ∀ {items : List α} {values : List β}, items.mapM f = some values → ∀ value ∈ values, predicate value
  | [], values, ok => by simp at ok; subst ok; simp
  | item :: items, values, ok => by
    rw [List.mapM_cons] at ok
    cases first : f item with
    | none => simp [first] at ok
    | some value =>
      cases later : items.mapM f with
      | none => simp [first, later] at ok
      | some rest =>
        simp only [first, later, bind, Option.bind, pure, Option.some.injEq] at ok
        subst ok
        intro v member
        rcases List.mem_cons.mp member with rfl | member
        · exact valid _ _ first
        · exact mapM_values valid later v member

private theorem hexGroups_lt {text : Str} {groups : List Nat} (ok : hexGroups text = some groups) :
    ∀ value ∈ groups, value < 65536 := by
  unfold hexGroups at ok
  split at ok
  · cases ok; simp
  · exact mapM_values (fun _ _ => hexGroup_lt) ok

/-- Every expanded IPv6 group, including those omitted by `::`, is 16-bit. -/
theorem ipv6Groups_lt {text : Str} {groups : List Nat} (ok : ipv6Groups text = some groups) :
    ∀ value ∈ groups, value < 65536 := by
  unfold ipv6Groups at ok
  split at ok
  · split at ok
    · rename_i read found
      split at ok
      · cases ok; exact hexGroups_lt found
      · cases ok
    · cases ok
  · split at ok
    · rename_i head tail headOk tailOk
      split at ok
      · cases ok
        intro value member
        simp only [List.mem_append] at member
        rcases member with (early | zero) | late
        · exact hexGroups_lt headOk value early
        · have : value = 0 := (List.mem_replicate.mp zero).2
          omega
        · exact hexGroups_lt tailOk value late
      · cases ok
    · cases ok

/--
The writer uses only nonempty groups of 1 to 4 lower-case hex digits, with
single colons between them and at most one explicit `::` between two lists.
Neither list can hide another double colon inside a group or separator.
-/
theorem canonical_form {groups : List Nat} (small : ∀ value ∈ groups, value < 65536) :
    ∃ left right : List Str,
      (∀ group ∈ left ++ right, 1 ≤ group.length ∧ group.length ≤ 4 ∧
        ∀ unit ∈ group, (48 ≤ unit ∧ unit ≤ 57) ∨ (97 ≤ unit ∧ unit ≤ 102)) ∧
      (canonical groups = [58].intercalate (left ++ right) ∨
        canonical groups = [58].intercalate left ++ [58, 58] ++ [58].intercalate right) := by
  have parts : ∀ {values : List Nat}, (∀ value ∈ values, value < 65536) →
      ∀ group ∈ values.map hexText, 1 ≤ group.length ∧ group.length ≤ 4 ∧
        ∀ unit ∈ group, (48 ≤ unit ∧ unit ≤ 57) ∨ (97 ≤ unit ∧ unit ≤ 102) := by
    intro values bounded group member
    obtain ⟨value, inside, rfl⟩ := List.mem_map.mp member
    exact hexText_form (bounded value inside)
  unfold canonical
  split
  · refine ⟨groups.map hexText, [], ?_, .inl ?_⟩
    · simpa using parts small
    · simp [written, colon]
  · rename_i start length found
    refine ⟨(groups.take start).map hexText, (groups.drop (start + length)).map hexText, ?_, .inr rfl⟩
    intro group member
    rcases List.mem_append.mp member with early | late
    · exact parts (fun _ inside => small _ (List.mem_of_mem_take inside)) group early
    · exact parts (fun _ inside => small _ (List.mem_of_mem_drop inside)) group late

/-- Every accepted IPv6 text has the writer's lower-case hexadecimal grammar. -/
theorem ipv6_form {text : Str} (valid : IsIpv6 text) :
    ∃ groups left right,
      ipv6Groups text = some groups ∧ groups.length = 8 ∧
      (∀ value ∈ groups, value < 65536) ∧
      (∀ group ∈ left ++ right, 1 ≤ group.length ∧ group.length ≤ 4 ∧
        ∀ unit ∈ group, (48 ≤ unit ∧ unit ≤ 57) ∨ (97 ≤ unit ∧ unit ≤ 102)) ∧
      (text = [58].intercalate (left ++ right) ∨
        text = [58].intercalate left ++ [58, 58] ++ [58].intercalate right) := by
  obtain ⟨groups, read, same⟩ := (ipv6_iff text).mp valid
  obtain ⟨left, right, parts, form⟩ := canonical_form (ipv6Groups_lt read)
  exact ⟨groups, left, right, read, ipv6Groups_length read, ipv6Groups_lt read, parts, same ▸ form⟩

private theorem longestRun_append (runs : List (Nat × Nat)) (run : Nat × Nat) :
    longestRun (runs ++ [run]) =
      if 2 ≤ run.2 ∧ (longestRun runs).all (·.2 < run.2) then some run else longestRun runs := by
  simp [longestRun, List.foldl_append]

/--
The selected run has at least two groups. Every preceding run is strictly
shorter, and every following run is at most as long: ties keep the first.
No selection means every run has fewer than two groups.
-/
theorem longestRun_spec (runs : List (Nat × Nat)) :
    match longestRun runs with
    | none => ∀ run ∈ runs, run.2 < 2
    | some chosen => 2 ≤ chosen.2 ∧ ∃ before after,
        runs = before ++ chosen :: after ∧
        (∀ run ∈ before, run.2 < chosen.2) ∧ (∀ run ∈ after, run.2 ≤ chosen.2) := by
  have reversed : ∀ backwards : List (Nat × Nat),
      match longestRun backwards.reverse with
      | none => ∀ run ∈ backwards.reverse, run.2 < 2
      | some chosen => 2 ≤ chosen.2 ∧ ∃ before after,
          backwards.reverse = before ++ chosen :: after ∧
          (∀ run ∈ before, run.2 < chosen.2) ∧ (∀ run ∈ after, run.2 ≤ chosen.2) := by
    intro backwards
    induction backwards with
    | nil => simp [longestRun]
    | cons run rest ih =>
      simp only [List.reverse_cons]
      rw [longestRun_append]
      cases found : longestRun rest.reverse with
      | none =>
        simp only [found] at ih ⊢
        simp only [Option.all_none, and_true]
        by_cases chosen : 2 ≤ run.2
        · rw [if_pos chosen]
          refine ⟨chosen, rest.reverse, [], rfl, ?_, by simp⟩
          intro earlier member
          exact Nat.lt_of_lt_of_le (ih earlier member) chosen
        · rw [if_neg chosen]
          intro candidate member
          rcases List.mem_append.mp member with earlier | last
          · exact ih candidate earlier
          · simp only [List.mem_singleton] at last
            subst last
            omega
      | some best =>
        simp only [found] at ih ⊢
        obtain ⟨two, before, after, parts, earlier, later⟩ := ih
        simp only [Option.all_some, decide_eq_true_eq]
        by_cases chosen : 2 ≤ run.2 ∧ best.2 < run.2
        · rw [if_pos chosen]
          have larger : best.2 < run.2 := chosen.2
          refine ⟨chosen.1, rest.reverse, [], rfl, ?_, by simp⟩
          intro candidate member
          rw [parts] at member
          rcases List.mem_append.mp member with early | following
          · exact Nat.lt_trans (earlier candidate early) larger
          · rcases List.mem_cons.mp following with rfl | late
            · exact larger
            · exact Nat.lt_of_le_of_lt (later candidate late) larger
        · rw [if_neg chosen]
          have shorter : run.2 ≤ best.2 := by omega
          refine ⟨two, before, after ++ [run], ?_, earlier, ?_⟩
          · simp [parts, List.append_assoc]
          · intro candidate member
            rcases List.mem_append.mp member with late | last
            · exact later candidate late
            · simpa using List.mem_singleton.mp last ▸ shorter
  simpa using reversed runs.reverse

/-- The candidate at each position is exactly the zero run that starts there. -/
theorem zeroRuns_eq (groups : List Nat) :
    zeroRuns groups = (List.range groups.length).map
      (fun start => (start, ((groups.drop start).takeWhile (· == 0)).length)) := rfl

/--
The writer either leaves all groups, when no run has two zeros, or shortens
exactly the first longest zero run. The two sides retain their original groups.
-/
theorem canonical_compression (groups : List Nat) :
    (canonical groups = written groups ∧ ∀ run ∈ zeroRuns groups, run.2 < 2) ∨
    ∃ start length before after,
      zeroRuns groups = before ++ (start, length) :: after ∧
      2 ≤ length ∧
      (∀ run ∈ before, run.2 < length) ∧ (∀ run ∈ after, run.2 ≤ length) ∧
      start < groups.length ∧ length = ((groups.drop start).takeWhile (· == 0)).length ∧
      canonical groups = written (groups.take start) ++ [58, 58] ++ written (groups.drop (start + length)) := by
  have spec := longestRun_spec (zeroRuns groups)
  cases found : longestRun (zeroRuns groups) with
  | none => exact .inl ⟨by simp [canonical, found], by simpa [found] using spec⟩
  | some run =>
    obtain ⟨start, length⟩ := run
    simp only [found] at spec
    obtain ⟨two, before, after, parts, earlier, later⟩ := spec
    have member : (start, length) ∈ zeroRuns groups := by rw [parts]; simp
    obtain ⟨place, inside, same⟩ := List.mem_map.mp member
    have eqs := Prod.mk.inj same
    have bound : start < groups.length := eqs.1 ▸ List.mem_range.mp inside
    refine .inr ⟨start, length, before, after, parts, two, earlier, later, bound, ?_, ?_⟩
    · simpa [eqs.1] using eqs.2.symm
    · simp [canonical, found, colon]

end SpoonbillCore.BrowserOrigin
