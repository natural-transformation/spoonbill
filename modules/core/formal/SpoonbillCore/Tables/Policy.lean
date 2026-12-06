import SpoonbillCore.BrowserPolicy
import SpoonbillCore.Tables.Presentation
import SpoonbillCore.Tables.ViewKey

/-!
# Tables of the name, token, origin, path and scope rules

`Tables/Configuration.lean` holds the rows of the policy and the configuration.
-/

namespace SpoonbillCore.Tables

open BrowserPolicy

def originError : BrowserOrigin.OriginError → String
  | .missing => "Missing"
  | .scheme => "Scheme"
  | .host => "Host"
  | .port => "Port"

def originScheme : BrowserOrigin.Scheme → String
  | .https => "Https"
  | .http => "Http"

/-- An accepted origin: its scheme, its host and its port's digits, separated by `~`. -/
def originParts (origin : BrowserOrigin.Origin) : String :=
  s!"{originScheme origin.scheme}~{str origin.host}~{nullable str origin.port}"

/-- An origin as the policy takes it: a text, or `none` when it is missing. -/
abbrev OriginSample := Option Str

def originSample (literal : String) : OriginSample := some (units literal)

def exactOrigin : OriginSample := originSample "https://app.example"

def secondOrigin : OriginSample := originSample "https://app.example:8443"

def plainHttp : OriginSample := originSample "http://app.example"

def loopbackHttp : OriginSample := originSample "http://localhost"

def loopbackHttps : OriginSample := originSample "https://localhost"

def withPath : OriginSample := originSample "https://app.example/"

def upperScheme : OriginSample := originSample "HTTPS://app.example"

def unparsed : OriginSample := originSample "https://exa mple"

def missingOrigin : OriginSample := none

/--
Origins of each kind: accepted ones, and each way a text can differ from what a
browser writes. The rows of `parse` ask about each one, and the rows of
`errors` take each one alone.
-/
def originSamples : List OriginSample :=
  [exactOrigin, secondOrigin, plainHttp, loopbackHttp, loopbackHttps, withPath, upperScheme, unparsed,
    missingOrigin] ++
  ["https://app.example:65535", "https://app.example:65536", "https://app.example:0", "https://app.example:1",
    "http://127.0.0.1:8080", "http://[::1]:3000", "https://app.example/x", "https://app.example?x=1",
    "https://app.example#f", "https://user@app.example", "ftp://app.example", "ftp://localhost", "app.example",
    "https:///x", "http://LOCALHOST", "https://ex_ample.test", "", "mailto:a@b.example",
    -- What 13.0.0 accepted and a browser never writes: an empty, padded or default port, capitals,
    -- a last full stop.
    "https://app.example:", "https://app.example:0443", "https://app.example:443", "https://APP.EXAMPLE",
    "https://app.example.", "http://localhost:", "http://localhost:80",
    -- A last label that is a number, or `0x` and hex digits: an IPv4 address or nothing.
    "https://app.example.0x10", "https://app.0x", "https://1.2.3.0x4", "https://0127.0.0.1", "https://2130706433",
    "https://127.1", "https://256.1.1.1", "https://1.2.3", "https://app.123",
    -- A last label that starts with a digit and is no number: a browser sends it as written.
    "https://host.3com", "https://host.0a", "https://host.1a", "https://3com",
    -- IPv6 addresses that are not in the shortest form, with a zone or an IPv4 part.
    "https://[0:0:0:0:0:0:0:1]", "https://[::01]", "https://[2001:DB8::1]", "https://[::ffff:1.2.3.4]",
    "https://[fe80::1%25eth0]", "https://[2001:db8::1]", "https://[::]", "https://[1::2::3]", "https://[]",
    "https://[::1", "https://[::1]x", "https://[::1]:",
    -- Labels: an underscore, a hyphen at an end, an empty one, the longest and one more, Punycode.
    "https://my_app.example", "https://-app.example", "https://app-.example", "https://a..b",
    "https://" ++ String.mk (List.replicate 63 'a') ++ ".example", "https://" ++ String.mk (List.replicate 64 'a') ++ ".example",
    "https://xn--bcher-kva.example", "https://bücher.example", "https://app%2eexample"].map originSample

