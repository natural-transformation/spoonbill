import SpoonbillCore.ViewKey.Invariants
import SpoonbillCore.Tables.Codec

/-! # Table of `DeviceId`, `SessionId` and `ViewKey` -/

namespace SpoonbillCore.Tables

open ViewKey

def hexDigit (value : Nat) : Char :=
  if value < 10 then Char.ofNat (48 + value) else Char.ofNat (87 + value)

/-- A code unit as four hexadecimal digits. -/
def hex4 (unit : Nat) : String :=
  String.mk [hexDigit (unit / 4096 % 16), hexDigit (unit / 256 % 16), hexDigit (unit / 16 % 16),
    hexDigit (unit % 16)]

/--
A JVM string: `'` and then its code units. A printable ASCII character other
than `%`, `|` and `~` stands for itself; any other unit is `%` and four
hexadecimal digits. A set of origins separates its strings with `|` and a
scope its two parts with `~`, so no string holds either.
-/
def str (units : Str) : String :=
  "'" ++ String.join (units.map fun unit =>
    if 33 ≤ unit ∧ unit ≤ 126 ∧ unit ≠ 37 ∧ unit ≠ 124 ∧ unit ≠ 126 then String.singleton (Char.ofNat unit)
    else "%" ++ hex4 unit)

/--
Every ASCII character, and some beyond: the next unit, a no-break space, a
letter with an accent, two letters that fold to `s` and `k` where case is
ignored, a full-width `A`, and half a surrogate pair. A rule that is a set of
characters is asked about each of them, since a sample shows nothing of the
others.
-/
def everyCharacter : List Nat := List.range 128 ++ [128, 160, 233, 0x017F, 0x212A, 0xFF21, 0xD800]

/-- The code units of an ASCII literal. -/
def units (literal : String) : Str := literal.toList.map Char.toNat

/--
Texts that are no key. One has no comma. The others have one and break a later
rule: a length with a leading zero, a session id of two full stops, a second
comma, and no text at all. Only a text that the model refuses is kept, and the
table below asks the Scala code about each of them. The records that hold a
key took them too while a key was a text; a key is a class now.
-/
def malformedKeys : List Str :=
  ([units "6:deviceview", units "06,deviceview1", units "6,device..", units "6,device,view", []] :
    List Str).filter fun text => (parse asciiToInt (some text)).isNone

