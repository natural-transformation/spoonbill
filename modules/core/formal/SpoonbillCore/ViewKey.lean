import SpoonbillCore.Prelude

/-!
# View keys

Model of `ViewKey.scala`: the device id, the session id and the key that is
built from both, `<length of the device id>,<device id><session id>`.

The three are classes. The constructor of an id checks the rule that
`fromString` answers, and the key's constructor refuses a missing id, so a
key built from texts through these constructors is built exactly where the
model's `apply` gives one.

A text is a `Str`: the UTF-16 code units of a JVM string.

`parse` reads the length with `String.toIntOption`. The model takes that
function as a parameter, `toInt`. What `parse` accepts is proved for every
`toInt`. That `parse` reads back every key is proved for every `toInt` that
reads back the decimal text of a length (`ReadsLengths`), as Scala's does.
-/

namespace SpoonbillCore.ViewKey

/-- The comma that ends the length. -/
def comma : Nat := 44

/-- `ViewIds.allowed`: an ASCII letter, a digit, or one of `._~-`. -/
def Allowed (unit : Nat) : Prop :=
  (97 ≤ unit ∧ unit ≤ 122) ∨ (65 ≤ unit ∧ unit ≤ 90) ∨ (48 ≤ unit ∧ unit ≤ 57) ∨
    unit = 46 ∨ unit = 95 ∨ unit = 126 ∨ unit = 45

instance (unit : Nat) : Decidable (Allowed unit) := by unfold Allowed; infer_instance

/-- `ViewIds.valid`, for a text that is present. -/
def ValidId (maxLength : Nat) (text : Str) : Prop :=
  text ≠ [] ∧ text.length ≤ maxLength ∧ ∀ unit ∈ text, Allowed unit

instance (maxLength : Nat) (text : Str) : Decidable (ValidId maxLength text) := by
  unfold ValidId; infer_instance

/-- What `DeviceId.fromString` accepts: 1 to 128 allowed characters. -/
def IsDeviceId (text : Str) : Prop := ValidId 128 text

/-- What `SessionId.fromString` accepts: 1 to 60 allowed characters, and neither `.` nor `..`. -/
def IsSessionId (text : Str) : Prop := ValidId 60 text ∧ text ≠ [46] ∧ text ≠ [46, 46]

instance (text : Str) : Decidable (IsDeviceId text) := by unfold IsDeviceId; infer_instance

instance (text : Str) : Decidable (IsSessionId text) := by unfold IsSessionId; infer_instance

/-- `DeviceId.fromString`, and the constructor that Java code can call, which throws where this is `none`. A missing text is `none`. -/
def deviceId (value : Option Str) : Option Str :=
  match value with
  | none => none
  | some text => if IsDeviceId text then some text else none

/-- `SessionId.fromString`, and the constructor that Java code can call, which throws where this is `none`. A missing text is `none`. -/
def sessionId (value : Option Str) : Option Str :=
  match value with
  | none => none
  | some text => if IsSessionId text then some text else none

/--
`Integer.toString` of a length below 1000. A device id has at most 128
characters, so the key never needs more.
-/
def decimal (n : Nat) : Str :=
  if n < 10 then [48 + n]
  else if n < 100 then [48 + n / 10, 48 + n % 10]
  else [48 + n / 100, 48 + n / 10 % 10, 48 + n % 10]

/-- The text of a key: the length of the device id, a comma, then both ids. -/
def key (device session : Str) : Str := decimal device.length ++ comma :: (device ++ session)

/--
`ViewKey.apply` of two ids that their constructors build from these texts:
`none` when a constructor throws `IllegalArgumentException` for a text that is
no id, or `apply` throws it for a missing id.
-/
def apply (device session : Option Str) : Option Str :=
  match deviceId device, sessionId session with
  | some device, some session => some (key device session)
  | _, _ => none

/-- `text.indexOf(',')`. The JVM's `-1` is `none`. -/
def commaIndex : Str → Option Nat
  | [] => none
  | unit :: rest => if unit = comma then some 0 else (commaIndex rest).map (· + 1)

/-- `ViewKey.MaxLength` -/
def maxLength : Nat := 3 + 1 + 128 + 60

/-- `ViewKey.parse`, with `toInt` for `String.toIntOption`. A missing text is `none`. -/
def parse (toInt : Str → Option Int) (value : Option Str) : Option Str :=
  match value with
  | none => none
  | some text =>
    if ¬text.length ≤ maxLength then none
    else
      -- `text.substring(0, math.max(comma, 0))`
      match toInt (text.take ((commaIndex text).getD 0)) with
      | none => none
      | some length =>
        if length < 0 then none
        else
          -- `text.substring(comma + 1)`: the whole text when it has no comma
          let rest :=
            match commaIndex text with
            | none => text
            | some index => text.drop (index + 1)
          match deviceId (some (rest.take length.toNat)), sessionId (some (rest.drop length.toNat)) with
          | some device, some session => if key device session = text then some (key device session) else none
          | _, _ => none

/--
`equals` of `DeviceId`, of `SessionId` and of `ViewKey`: two values of one kind
are equal when their texts are. A device id never equals a session id or a key;
the model keeps the kinds apart by where it holds them.
-/
def sameId (left right : Str) : Bool := left == right

/--
What `equals` of an id or a key may be given: a value of its own kind, or
anything else, which includes a value of another kind, its own text and a
missing reference.
-/
inductive IdArgument where
  | value (text : Str)
  | other
  deriving DecidableEq, Repr

/-- `equals` for any argument: an id or a key equals nothing that is no value of its kind. -/
def idEqualsAny (text : Str) : IdArgument → Bool
  | .value other => sameId text other
  | .other => false

end SpoonbillCore.ViewKey
