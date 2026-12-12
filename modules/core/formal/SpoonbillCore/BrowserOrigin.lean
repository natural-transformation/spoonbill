import SpoonbillCore.Prelude

/-!
# Browser origin

Model of `BrowserOrigin.scala`: the pure parser of an origin as a browser
writes it in an `Origin` header. A text is its code units. Each definition
names the Scala member that it mirrors.

The model keeps the port as the digits that the text holds, so that a theorem
can say how they are written. The value of the digits is `digitsValue`.
-/

namespace SpoonbillCore.BrowserOrigin

/-- `OriginScheme` -/
inductive Scheme where
  | http
  | https
  deriving DecidableEq, Repr

/-- `OriginError` -/
inductive OriginError where
  | missing
  | scheme
  | host
  | port
  deriving DecidableEq, Repr

/-- What `parse` reads of an accepted text: the scheme, the host as written and the port's digits. -/
structure Origin where
  scheme : Scheme
  host : Str
  port : Option Str
  deriving DecidableEq, Repr

/-- `:` -/
def colon : Nat := 58

/-- `.` -/
def dot : Nat := 46

/-- `-` -/
def hyphen : Nat := 45

/-- `[` -/
def openBracket : Nat := 91

/-- `]` -/
def closeBracket : Nat := 93

/-- `https://` -/
def httpsPrefix : Str := [104, 116, 116, 112, 115, 58, 47, 47]

/-- `http://` -/
def httpPrefix : Str := [104, 116, 116, 112, 58, 47, 47]

/-- The text that each scheme starts an origin with. -/
def schemeText : Scheme → Str
  | .https => httpsPrefix
  | .http => httpPrefix

/-- `schemeOf`: the scheme, and the text after its `://`. -/
def schemeOf (text : Str) : Option (Scheme × Str) :=
  if httpsPrefix.isPrefixOf text then some (.https, text.drop 8)
  else if httpPrefix.isPrefixOf text then some (.http, text.drop 7)
  else none

/-- `indexOf`: the place of the first `unit` in a text. -/
def indexOf (unit : Nat) : Str → Option Nat
  | [] => none
  | head :: tail => if head = unit then some 0 else (indexOf unit tail).map (· + 1)

/-- The colon and the digits of a port, or nothing. -/
def portSuffix : Option Str → Str
  | none => []
  | some digits => colon :: digits

/--
`authority`: the host, and the text after the colon that ends it, if any. An
IPv6 address ends at its closing bracket; any other host at its first colon.
-/
def authority (rest : Str) : Except OriginError (Str × Option Str) :=
  if rest.head? = some openBracket then
    match indexOf closeBracket rest with
    | none => .error .host
    | some close =>
      match rest.drop (close + 1) with
      | [] => .ok (rest, none)
      | unit :: digits => if unit = colon then .ok (rest.take (close + 1), some digits) else .error .host
  else
    match indexOf colon rest with
    | none => .ok (rest, none)
    | some place => .ok (rest.take place, some (rest.drop (place + 1)))

/-- `isDigit` -/
def IsDigit (unit : Nat) : Prop := 48 ≤ unit ∧ unit ≤ 57

instance (unit : Nat) : Decidable (IsDigit unit) := by unfold IsDigit; infer_instance

/-- `isHexDigit`: a digit or a lower-case `a` to `f`. -/
def IsHexDigit (unit : Nat) : Prop := IsDigit unit ∨ (97 ≤ unit ∧ unit ≤ 102)

instance (unit : Nat) : Decidable (IsHexDigit unit) := by unfold IsHexDigit; infer_instance

/-- The value of decimal digits. -/
def digitsValue (text : Str) : Nat := text.foldl (fun value unit => value * 10 + (unit - 48)) 0

/-- The value of one hex digit. -/
def hexDigitValue (unit : Nat) : Nat := if unit ≤ 57 then unit - 48 else unit - 87

/-- The value of hex digits, as `Integer.parseInt(group, 16)` reads them. -/
def hexValue (text : Str) : Nat := text.foldl (fun value unit => value * 16 + hexDigitValue unit) 0

/-- `decimal`: one to five digits, the first not zero, read as a number. -/
def decimal (text : Str) : Option Nat :=
  if text ≠ [] ∧ text.length ≤ 5 ∧ text.head? ≠ some 48 ∧ ∀ unit ∈ text, IsDigit unit then
    some (digitsValue text)
  else none

