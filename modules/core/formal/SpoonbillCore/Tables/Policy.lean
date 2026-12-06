import SpoonbillCore.BrowserPolicy
import SpoonbillCore.Tables.Presentation
import SpoonbillCore.Tables.ViewKey

/-! # Tables of the browser policy, the configuration, and the name and token rules -/

namespace SpoonbillCore.Tables

open BrowserPolicy

def policyError : PolicyError → String
  | .cookieName => "CookieName"
  | .sameNames => "SameNames"
  | .deviceCookie => "DeviceCookie"
  | .hostPrefix => "HostPrefix"
  | .lifetime => "Lifetime"
  | .noOrigins => "NoOrigins"
  | .origin => "Origin"
  | .logoutRedirect => "LogoutRedirect"

def configurationError : ConfigurationError → String
  | .scope => "Scope"
  | .pendingOperations => "PendingOperations"
  | .warningPercent => "WarningPercent"
  | .policy rule => policyError rule

/-- The broken rules in order, comma-separated; `ok` when there is none. -/
def rules (broken : List String) : String := if broken.isEmpty then "ok" else ",".intercalate broken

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

def redirectSample (literal : String) (parsesRelative : Bool) : Redirect := { text := units literal, parsesRelative }

def redirectSamples : List Redirect :=
  [redirectSample "/" true, redirectSample "/home" true, redirectSample "/a/b?x=1#f" true,
    redirectSample "//evil.example" false,
    -- Three slashes: the JDK reads no authority here, yet a browser would leave the origin.
    redirectSample "///evil.example" true, redirectSample "/\\evil" false, redirectSample "/a b" false,
    redirectSample "" true, redirectSample "home" true, redirectSample "https://x.example/y" false,
    redirectSample "/%zz" false, { text := [47, 233], parsesRelative := true },
    -- The first character above a space.
    redirectSample "/a!b" true,
    { text := [47, 97, 9, 98], parsesRelative := false }]

/-- A set of origins: `null` when it is missing, else `[` and its texts separated by `|`. -/
def originSet (set : Option (List OriginSample)) : String :=
  match set with
  | none => "null"
  | some samples => "[" ++ "|".intercalate (samples.map fun sample => nullable str sample)

def scopeText (scope : ScopeText) : String := s!"{nullable str scope.realm}~{nullable str scope.cookieNamespace}"