/-- The labels of the hosts of the generated origins. -/
def originLabels : List String :=
  ["a", "app", "example", "localhost", "a-b", "a--b", "1a", "3com", "0a", "0", "1", "01", "255", "256", "0x",
    "0x10", "0xg", "xn--a", "xn--bcher-kva", String.mk (List.replicate 63 'a'), String.mk (List.replicate 64 'a'),
    "A", "a_b", "-a", ""]

/-- IPv6 hosts: shortest forms, other spellings of the same groups, and texts that read as no groups. -/
def ipv6Hosts : List String :=
  ["[::]", "[::1]", "[1::]", "[1::2]", "[1:0:0:2::3]", "[1::2:0:0:3]", "[1:2:3:4:5:6:7:8]", "[1:0:2:0:3:0:4:0]",
    "[ffff::]", "[2001:db8::1]", "[1:0:2:3:4:5:6:7]", "[1::2:3:4:5:6:7]", "[1:0:0:2:0:0:0:3]", "[0:0:0:0:0:0:0:1]",
    "[::01]", "[::0001]", "[2001:DB8::1]", "[1:2:3:4:5:6:7]", "[1:2:3:4:5:6:7:8:9]", "[1::2::3]", "[:::]", "[1:::2]",
    "[::fffff]", "[::ffff:1.2.3.4]", "[fe80::1%25eth0]", "[:1::]", "[1::2:]", "[]", "[:]", "[0::]", "[::0]",
    "[a:b:c:d:e:f:a:b]", "[1:2:3:4:5:6::]", "[::1:2:3:4:5:6]", "[1:2:3:4:5:6:7::]",
    -- Two runs of two zero groups: the first is the one that is written as `::`.
    "[1::2:0:0:3:4]", "[1:0:0:2::3:4]"]

/-- IPv4 hosts and near ones. -/
def ipv4Hosts : List String :=
  ["1.2.3.4", "0.0.0.0", "255.255.255.255", "127.0.0.1", "256.1.1.1", "1.2.3", "1.2.3.4.5", "01.2.3.4", "1.2.3.04",
    "1.2.3.0x4", "0x7f.0.0.1", "127.1", "2130706433", "0127.0.0.1", "1.2.3.4.example", "example.1.2.3.4",
    "1.2.3.255", "1.2.3.256", "00.1.2.3", "1.2.3.0", "1.2.3.00"]

def originPorts : List String :=
  ["", ":1", ":80", ":443", ":8080", ":65535", ":65536", ":0", ":08", ":", ":1:2", ":100000", ":12345678901"]

/-- Generated origins: each scheme, each host and each port. -/
def generatedOrigins : List Str :=
  -- A host of 253 characters, the most, and one of 254.
  let longest := ".".intercalate [String.mk (List.replicate 63 'a'), String.mk (List.replicate 63 'a'),
    String.mk (List.replicate 63 'a'), String.mk (List.replicate 61 'a')]
  let hosts := [longest, longest ++ "a"] ++ originLabels ++
    (originLabels.flatMap fun first => originLabels.map fun second => first ++ "." ++ second) ++
    (originLabels.map fun first => first ++ ".example") ++ ipv4Hosts ++ ipv6Hosts
  (["https://", "http://"].flatMap fun scheme => hosts.flatMap fun host => originPorts.map fun port =>
    units (scheme ++ host ++ port))

/-- A path sample: its text. -/
def pathSample (literal : String) : Str := units literal

/--
Paths of each kind: accepted ones, and each way a text can leave the origin or
hold a character that the rule does not allow.
-/
def pathSamples : List Str :=
  ["/", "/home", "/a/b?x=1#f", "/signed-out?source=account", "/a//b", "/a?b?c", "/~a", "/a!$&'()*+,;=:@",
    "/caf%C3%A9", "/a?x=%5B1%5D", "/%41%6a", "/#", "/?", "//evil.example",
    -- Three slashes: a browser would leave the origin, and the rule refuses the second slash.
    "///evil.example", "/\\evil", "/a b", "", "home", "https://x.example/y", "/%zz", "/%4", "/%", "/a#b#c",
    "/a[b]", "/a?x=[1]", "/a#x=[1]", "/a{b}", "/a|b", "/a^b", "/a`b", "/a\"b", "/a<b>",
    -- The first character above a space.
    "/a!b"].map pathSample ++
  [[47, 233], [47, 97, 9, 98], [47, 97, 127], [47, 97, 63, 0x85], [47, 97, 63, 0xA0]]