/-- `defaultPort` -/
def defaultPort : Scheme → Nat
  | .https => 443
  | .http => 80

/-- `portOf`: no port, or 1 to 65535 without a leading zero, other than the scheme's default. -/
def portOf (scheme : Scheme) : Option Str → Except OriginError (Option Str)
  | none => .ok none
  | some digits =>
    match decimal digits with
    | some port => if port ≤ 65535 ∧ port ≠ defaultPort scheme then .ok (some digits) else .error .port
    | none => .error .port

/-- `labels`: the parts of a text between separators, empty ones included, as `split(sep, -1)`. -/
def splitOn (separator : Nat) : Str → List Str
  | [] => [[]]
  | head :: tail =>
    if head = separator then [] :: splitOn separator tail
    else
      match splitOn separator tail with
      | first :: rest => (head :: first) :: rest
      | [] => [[head]]

/-- `endsInNumber`: the last label is digits, or `0x` and hex digits. -/
def EndsInNumber (host : Str) : Prop :=
  match (splitOn dot host).getLast? with
  | some last => (last ≠ [] ∧ ∀ unit ∈ last, IsDigit unit) ∨ (last.take 2 = [48, 120] ∧ ∀ unit ∈ last.drop 2, IsHexDigit unit)
  | none => False

instance (host : Str) : Decidable (EndsInNumber host) := by
  unfold EndsInNumber
  split <;> infer_instance

/-- An octet of `ipv4`: `0`, or a number from 1 to 255 without a leading zero. -/
def IsOctet (label : Str) : Prop := (decimal label).any (· ≤ 255) = true ∨ label = [48]

instance (label : Str) : Decidable (IsOctet label) := by unfold IsOctet; infer_instance

/-- `ipv4`: four octets. -/
def IsIpv4 (host : Str) : Prop := (splitOn dot host).length = 4 ∧ ∀ label ∈ splitOn dot host, IsOctet label

instance (host : Str) : Decidable (IsIpv4 host) := by unfold IsIpv4; infer_instance

/-- A label of `domain`: 1 to 63 lower-case letters, digits and hyphens, not starting or ending with a hyphen. -/
def IsLabel (label : Str) : Prop :=
  label ≠ [] ∧ label.length ≤ 63 ∧ label.head? ≠ some hyphen ∧ label.getLast? ≠ some hyphen ∧
    ∀ unit ∈ label, (97 ≤ unit ∧ unit ≤ 122) ∨ IsDigit unit ∨ unit = hyphen

instance (label : Str) : Decidable (IsLabel label) := by unfold IsLabel; infer_instance

/-- `domain`: labels, at most 253 characters in all. -/
def IsDomain (host : Str) : Prop := host.length ≤ 253 ∧ ∀ label ∈ splitOn dot host, IsLabel label

instance (host : Str) : Decidable (IsDomain host) := by unfold IsDomain; infer_instance

/-- One group of `hexGroups`: 1 to 4 lower-case hex digits. -/
def hexGroup (group : Str) : Option Nat :=
  if group ≠ [] ∧ group.length ≤ 4 ∧ ∀ unit ∈ group, IsHexDigit unit then some (hexValue group) else none

/-- `hexGroups`: colon-separated groups; the empty text holds none. -/
def hexGroups (text : Str) : Option (List Nat) :=
  if text = [] then some [] else (splitOn colon text).mapM hexGroup

/-- The place of the first `::`. -/
def indexOfPair : Str → Option Nat
  | first :: second :: rest =>
    if first = colon ∧ second = colon then some 0 else (indexOfPair (second :: rest)).map (· + 1)
  | _ => none

/-- `ipv6Groups`: eight groups, from colon-separated groups with at most one `::`. -/
def ipv6Groups (text : Str) : Option (List Nat) :=
  match indexOfPair text with
  | none =>
    match hexGroups text with
    | some groups => if groups.length = 8 then some groups else none
    | none => none
  | some place =>
    match hexGroups (text.take place), hexGroups (text.drop (place + 2)) with
    | some head, some tail =>
      if head.length + tail.length ≤ 7 then
        some (head ++ List.replicate (8 - head.length - tail.length) 0 ++ tail)
      else none
    | _, _ => none

