import SpoonbillCore.ViewKey

/-!
# View keys: invariants

A key fits its column, no two pairs of ids share a key, and `parse` accepts
exactly the keys that `apply` builds.
-/

namespace SpoonbillCore.ViewKey

/-! ## E1: what an id is -/

theorem deviceId_some_iff {value : Option Str} {id : Str} :
    deviceId value = some id ↔ value = some id ∧ IsDeviceId id := by
  unfold deviceId
  cases value with
  | none => simp
  | some text =>
    simp only
    split
    · rename_i valid
      constructor
      · intro h; cases h; exact ⟨rfl, valid⟩
      · rintro ⟨same, _⟩; exact same
    · rename_i invalid
      constructor
      · intro h; cases h
      · rintro ⟨same, valid⟩; cases same; exact absurd valid invalid

theorem sessionId_some_iff {value : Option Str} {id : Str} :
    sessionId value = some id ↔ value = some id ∧ IsSessionId id := by
  unfold sessionId
  cases value with
  | none => simp
  | some text =>
    simp only
    split
    · rename_i valid
      constructor
      · intro h; cases h; exact ⟨rfl, valid⟩
      · rintro ⟨same, _⟩; exact same
    · rename_i invalid
      constructor
      · intro h; cases h
      · rintro ⟨same, valid⟩; cases same; exact absurd valid invalid

/-- An allowed character is an ASCII letter, a digit, or one of `.`, `_`, `~` and `-`, and nothing else. -/
theorem allowed_iff (unit : Nat) :
    Allowed unit ↔
      (97 ≤ unit ∧ unit ≤ 122) ∨ (65 ≤ unit ∧ unit ≤ 90) ∨ (48 ≤ unit ∧ unit ≤ 57) ∨
        unit = 46 ∨ unit = 95 ∨ unit = 126 ∨ unit = 45 :=
  Iff.rfl

/-- The character that ends the length of a key is the comma. -/
theorem comma_eq : comma = 44 := rfl

/--
An allowed character is printable ASCII that needs no escaping in a cookie, a
URL path or a file name: it is above the space and below DELETE, and it is
none of `"`, `%`, `,`, `/`, `:`, `;`, `=`, `?` and the backslash.
-/
theorem allowed_is_plain {unit : Nat} (allowed : Allowed unit) :
    32 < unit ∧ unit < 127 ∧ unit ≠ 34 ∧ unit ≠ 37 ∧ unit ≠ 44 ∧ unit ≠ 47 ∧ unit ≠ 58 ∧ unit ≠ 59 ∧
      unit ≠ 61 ∧ unit ≠ 63 ∧ unit ≠ 92 := by
  unfold Allowed at allowed
  omega

/-- A device id has 1 to 128 characters, and each of them is allowed. -/
theorem deviceId_shape {text : Str} (valid : IsDeviceId text) :
    0 < text.length ∧ text.length ≤ 128 ∧ ∀ unit ∈ text, Allowed unit := by
  obtain ⟨nonEmpty, short, allowed⟩ := valid
  refine ⟨?_, short, allowed⟩
  cases text with
  | nil => exact absurd rfl nonEmpty
  | cons _ _ => simp

/--
A session id has 1 to 60 allowed characters, and it is neither `.` nor `..`,
which a URL path and a file system read as a directory.
-/
theorem sessionId_shape {text : Str} (valid : IsSessionId text) :
    0 < text.length ∧ text.length ≤ 60 ∧ (∀ unit ∈ text, Allowed unit) ∧ text ≠ [46] ∧ text ≠ [46, 46] := by
  obtain ⟨⟨nonEmpty, short, allowed⟩, notDot, notDots⟩ := valid
  refine ⟨?_, short, allowed, notDot, notDots⟩
  cases text with
  | nil => exact absurd rfl nonEmpty
  | cons _ _ => simp

/-- No id holds a comma: none of the allowed characters is one. -/
theorem allowed_ne_comma {unit : Nat} (allowed : Allowed unit) : unit ≠ comma := by
  unfold Allowed at allowed
  unfold comma
  omega

/-! ## The decimal length -/

/-- The length is written in ASCII digits. -/
theorem decimal_digits {n unit : Nat} (inside : unit ∈ decimal n) (small : n < 1000) :
    48 ≤ unit ∧ unit ≤ 57 := by
  unfold decimal at inside
  split at inside
  · simp at inside; omega
  · split at inside
    · simp at inside; omega
    · simp at inside; omega