/-- Scopes of each kind: valid ones, each part at its bounds, and each way a part can break the rule. -/
def scopeSamples : List ScopeText :=
  [⟨some (units "realm"), some (units "browser")⟩, ⟨none, some (units "browser")⟩,
    ⟨some (units "realm"), some []⟩, ⟨some (units "realm"), some (List.replicate 96 97)⟩,
    ⟨some (units "realm"), some (List.replicate 97 97)⟩, ⟨some (units "bad scope"), some (units "browser")⟩,
    ⟨some (units "a.b-c_D9"), some (units "browser")⟩,
    -- Each part at its shortest, and the realm at its longest and one past it.
    ⟨some (units "r"), some (units "browser")⟩, ⟨some (units "realm"), some (units "b")⟩,
    ⟨some (List.replicate 96 97), some (units "browser")⟩, ⟨some (List.replicate 97 97), some (units "browser")⟩,
    -- What the rows above have for one part only: an empty realm, a missing namespace, a
    -- namespace with a space, and the full stop, the last letters and the zero in each part.
    ⟨some [], some (units "browser")⟩, ⟨some (units "realm"), none⟩, ⟨some (units "realm"), some (units "bad scope")⟩,
    ⟨some (units "Zz.0"), some (units "browser")⟩, ⟨some (units "realm"), some (units "Zz.0")⟩]

/-- Two texts read as names by `parse`: the refusal of the first that fails, or whether the names are equal. -/
def sameNames (left right : Option Str) : Except SensitivePresentation.SensitiveError Bool := do
  let first ← parseName left
  let second ← parseName right
  pure (sameName first second)