/-- `Integer.toHexString` of a group: lower-case hex digits without leading zeros. -/
def hexText (value : Nat) : Str := (Nat.toDigits 16 value).map Char.toNat

/-- Groups written with colons between them. -/
def written (groups : List Nat) : Str := [colon].intercalate (groups.map hexText)

/--
For each place, how many zero groups start there. The first longest of these is
always where a run of zeros starts: a place inside a run has fewer after it.
-/
def zeroRuns (groups : List Nat) : List (Nat × Nat) :=
  (List.range groups.length).map fun place => (place, ((groups.drop place).takeWhile (· == 0)).length)

/-- The first longest run of two or more zero groups. -/
def longestRun (runs : List (Nat × Nat)) : Option (Nat × Nat) :=
  runs.foldl (fun found run => if 2 ≤ run.2 ∧ found.all (·.2 < run.2) then some run else found) none

/-- `canonicalIpv6` writes the groups as specified by the URL Standard. -/
def canonical (groups : List Nat) : Str :=
  match longestRun (zeroRuns groups) with
  | none => written groups
  | some (start, length) => written (groups.take start) ++ [colon, colon] ++ written (groups.drop (start + length))

/-- `ipv6` accepts the canonical spelling of eight groups between the brackets. -/
def IsIpv6 (text : Str) : Prop :=
  match ipv6Groups text with
  | some groups => canonical groups = text
  | none => False

instance (text : Str) : Decidable (IsIpv6 text) := by
  unfold IsIpv6
  split <;> infer_instance

/-- `validHost`: an IPv6 address in brackets, an IPv4 address, or a domain name. -/
def ValidHost (host : Str) : Prop :=
  if host.head? = some openBracket then IsIpv6 ((host.drop 1).dropLast)
  else if EndsInNumber host then IsIpv4 host
  else IsDomain host

instance (host : Str) : Decidable (ValidHost host) := by
  unfold ValidHost
  split
  · infer_instance
  · split <;> infer_instance

/-- `BrowserOrigin.parse`, and the rule of the constructor. A missing text is `missing`. -/
def parse (text : Option Str) : Except OriginError Origin :=
  match text with
  | none => .error .missing
  | some text =>
    match schemeOf text with
    | none => .error .scheme
    | some (scheme, rest) =>
      match authority rest with
      | .error refusal => .error refusal
      | .ok (host, portText) =>
        if ValidHost host then (portOf scheme portText).map fun port => { scheme, host, port }
        else .error .host

/-- The text of an accepted origin: its scheme, its host and its port, as written. -/
def Origin.text (origin : Origin) : Str := schemeText origin.scheme ++ origin.host ++ portSuffix origin.port

/-- `localhost` -/
def localhost : Str := [108, 111, 99, 97, 108, 104, 111, 115, 116]

/-- `loopbackHosts`: `localhost`, `127.0.0.1` and `[::1]`. -/
def loopbackHosts : List Str := [localhost, [49, 50, 55, 46, 48, 46, 48, 46, 49], [91, 58, 58, 49, 93]]

/-- `isLoopback` -/
def Origin.IsLoopback (origin : Origin) : Prop := origin.host ∈ loopbackHosts

instance (origin : Origin) : Decidable origin.IsLoopback := by unfold Origin.IsLoopback; infer_instance

/-- `allowedWith`: with secure cookies every HTTPS origin, without them a loopback host. -/
def Origin.AllowedWith (origin : Origin) (secureCookies : Bool) : Prop :=
  if secureCookies then origin.scheme = .https else origin.IsLoopback

instance (origin : Origin) (secureCookies : Bool) : Decidable (origin.AllowedWith secureCookies) := by
  unfold Origin.AllowedWith
  split <;> infer_instance

/-- The constructor, as Java code can call it: the origin, or `none` where it throws. -/
def construct (text : Option Str) : Option Origin :=
  match parse text with
  | .ok origin => some origin
  | .error _ => none

/--
What `equals` of an origin may be given: an origin, or anything else, which
includes its own text and a missing reference.
-/
inductive Argument where
  | origin (value : Origin)
  | other
  deriving DecidableEq, Repr

/-- `equals`: an origin equals an origin with the same text, and nothing else. -/
def Origin.equalsAny (origin : Origin) : Argument → Bool
  | .origin other => origin.text == other.text
  | .other => false

end SpoonbillCore.BrowserOrigin