/-- So the length holds no comma. -/
theorem decimal_no_comma {n : Nat} (small : n < 1000) : ∀ unit ∈ decimal n, unit ≠ comma := by
  intro unit inside
  have := decimal_digits inside small
  unfold comma
  omega

/-- The length takes at most three characters. -/
theorem decimal_length_le (n : Nat) : (decimal n).length ≤ 3 := by
  unfold decimal
  split
  · simp
  · split <;> simp

/-- Two lengths with the same decimal text are the same length. -/
theorem decimal_injective {m n : Nat} (smallM : m < 1000) (smallN : n < 1000)
    (same : decimal m = decimal n) : m = n := by
  unfold decimal at same
  by_cases oneM : m < 10 <;> by_cases oneN : n < 10 <;> by_cases twoM : m < 100 <;>
    by_cases twoN : n < 100 <;> simp [oneM, oneN, twoM, twoN] at same <;> omega

/-! ## Texts with one comma -/

/-- The first comma of `front,rest` is right after `front` when `front` holds none. -/
theorem commaIndex_append {front : Str} (rest : Str) (noComma : ∀ unit ∈ front, unit ≠ comma) :
    commaIndex (front ++ comma :: rest) = some front.length := by
  induction front with
  | nil => simp [commaIndex]
  | cons unit front ih =>
    have notComma : unit ≠ comma := noComma unit (by simp)
    have inner := ih (fun other inside => noComma other (by simp [inside]))
    simp [commaIndex, notComma, inner]

/-- Two texts `front,rest` whose fronts hold no comma are equal only part by part. -/
theorem append_comma_inj {front other rest tail : Str} (noComma : ∀ unit ∈ front, unit ≠ comma)
    (noCommaOther : ∀ unit ∈ other, unit ≠ comma)
    (same : front ++ comma :: rest = other ++ comma :: tail) : front = other ∧ rest = tail := by
  induction front generalizing other with
  | nil =>
    cases other with
    | nil => simp at same; exact ⟨rfl, same⟩
    | cons unit other =>
      simp at same
      exact absurd same.1.symm (noCommaOther unit (by simp))
  | cons unit front ih =>
    cases other with
    | nil =>
      simp at same
      exact absurd same.1 (noComma unit (by simp))
    | cons otherUnit other =>
      simp at same
      obtain ⟨rfl, tails⟩ := same
      obtain ⟨rfl, rfl⟩ := ih (fun u inside => noComma u (by simp [inside]))
        (fun u inside => noCommaOther u (by simp [inside])) tails
      exact ⟨rfl, rfl⟩

/-! ## E2: a key fits the stored column -/

/-- The bound of a key is 192 characters: three digits, a comma, 128 for the device id and 60 for the session id. -/
theorem maxLength_eq : maxLength = 192 := by decide

/-- A key has at most 192 characters. -/
theorem key_length_le {device session : Str} (validDevice : IsDeviceId device)
    (validSession : IsSessionId session) : (key device session).length ≤ maxLength := by
  have digits := decimal_length_le device.length
  have deviceLength := validDevice.2.1
  have sessionLength := validSession.1.2.1
  unfold key maxLength
  simp only [List.length_append, List.length_cons]
  omega

/-! ## E3: no two pairs of ids give the same key -/

theorem key_injective {device session otherDevice otherSession : Str}
    (validDevice : IsDeviceId device) (validOther : IsDeviceId otherDevice)
    (same : key device session = key otherDevice otherSession) :
    device = otherDevice ∧ session = otherSession := by
  have small : device.length < 1000 := by have := validDevice.2.1; omega
  have smallOther : otherDevice.length < 1000 := by have := validOther.2.1; omega
  obtain ⟨digits, ids⟩ := append_comma_inj (decimal_no_comma small) (decimal_no_comma smallOther) same
  exact List.append_inj ids (decimal_injective small smallOther digits)

/-! ## E5: `parse` accepts only what `apply` builds -/

/--
Whatever `toInt` answers, a parsed key is the text itself, and that text is the
key of a valid device id and a valid session id. So a view has one stored form.
-/
theorem parse_closed {toInt : Str → Option Int} {value : Option Str} {result : Str}
    (ok : parse toInt value = some result) :
    value = some result ∧
      ∃ device session, IsDeviceId device ∧ IsSessionId session ∧ result = key device session := by
  unfold parse at ok
  cases value with
  | none => cases ok
  | some text =>
    simp only at ok
    split at ok
    · cases ok
    · split at ok
      · cases ok
      · split at ok
        · cases ok
        · split at ok
          · rename_i device session deviceOk sessionOk
            split at ok
            · rename_i sameText
              cases ok
              exact ⟨by rw [sameText], device, session, (deviceId_some_iff.mp deviceOk).2,
                (sessionId_some_iff.mp sessionOk).2, rfl⟩
            · cases ok
          · cases ok