def browserPolicy : Array String := Id.run do
  let mut out := #[]
  let tokenChars := List.replicate 40 97 ++ units "Z9_"
  for value in ([none, some [], some (List.replicate 42 97), some tokenChars, some (List.replicate 43 45),
      some (List.replicate 42 97 ++ [43]), some (List.replicate 42 97 ++ [61]),
      some (List.replicate 42 97 ++ [46]), some (List.replicate 44 97), some (List.replicate 42 97 ++ [32]),
      some (List.replicate 42 97 ++ [233]), some (List.replicate 42 97 ++ [10])] : List (Option Str)) do
    out := out.push (row ["token", nullable str value, bool (decide (IsToken value))])
  -- Every character in the first and in the last place of a token.
  for unit in everyCharacter do
    for value in ([unit :: List.replicate 42 97, List.replicate 42 97 ++ [unit]] : List Str) do
      out := out.push (row ["token", str value, bool (decide (IsToken (some value)))])
  for value in ([none, some [], some (units "a"), some (units "A"), some (units "1a"), some (units "a1"),
      some (97 :: List.replicate 63 122), some (97 :: List.replicate 64 122), some (units "a b"),
      some (units "a.b-c_d9"), some (units "aB"), some [233], some [97, 10], some (units "region")] :
      List (Option Str)) do
    out := out.push (row ["name", nullable str value, except sensitiveError str (parseName value)])
    out := out.push (row ["constructName", nullable str value, orThrows str (constructName value)])
  -- Every character as the whole name, as the first of two, after the first, and as the last of
  -- the longest name.
  for unit in everyCharacter do
    for value in ([[unit], [unit, 97], [97, unit], 97 :: List.replicate 62 122 ++ [unit]] : List Str) do
      out := out.push (row ["name", str value, except sensitiveError str (parseName (some value))])
      out := out.push (row ["constructName", str value, orThrows str (constructName (some value))])
  -- `equals` of two names that `parse` returned. Each name differs alone in its first and in its
  -- last character, so every character of either text decides a row.
  let sameRow (left right : Option Str) : String :=
    row ["sameName", nullable str left, nullable str right, except sensitiveError bool (sameNames left right)]
  for (left, right) in ([(units "ab", units "ab"), (units "ab", units "ac"), (units "ab", units "bb"),
      (units "a", units "ab"), (units "ab", units "a"), (units "ab", units "AB")] : List (Str × Str)) do
    out := out.push (sameRow (some left) (some right))
  out := out.push (sameRow none (some (units "ab")))
  out := out.push (sameRow (some (units "ab")) none)
  for unit in everyCharacter do
    for (left, right) in ([([unit, 98], units "ab"), ([97, unit], units "ab"), (units "ab", [unit, 98]),
        (units "ab", [97, unit])] : List (Str × Str)) do
      out := out.push (sameRow (some left) (some right))
  -- `equals` of the name `ab` for each kind of argument: a name of its kind (`name:` and its text),
  -- a missing reference, its own text, and the name `ab` of the other kind.
  for (cell, argument) in ([("name:" ++ str (units "ab"), .name (units "ab")),
      ("name:" ++ str (units "ac"), .name (units "ac")), ("null", .other), ("text", .other),
      ("otherKind", .other)] : List (String × NameArgument)) do
    out := out.push (row ["equalsAny", cell, bool (nameEqualsAny (units "ab") argument)])
  -- `BrowserOrigin.parse`, and the constructor as Java code calls it: each sample, each generated
  -- origin, and every character in the first and in the last place of each part of an origin.
  let originRow (text : Option Str) : Array String :=
    #[row ["origin", nullable str text, except originError originParts (BrowserOrigin.parse text)],
      row ["constructOrigin", nullable str text, orThrows originParts (BrowserOrigin.construct text)]]
  for sample in originSamples do
    out := out ++ originRow sample
  for text in generatedOrigins do
    out := out ++ originRow (some text)
  for unit in everyCharacter do
    for (front, back) in ([("", "ttps://a.example"), ("https://a.exampl", ""), ("https://", "pp.example"),
        ("https://ap", ".example"), ("https://a.", "xample"), ("https://1", ".2.3.4"), ("https://1.2.3.", ""),
        ("https://[", "::1]"), ("https://[1::", "]"), ("https://a.example:", "1"), ("https://a.example:1", "")] :
        List (String × String)) do
      out := out ++ originRow (some (units front ++ [unit] ++ units back))
  -- `allowedWith`: each accepted sample with and without secure cookies.
  for text in ([exactOrigin, secondOrigin, plainHttp, loopbackHttp, loopbackHttps,
      originSample "http://127.0.0.1:8080", originSample "http://[::1]:3000", originSample "https://[::1]",
      originSample "http://127.0.0.2", originSample "http://localhost.example", originSample "https://127.0.0.1"] :
      List OriginSample) do
    for secure in [true, false] do
      match BrowserOrigin.parse text with
      | .ok origin =>
        out := out.push (row ["allowedWith", nullable str text, bool secure, bool (decide (origin.AllowedWith secure))])
      | .error _ => pure ()
  -- `equals` of `https://app.example`: an origin (`origin:` and its text), a missing reference, its text.
  match BrowserOrigin.parse exactOrigin, BrowserOrigin.parse secondOrigin with
  | .ok first, .ok second =>
    for (cell, argument) in ([("origin:" ++ str (units "https://app.example"), .origin first),
        ("origin:" ++ str (units "https://app.example:8443"), .origin second), ("null", .other), ("text", .other)] :
        List (String × BrowserOrigin.Argument)) do
      out := out.push (row ["originEqualsAny", cell, bool (first.equalsAny argument)])
  | _, _ => pure ()
  -- `CookieName.parse` and its constructor: each sample, each length at its bounds, and every
  -- character in the first and in the last place.
  let cookieRow (value : Option Str) : Array String :=
    #[row ["cookieName", nullable str value,
        match CookieName.parse value with
        | some name => "ok:" ++ str name.text
        | none => "err:InvalidCookieName"],
      row ["constructCookieName", nullable str value, orThrows (fun name => str name.text) (CookieName.parse value)]]
  for value in ([none, some [], some (units "spoonbill_binding"), some (units "__Host-binding"),
      some (units "deviceId"), some (List.replicate 80 97), some (List.replicate 81 97), some (units "bad name"),
      some (units "a;b"), some (units "a=b"), some (units "a,b"), some (units "a.b"), some [233]] :
      List (Option Str)) do
    out := out ++ cookieRow value
  for unit in everyCharacter do
    for value in ([[unit], [unit, 120], [120, unit]] : List Str) do
      out := out ++ cookieRow (some value)
  -- `OriginRelativePath.parse` and its constructor: each sample, and every character in the first place,
  -- after the slash, in a query, in a fragment, and in each place of an escape.
  let pathRow (value : Option Str) : Array String :=
    #[row ["path", nullable str value,
        match RelativePath.parse value with
        | some path => "ok:" ++ str path.text
        | none => "err:InvalidLogoutRedirect"],
      row ["constructPath", nullable str value, orThrows (fun path => str path.text) (RelativePath.parse value)]]
  out := out ++ pathRow none
  for value in pathSamples do
    out := out ++ pathRow (some value)
  for unit in everyCharacter do
    for value in ([[unit], [unit, 97], [47, unit], [47, unit, 97], [47, 97, 63, unit], [47, 97, 35, unit],
        [47, 37, unit, 48], [47, 37, 48, unit], [47, 37, 52, 49, unit]] : List Str) do
      out := out ++ pathRow (some value)
  -- `equals` of two cookie names, and of two paths, that `parse` built: the refusal of a text that is
  -- none, or whether the two are equal. Each differs alone in its first and in its last character,
  -- so every character of either text decides a row.
  let sameRow (operation refusal : String) (parse : Option Str → Option Str) (left right : Str) : String :=
    row [operation, str left, str right,
      match parse (some left), parse (some right) with
      | some first, some second => "ok:" ++ bool (sameName first second)
      | _, _ => "err:" ++ refusal]
  let cookieText (value : Option Str) : Option Str := (CookieName.parse value).map (·.text)
  let pathText (value : Option Str) : Option Str := (RelativePath.parse value).map (·.text)
  for (left, right) in ([(units "ab", units "ab"), (units "ab", units "ac"), (units "a", units "ab"),
      (units "ab", units "AB")] : List (Str × Str)) do
    out := out.push (sameRow "cookieNameEquals" "InvalidCookieName" cookieText left right)
    out := out.push (sameRow "pathEquals" "InvalidLogoutRedirect" pathText (47 :: left) (47 :: right))
  for unit in everyCharacter do
    for (left, right) in ([([unit, 98], units "ab"), ([97, unit], units "ab"), (units "ab", [unit, 98]),
        (units "ab", [97, unit])] : List (Str × Str)) do
      out := out.push (sameRow "cookieNameEquals" "InvalidCookieName" cookieText left right)
    for (left, right) in ([([unit, 97, 98], units "/ab"), ([47, 97, unit], units "/ab"), (units "/ab", [unit, 97, 98]),
        (units "/ab", [47, 97, unit])] : List (Str × Str)) do
      out := out.push (sameRow "pathEquals" "InvalidLogoutRedirect" pathText left right)
  -- `equals` of the name `ab` and of the path `/ab` for each kind of argument: a value of its kind
  -- (`value:` and its text), a missing reference, and its own text.
  for (operation, own, other) in ([("cookieNameEqualsAny", units "ab", units "ac"),
      ("pathEqualsAny", units "/ab", units "/ac")] : List (String × Str × Str)) do
    for (cell, argument) in ([("value:" ++ str own, .name own), ("value:" ++ str other, .name other),
        ("null", .other), ("text", .other)] : List (String × NameArgument)) do
      out := out.push (row [operation, cell, bool (nameEqualsAny own argument)])
  -- `BrowserProviderScope.parse` and its constructor: each sample, and every character in the first
  -- and in the last place of each part.
  let scopeRow (scope : ScopeText) : Array String :=
    #[row ["scope", nullable str scope.realm, nullable str scope.cookieNamespace,
        match Scope.parse scope with
        | some made => "ok:" ++ str made.realm ++ "~" ++ str made.cookieNamespace
        | none => "err:InvalidScope"],
      row ["constructScope", nullable str scope.realm, nullable str scope.cookieNamespace,
        orThrows (fun made => str made.realm ++ "~" ++ str made.cookieNamespace) (Scope.parse scope)]]
  for scope in scopeSamples do
    out := out ++ scopeRow scope
  for unit in everyCharacter do
    for part in ([[unit, 120], [120, unit]] : List Str) do
      out := out ++ scopeRow ⟨some part, some (units "browser")⟩
      out := out ++ scopeRow ⟨some (units "realm"), some part⟩
  return out

end SpoonbillCore.Tables