def viewKey : Array String := Id.run do
  let mut out := #[]
  let devices : List (Option Str) :=
    [none, some [], some (units "a"), some (units "device"), some (units "A-Z_0.9~"),
      some (List.replicate 128 120), some (List.replicate 129 120), some (units "a b"),
      some (units "a,b"), some (units "a:b"), some (units "a/b"), some [233], some [0xD800],
      some (units "."), some (units ".."), some (units "a%b"),
      -- The last letter, and the character just outside each range of letters.
      some (units "az"), some (units "a`b"), some (units "a{b"), some (units "a@b"), some (units "a[b")]
  let sessions : List (Option Str) :=
    [none, some [], some (units "s"), some (units "view"), some (units "."), some (units ".."),
      some (units "..."), some (List.replicate 60 121), some (List.replicate 61 121),
      some (units "a,b"), some (units "-~_."), some [0x0131]]
  -- `fromString`, and the constructor of each id as Java code calls it: it throws where
  -- `fromString` answers `None`.
  for device in devices do
    out := out.push (row ["deviceId", nullable str device, found str (deviceId device)])
    out := out.push (row ["newDeviceId", nullable str device, orThrows str (deviceId device)])
  for session in sessions do
    out := out.push (row ["sessionId", nullable str session, found str (sessionId session)])
    out := out.push (row ["newSessionId", nullable str session, orThrows str (sessionId session)])
  -- Every character in the first and in the last place of an id, beside an `x`: the full stop
  -- is allowed there, so the character alone decides. The same ids are then the two arguments
  -- of a key, and the two ids inside the text of a key.
  for unit in everyCharacter do
    for id in ([[unit, 120], [120, unit]] : List Str) do
      out := out.push (row ["deviceId", str id, found str (deviceId (some id))])
      out := out.push (row ["sessionId", str id, found str (sessionId (some id))])
      out := out.push (row ["newDeviceId", str id, orThrows str (deviceId (some id))])
      out := out.push (row ["newSessionId", str id, orThrows str (sessionId (some id))])
      out := out.push (row ["apply", str id, str (units "view"),
        orThrows str (ViewKey.apply (some id) (some (units "view")))])
      out := out.push (row ["apply", str (units "device"), str id,
        orThrows str (ViewKey.apply (some (units "device")) (some id))])
      for text in ([units "2," ++ id ++ units "view", units "6,device" ++ id] : List Str) do
        out := out.push (row ["parse", str text, found str (parse asciiToInt (some text))])
    -- Every character as the first of the text of a key, where only `1` is the length of the
    -- device id `a`, and as the last one, where it is the whole session id.
    for text in ([unit :: units ",ab", units "1,a" ++ [unit]] : List Str) do
      out := out.push (row ["parse", str text, found str (parse asciiToInt (some text))])
  for device in devices do
    for session in sessions do
      out := out.push (row ["apply", nullable str device, nullable str session,
        orThrows str (ViewKey.apply device session)])
      -- Whatever `apply` builds, `parse` reads back.
      match ViewKey.apply device session with
      | some built => out := out.push (row ["parse", str built, found str (parse asciiToInt (some built))])
      | none => pure ()
  -- The key's constructor as Java code calls it, with two ids or a missing one: an id is a class
  -- that checked itself, so a missing one is what it refuses.
  for device in ([none, some (units "a"), some (units "device")] : List (Option Str)) do
    for session in ([none, some (units "s"), some (units "view")] : List (Option Str)) do
      out := out.push (row ["newViewKey", nullable str device, nullable str session,
        orThrows str (ViewKey.apply device session)])
  -- `equals` of two device ids, two session ids and two keys that their own factories built: the
  -- refusal of a text that is none, or whether the two are equal. Each differs alone in its first
  -- and in its last character, and in case, so every character of either text decides a row.
  let sameRow (operation : String) (read : Option Str → Option Str) (left right : Str) : String :=
    row [operation, str left, str right,
      match read (some left), read (some right) with
      | some first, some second => "ok:" ++ bool (sameId first second)
      | _, _ => "err:none"]
  let keyText (value : Option Str) : Option Str := parse asciiToInt value
  for (left, right) in ([(units "ab", units "ab"), (units "ab", units "ac"), (units "a", units "ab"),
      (units "ab", units "AB")] : List (Str × Str)) do
    out := out.push (sameRow "deviceIdEquals" deviceId left right)
    out := out.push (sameRow "sessionIdEquals" sessionId left right)
  for (left, right) in ([(units "1,ab", units "1,ab"), (units "1,ab", units "1,ac"), (units "1,ab", units "1,aB"),
      (units "1,ab", units "1,Ab"), (units "1,ab", units "2,ab")] : List (Str × Str)) do
    out := out.push (sameRow "viewKeyEquals" keyText left right)
  for unit in everyCharacter do
    for (left, right) in ([([unit, 98], units "ab"), ([97, unit], units "ab"), (units "ab", [unit, 98]),
        (units "ab", [97, unit])] : List (Str × Str)) do
      out := out.push (sameRow "deviceIdEquals" deviceId left right)
      out := out.push (sameRow "sessionIdEquals" sessionId left right)
    -- A character as the device id, and as the session id, of a key. The first character of a key
    -- is the length of its device id, so each character stands there too: only `1` gives a key.
    for (left, right) in ([(units "1," ++ [unit, 98], units "1,ab"), (units "1,a" ++ [unit], units "1,ab"),
        ([unit] ++ units ",ab", units "1,ab"), (units "1,ab", units "1," ++ [unit, 98]),
        (units "1,ab", units "1,a" ++ [unit]), (units "1,ab", [unit] ++ units ",ab")] : List (Str × Str)) do
      out := out.push (sameRow "viewKeyEquals" keyText left right)
  -- `equals` of the id `ab` and of the key `1,ab` for each kind of argument: a value of its kind
  -- (`value:` and its text), a missing reference, its own text, and a value of another kind.
  for (operation, own, other) in ([("deviceIdEqualsAny", units "ab", units "ac"),
      ("sessionIdEqualsAny", units "ab", units "ac"), ("viewKeyEqualsAny", units "1,ab", units "1,ac")] :
      List (String × Str × Str)) do
    for (cell, argument) in ([("value:" ++ str own, .value own), ("value:" ++ str other, .value other),
        ("null", .other), ("text", .other), ("otherKind", .other)] : List (String × IdArgument)) do
      out := out.push (row [operation, cell, bool (idEqualsAny own argument)])
  let longest := units "128," ++ List.replicate 128 120 ++ List.replicate 60 121
  let texts : List (Option Str) :=
    [none, some [], some (units "devicesession"), some (units "6:deviceview"),
      some (units "6,deviceview"), some (units "06,deviceview"), some (units "+6,deviceview"),
      some (units "-6,deviceview"), some (units "-1,deviceview"), some (units "-0,deviceview"),
      some (units "0,deviceview"), some (units "6,device"), some (units "20,deviceview"),
      some (units "6,device,view"), some (units "6,device view"), some (units "6,device.."),
      some (units "6,device."), some (units "5,deviceview"), some (units "7,deviceview"),
      some (units ",deviceview"), some (units "6,"), some (units "1,a"), some (units "1,ab"),
      some (units "2147483647,x"), some (units "2147483648,x"), some (units "99999999999999999999,x"),
      some (32 :: units "6,deviceview"), some (units "6 ,deviceview"), some (units "6,deviceview" ++ [10]),
      some (units "3,..."), some (units "1,..."), some (units "2,..."), some (units "1,...."),
      -- Other Unicode digits: Scala reads them as a length, and the rebuilt key then differs.
      some (0x0666 :: units ",deviceview"), some (0xFF16 :: units ",deviceview"),
      some (units "6,devic" ++ [0xD800] ++ units "view"),
      some longest, some (longest ++ [121]),
      some (units "129," ++ List.replicate 129 120 ++ [121]),
      some (units "128," ++ List.replicate 128 120), some (units "0128," ++ List.replicate 128 120 ++ [121])]
  for value in texts ++ malformedKeys.map some do
    out := out.push (row ["parse", nullable str value, found str (parse asciiToInt value)])
  -- The longest key. No decision depends on this number alone: `parse` compares the rebuilt key
  -- with the text. A provider reads it as the width of a stored view id.
  out := out.push (row ["maxLength", toString maxLength])
  return out

end SpoonbillCore.Tables