/-- E6: where `parse` builds a key, `apply` accepts the ids: its check never throws there. -/
theorem apply_of_valid {device session : Str} (validDevice : IsDeviceId device)
    (validSession : IsSessionId session) :
    apply (some device) (some session) = some (key device session) := by
  unfold apply
  rw [deviceId_some_iff.mpr ⟨rfl, validDevice⟩, sessionId_some_iff.mpr ⟨rfl, validSession⟩]

/-- `apply` builds a key for valid ids only. -/
theorem apply_some_iff {device session : Option Str} {result : Str} :
    apply device session = some result ↔
      ∃ validDevice validSession, device = some validDevice ∧ session = some validSession ∧
        IsDeviceId validDevice ∧ IsSessionId validSession ∧ result = key validDevice validSession := by
  unfold apply
  constructor
  · intro h
    split at h
    · rename_i validDevice validSession deviceOk sessionOk
      cases h
      obtain ⟨sameDevice, isDevice⟩ := deviceId_some_iff.mp deviceOk
      obtain ⟨sameSession, isSession⟩ := sessionId_some_iff.mp sessionOk
      exact ⟨validDevice, validSession, sameDevice, sameSession, isDevice, isSession, rfl⟩
    · cases h
  · rintro ⟨validDevice, validSession, rfl, rfl, isDevice, isSession, rfl⟩
    rw [deviceId_some_iff.mpr ⟨rfl, isDevice⟩, sessionId_some_iff.mpr ⟨rfl, isSession⟩]

/-! ## E4: `parse` reads back every key -/

/-- What the round trip needs of `String.toIntOption`: it reads the decimal text of a length. -/
def ReadsLengths (toInt : Str → Option Int) : Prop :=
  ∀ n : Nat, n ≤ 128 → toInt (decimal n) = some (n : Int)

/-- Dropping `front` and the comma of `front,rest` leaves `rest`. -/
private theorem drop_front_comma (front rest : Str) : (front ++ comma :: rest).drop (front.length + 1) = rest := by
  simp

theorem parse_key {toInt : Str → Option Int} (reads : ReadsLengths toInt) {device session : Str}
    (validDevice : IsDeviceId device) (validSession : IsSessionId session) :
    parse toInt (some (key device session)) = some (key device session) := by
  have small : device.length < 1000 := by have := validDevice.2.1; omega
  have index : commaIndex (key device session) = some (decimal device.length).length :=
    commaIndex_append _ (decimal_no_comma small)
  have front : (key device session).take (decimal device.length).length = decimal device.length := by
    unfold key
    exact List.take_left
  have rest : (key device session).drop ((decimal device.length).length + 1) = device ++ session :=
    drop_front_comma _ _
  unfold parse
  simp only
  rw [if_neg (by simpa using key_length_le validDevice validSession)]
  rw [index]
  simp only [Option.getD_some]
  rw [front, reads device.length validDevice.2.1]
  simp only
  rw [if_neg (by omega), rest, Int.toNat_natCast, List.take_left, List.drop_left,
    deviceId_some_iff.mpr ⟨rfl, validDevice⟩, sessionId_some_iff.mpr ⟨rfl, validSession⟩]
  simp

/-- A parsed key parses to itself: `parse` is the identity on what it accepts. -/
theorem parse_idempotent {toInt : Str → Option Int} (reads : ReadsLengths toInt) {value : Option Str}
    {result : Str} (ok : parse toInt value = some result) : parse toInt (some result) = some result := by
  obtain ⟨_, device, session, validDevice, validSession, rfl⟩ := parse_closed ok
  exact parse_key reads validDevice validSession

/-- The key that `apply` builds is exactly a text that `parse` accepts. -/
theorem parse_some_iff {toInt : Str → Option Int} (reads : ReadsLengths toInt) {text result : Str} :
    parse toInt (some text) = some result ↔
      result = text ∧ ∃ device session, apply (some device) (some session) = some text := by
  constructor
  · intro ok
    obtain ⟨same, device, session, validDevice, validSession, built⟩ := parse_closed ok
    cases same
    exact ⟨rfl, device, session, by rw [apply_of_valid validDevice validSession, built]⟩
  · rintro ⟨rfl, device, session, built⟩
    obtain ⟨validDevice, validSession, sameDevice, sameSession, isDevice, isSession, rfl⟩ :=
      apply_some_iff.mp built
    exact parse_key reads isDevice isSession