/--
The `create` row and the `construct` row of one configuration. A success says
whether the settings came back as they were given. The constructor, as the
case-class mirror calls it, refuses what `create` refuses.
-/
def configurationRows (scope : Option ScopeText) (bindingName sessionName : Option Str)
    (origins : Option (List OriginSample)) (secure : Bool) (maxAge : Int) (redirect : Option Redirect)
    (pending percent : Int) : Array String :=
  let configuration : Configuration :=
    { scope, allowedOrigins := origins, bindingCookieName := bindingName,
      sessionCookieName := sessionName, secureCookies := secure, cookieMaxAgeSeconds := maxAge,
      maxPendingOperations := pending, logoutRedirect := redirect, capacityWarningPercent := percent }
  let cells : List String :=
    [nullable scopeText scope, nullable str bindingName, nullable str sessionName, originSet origins,
      bool secure, long maxAge, nullable (fun value => str value.text) redirect, long pending, long percent]
  #[row (["create"] ++ cells ++
      [match configuration.create with
        | .ok made => if made = configuration then "ok" else "changed"
        | .error broken => "err:" ++ ",".intercalate (broken.map configurationError)]),
    row (["construct"] ++ cells ++
      [match configuration.create with
        | .ok made => if made = configuration then "ok:same" else "ok:changed"
        | .error _ => "throws"])]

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
  for redirect in redirectSamples do
    out := out.push (row ["redirect", str redirect.text, bool redirect.parsesRelative])
  let bindingNames : List (Option Str) :=
    [some (units "spoonbill_binding"), none, some [], some (List.replicate 80 97), some (List.replicate 81 97),
      some (units "bad name"), some (units "deviceId"), some (units "__Host-binding"),
      some (units "spoonbill_session")]
  let sessionNames : List (Option Str) :=
    [some (units "spoonbill_session"), none, some (units "deviceId"), some (units "__Host-session"),
      some (units "a;b")]
  let originSets : List (Option (List OriginSample)) :=
    [some [exactOrigin], none, some [], some [exactOrigin, secondOrigin], some [exactOrigin, plainHttp],
      some [loopbackHttp], some [loopbackHttp, loopbackHttps], some [plainHttp, loopbackHttp],
      some [exactOrigin, missingOrigin], some [unparsed], some [withPath], some [upperScheme]]
  let redirects : List (RawOption Redirect) :=
    [.some (some (redirectSample "/" true)), .null, .none, .some none,
      .some (some (redirectSample "//evil.example" false)), .some (some (redirectSample "/home" true)),
      .some (some (redirectSample "home" true)), .some (some (redirectSample "/a b" false)),
      .some (some (redirectSample "/\\evil" false))]
  for bindingName in bindingNames do
    for sessionName in sessionNames do
      for origins in originSets do
        for secure in [true, false] do
          for maxAge in ([3600, 0, 31536000, 31536001] : List Int) do
            for redirect in redirects do
              let policy : Policy :=
                { bindingCookieName := bindingName, sessionCookieName := sessionName,
                  allowedOrigins := origins,
                  secureCookies := secure, cookieMaxAgeSeconds := maxAge, logoutRedirect := redirect }
              out := out.push (row ["errors", nullable str bindingName, nullable str sessionName,
                originSet origins, bool secure, long maxAge, rawOption (fun value => str value.text) redirect,
                rules (policy.errors.map policyError)])
  -- Each origin on its own, and each redirect on its own, with every other setting valid:
  -- a rule that reads one part of the parsed text decides these rows alone.
  for sample in originSamples do
    for secure in [true, false] do
      let policy : Policy :=
        { bindingCookieName := some (units "spoonbill_binding"),
          sessionCookieName := some (units "spoonbill_session"), allowedOrigins := some [sample],
          secureCookies := secure, cookieMaxAgeSeconds := 3600,
          logoutRedirect := .some (some (redirectSample "/" true)) }
      out := out.push (row ["errors", str (units "spoonbill_binding"), str (units "spoonbill_session"),
        originSet (some [sample]), bool secure, long 3600, rawOption (fun value => str value.text)
          (.some (some (redirectSample "/" true))), rules (policy.errors.map policyError)])
  for redirect in redirectSamples do
    let policy : Policy :=
      { bindingCookieName := some (units "spoonbill_binding"),
        sessionCookieName := some (units "spoonbill_session"), allowedOrigins := some [exactOrigin],
        secureCookies := true, cookieMaxAgeSeconds := 3600, logoutRedirect := .some (some redirect) }
    out := out.push (row ["errors", str (units "spoonbill_binding"), str (units "spoonbill_session"),
      originSet (some [exactOrigin]), bool true, long 3600,
      rawOption (fun value => str value.text) (.some (some redirect)), rules (policy.errors.map policyError)])
  -- The first of two origins alone: beside the same second origin, one that the rule refuses.
  for origins in ([[exactOrigin, secondOrigin], [plainHttp, secondOrigin]] : List (List OriginSample)) do
    let policy : Policy :=
      { bindingCookieName := some (units "spoonbill_binding"),
        sessionCookieName := some (units "spoonbill_session"), allowedOrigins := some origins,
        secureCookies := true, cookieMaxAgeSeconds := 3600,
        logoutRedirect := .some (some (redirectSample "/" true)) }
    out := out.push (row ["errors", str (units "spoonbill_binding"), str (units "spoonbill_session"),
      originSet (some origins), bool true, long 3600, rawOption (fun value => str value.text)
        (.some (some (redirectSample "/" true))), rules (policy.errors.map policyError)])
  -- Each lifetime and each cookie name at its bounds, with every other setting valid.
  let standardBinding : Option Str := some (units "spoonbill_binding")
  let standardSession : Option Str := some (units "spoonbill_session")
  let alone (bindingName sessionName : Option Str) (maxAge : Int) : String :=
    let policy : Policy :=
      { bindingCookieName := bindingName, sessionCookieName := sessionName,
        allowedOrigins := some [exactOrigin], secureCookies := true, cookieMaxAgeSeconds := maxAge,
        logoutRedirect := .some (some (redirectSample "/" true)) }
    row ["errors", nullable str bindingName, nullable str sessionName, originSet (some [exactOrigin]),
      bool true, long maxAge, rawOption (fun value => str value.text) (.some (some (redirectSample "/" true))),
      rules (policy.errors.map policyError)]
  for maxAge in ([1, 0, -1, 31536000, 31536001] : List Int) do
    out := out.push (alone standardBinding standardSession maxAge)
  for name in ([some (units "b"), some (List.replicate 80 97), some (List.replicate 81 97)] :
      List (Option Str)) do
    out := out.push (alone name standardSession 3600)
    out := out.push (alone standardBinding name 3600)
  -- Every character in the first and in the last place of each cookie name. A cookie header
  -- separates on `;`, `=`, `,` and the space, and no name may hold one of them.
  for unit in everyCharacter do
    for name in ([[unit, 120], [120, unit]] : List Str) do
      out := out.push (alone (some name) standardSession 3600)
      out := out.push (alone standardBinding (some name) 3600)
  let scopes : List (Option ScopeText) :=
    [some ⟨some (units "realm"), some (units "browser")⟩, none, some ⟨none, some (units "browser")⟩,
      some ⟨some (units "realm"), some []⟩, some ⟨some (units "realm"), some (List.replicate 96 97)⟩,
      some ⟨some (units "realm"), some (List.replicate 97 97)⟩,
      some ⟨some (units "bad scope"), some (units "browser")⟩,
      some ⟨some (units "a.b-c_D9"), some (units "browser")⟩,
      -- Each part at its shortest, and the realm at its longest and one past it.
      some ⟨some (units "r"), some (units "browser")⟩, some ⟨some (units "realm"), some (units "b")⟩,
      some ⟨some (List.replicate 96 97), some (units "browser")⟩,
      some ⟨some (List.replicate 97 97), some (units "browser")⟩,
      -- What the rows above have for one part only: an empty realm, a missing namespace, a
      -- namespace with a space, and the full stop, the last letters and the zero in each part.
      some ⟨some [], some (units "browser")⟩, some ⟨some (units "realm"), none⟩,
      some ⟨some (units "realm"), some (units "bad scope")⟩,
      some ⟨some (units "Zz.0"), some (units "browser")⟩, some ⟨some (units "realm"), some (units "Zz.0")⟩]
  let settings : List (Option Str × Option (List OriginSample) × Option Redirect) :=
    [(some (units "spoonbill_binding"), some [exactOrigin], some (redirectSample "/" true)),
      (some (units "deviceId"), some [exactOrigin], some (redirectSample "/" true)),
      (some (units "spoonbill_binding"), none, some (redirectSample "/" true)),
      (some (units "spoonbill_binding"), some [exactOrigin], none)]
  for scope in scopes do
    for pending in ([256, 0, -1, 1] : List Int) do
      for percent in ([80, 0, 1, 99, 100, -1] : List Int) do
        for (bindingName, origins, redirect) in settings do
          out := out ++ configurationRows scope bindingName standardSession origins true 3600 redirect pending percent
  -- Every character in the first and in the last place of each part of a scope, and of each
  -- cookie name as the factory and the constructor take it.
  let standardScope : Option ScopeText := some ⟨some (units "realm"), some (units "browser")⟩
  for unit in everyCharacter do
    for part in ([[unit, 120], [120, unit]] : List Str) do
      for scope in ([⟨some part, some (units "browser")⟩, ⟨some (units "realm"), some part⟩] : List ScopeText) do
        out := out ++ configurationRows (some scope) standardBinding standardSession (some [exactOrigin]) true
          3600 (some (redirectSample "/" true)) 256 80
      out := out ++ configurationRows standardScope (some part) standardSession (some [exactOrigin]) true
        3600 (some (redirectSample "/" true)) 256 80
      out := out ++ configurationRows standardScope standardBinding (some part) (some [exactOrigin]) true
        3600 (some (redirectSample "/" true)) 256 80
  -- One setting alone. Each row differs from the standard configuration in one setting of the
  -- policy, and that one breaks a rule: a factory that took the standard value in its place
  -- would accept the row. The origins differ as one set, and as each of two origins.
  let standardRedirect : Option Redirect := some (redirectSample "/" true)
  for origins in ([[plainHttp], [exactOrigin, secondOrigin], [plainHttp, secondOrigin],
      [exactOrigin, plainHttp]] : List (List OriginSample)) do
    out := out ++ configurationRows standardScope standardBinding standardSession (some origins) true 3600
      standardRedirect 256 80
  out := out ++ configurationRows standardScope standardBinding standardSession (some [exactOrigin]) false 3600
    standardRedirect 256 80
  out := out ++ configurationRows standardScope standardBinding standardSession (some [exactOrigin]) true 0
    standardRedirect 256 80
  out := out ++ configurationRows standardScope standardBinding standardSession (some [exactOrigin]) true 3600
    (some (redirectSample "//evil.example" false)) 256 80
  -- Valid settings in which every value differs from its default and from the other values. A
  -- factory that replaced one of them, or took one for another, would return other settings than
  -- it was given. The cookies are secure, then not secure on a loopback origin.
  let ownScope : Option ScopeText := some ⟨some (units "tenant"), some (units "portal")⟩
  for (secure, origins, maxAge) in ([(true, some [exactOrigin, secondOrigin], 60),
      (false, some [loopbackHttp], 31536000), (true, some [secondOrigin], 1)] :
      List (Bool × Option (List OriginSample) × Int)) do
    out := out ++ configurationRows ownScope (some (units "bind_cookie")) (some (units "sess_cookie")) origins
      secure maxAge (some (redirectSample "/home" true)) 7 42
  -- And one broken rule of the policy at a time, seen through the factory.
  out := out ++ configurationRows ownScope standardBinding standardSession (some [exactOrigin]) true 0
    (some (redirectSample "/" true)) 256 80
  out := out ++ configurationRows ownScope standardBinding standardBinding (some [exactOrigin]) true 3600
    (some (redirectSample "/" true)) 256 80
  out := out ++ configurationRows ownScope standardBinding standardSession (some [plainHttp]) false 3600
    (some (redirectSample "/" true)) 256 80
  return out

end SpoonbillCore.Tables