/-! ## What `String.toIntOption` answers for ASCII text -/

/-- The number that a run of ASCII digits writes, or `none` for any other character. -/
def digitsValue : Str → Nat → Option Nat
  | [], sum => some sum
  | unit :: rest, sum =>
    if 48 ≤ unit ∧ unit ≤ 57 then digitsValue rest (sum * 10 + (unit - 48)) else none

/--
`String.toIntOption` on ASCII text: an optional sign, then digits, within the
range of an `Int`. Scala also reads other Unicode digits. A key holds none,
and `parse` refuses a text whose rebuilt key differs, so the tables use this
function for `toInt`.
-/
def asciiToInt (text : Str) : Option Int :=
  match text with
  | [] => none
  | first :: rest =>
    if first = 45 then
      if rest = [] then none
      else (digitsValue rest 0).bind fun value => if value ≤ 2147483648 then some (-(value : Int)) else none
    else if first = 43 then
      if rest = [] then none
      else (digitsValue rest 0).bind fun value => if value ≤ 2147483647 then some (value : Int) else none
    else (digitsValue text 0).bind fun value => if value ≤ 2147483647 then some (value : Int) else none

/-- The ASCII reading satisfies what the round trip needs. -/
theorem asciiToInt_readsLengths : ReadsLengths asciiToInt := by
  intro n small
  unfold decimal
  split
  · rename_i one
    have notMinus : ¬(48 + n = 45) := by omega
    have notPlus : ¬(48 + n = 43) := by omega
    have digit : 48 ≤ 48 + n ∧ 48 + n ≤ 57 := by omega
    simp only [asciiToInt, digitsValue, if_neg notMinus, if_neg notPlus, if_pos digit, Option.bind]
    have value : 0 * 10 + (48 + n - 48) = n := by omega
    rw [value, if_pos (by omega)]
  · split
    · rename_i two
      have notMinus : ¬(48 + n / 10 = 45) := by omega
      have notPlus : ¬(48 + n / 10 = 43) := by omega
      have first : 48 ≤ 48 + n / 10 ∧ 48 + n / 10 ≤ 57 := by omega
      have second : 48 ≤ 48 + n % 10 ∧ 48 + n % 10 ≤ 57 := by omega
      simp only [asciiToInt, digitsValue, if_neg notMinus, if_neg notPlus, if_pos first, if_pos second,
        Option.bind]
      have value : (0 * 10 + (48 + n / 10 - 48)) * 10 + (48 + n % 10 - 48) = n := by omega
      rw [value, if_pos (by omega)]
    · rename_i three
      have notMinus : ¬(48 + n / 100 = 45) := by omega
      have notPlus : ¬(48 + n / 100 = 43) := by omega
      have first : 48 ≤ 48 + n / 100 ∧ 48 + n / 100 ≤ 57 := by omega
      have second : 48 ≤ 48 + n / 10 % 10 ∧ 48 + n / 10 % 10 ≤ 57 := by omega
      have third : 48 ≤ 48 + n % 10 ∧ 48 + n % 10 ≤ 57 := by omega
      simp only [asciiToInt, digitsValue, if_neg notMinus, if_neg notPlus, if_pos first, if_pos second,
        if_pos third, Option.bind]
      have value : ((0 * 10 + (48 + n / 100 - 48)) * 10 + (48 + n / 10 % 10 - 48)) * 10 +
          (48 + n % 10 - 48) = n := by omega
      rw [value, if_pos (by omega)]

/-! ## E7: equality -/

/-- Two device ids, two session ids or two keys are equal exactly when their texts are. -/
theorem sameId_iff {left right : Str} : sameId left right = true ↔ left = right := by
  simp [sameId]

/--
An id or a key equals an argument only when that is a value of its kind with
the same text: never a value of another kind, its own text or a missing
reference.
-/
theorem idEqualsAny_iff {text : Str} {argument : IdArgument} :
    idEqualsAny text argument = true ↔ argument = .value text := by
  cases argument with
  | value other =>
    simp only [idEqualsAny, sameId_iff]
    constructor
    · intro same; rw [same]
    · intro same; cases same; rfl
  | other => simp [idEqualsAny]

end SpoonbillCore.ViewKey
