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

def uriText (uri : Uri) : String :=
  "/".intercalate
    [match uri.scheme with
      | .https => "https"
      | .http => "http"
      | .other => "other",
      match uri.host with
      | none => "none"
      | some .loopback => "loopback"
      | some .other => "other",
      bool uri.userInfo, bool uri.pathEmpty, bool uri.query, bool uri.fragment, long uri.port]

/-- An origin text and the parts that `java.net.URI` reads of it; `none` when it refuses the text. -/
structure OriginSample where
  text : Option Str
  uri : Option Uri

def plainUri (scheme : Scheme) (host : Option HostKind) (port : Int) : Uri :=
  { scheme, host, userInfo := false, pathEmpty := true, query := false, fragment := false, port }

def originSample (literal : String) (uri : Option Uri) : OriginSample := { text := some (units literal), uri }

def exactOrigin : OriginSample := originSample "https://app.example" (some (plainUri .https (some .other) (-1)))

def secondOrigin : OriginSample :=
  originSample "https://app.example:443" (some (plainUri .https (some .other) 443))

def plainHttp : OriginSample := originSample "http://app.example" (some (plainUri .http (some .other) (-1)))

def loopbackHttp : OriginSample := originSample "http://localhost" (some (plainUri .http (some .loopback) (-1)))

def loopbackHttps : OriginSample :=
  originSample "https://localhost" (some (plainUri .https (some .loopback) (-1)))

def withPath : OriginSample :=
  originSample "https://app.example/" (some { plainUri .https (some .other) (-1) with pathEmpty := false })

def upperScheme : OriginSample := originSample "HTTPS://app.example" (some (plainUri .other (some .other) (-1)))

def unparsed : OriginSample := originSample "https://exa mple" none

def missingOrigin : OriginSample := { text := none, uri := none }

def originSamples : List OriginSample :=
  [exactOrigin, secondOrigin, plainHttp, loopbackHttp, loopbackHttps, withPath, upperScheme, unparsed,
    missingOrigin,
    originSample "https://app.example:65535" (some (plainUri .https (some .other) 65535)),
    originSample "https://app.example:65536" (some (plainUri .https (some .other) 65536)),
    originSample "https://app.example:0" (some (plainUri .https (some .other) 0)),
    originSample "https://app.example:1" (some (plainUri .https (some .other) 1)),
    originSample "http://127.0.0.1:8080" (some (plainUri .http (some .loopback) 8080)),
    originSample "http://[::1]:3000" (some (plainUri .http (some .loopback) 3000)),
    originSample "https://app.example/x" (some { plainUri .https (some .other) (-1) with pathEmpty := false }),
    originSample "https://app.example?x=1" (some { plainUri .https (some .other) (-1) with query := true }),
    originSample "https://app.example#f" (some { plainUri .https (some .other) (-1) with fragment := true }),
    originSample "https://user@app.example" (some { plainUri .https (some .other) (-1) with userInfo := true }),
    originSample "ftp://app.example" (some (plainUri .other (some .other) (-1))),
    -- A loopback host with a scheme that is neither `http` nor `https`: refused also without secure cookies.
    originSample "ftp://localhost" (some (plainUri .other (some .loopback) (-1))),
    originSample "app.example" (some { plainUri .other none (-1) with pathEmpty := false }),
    originSample "https:///x" (some { plainUri .https none (-1) with pathEmpty := false }),
    originSample "http://LOCALHOST" (some (plainUri .http (some .other) (-1))),
    originSample "https://ex_ample.test" (some (plainUri .https none (-1))),
    originSample "" (some (plainUri .other none (-1))),
    originSample "mailto:a@b.example" (some (plainUri .other none (-1))),
    -- Texts that are not the form a browser sends, and that the rule accepts all the same: an
    -- empty port, a port with a leading zero, a host in capitals, a host with a last full stop.
    -- `java.net.URI` reads no port, the port 443, and the host as it is written.
    originSample "https://app.example:" (some (plainUri .https (some .other) (-1))),
    originSample "https://app.example:0443" (some (plainUri .https (some .other) 443)),
    originSample "https://APP.EXAMPLE" (some (plainUri .https (some .other) (-1))),
    originSample "https://app.example." (some (plainUri .https (some .other) (-1))),
    originSample "http://localhost:" (some (plainUri .http (some .loopback) (-1)))]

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
  | some samples => "[" ++ "|".intercalate (samples.map fun sample => nullable str sample.text)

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
    { scope, allowedOrigins := origins.map fun samples => samples.map (·.uri), bindingCookieName := bindingName,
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
  for sample in originSamples do
    out := out.push (row ["uri", nullable str sample.text, found uriText sample.uri])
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
                  allowedOrigins := origins.map fun samples => samples.map (·.uri),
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
          sessionCookieName := some (units "spoonbill_session"), allowedOrigins := some [sample.uri],
          secureCookies := secure, cookieMaxAgeSeconds := 3600,
          logoutRedirect := .some (some (redirectSample "/" true)) }
      out := out.push (row ["errors", str (units "spoonbill_binding"), str (units "spoonbill_session"),
        originSet (some [sample]), bool secure, long 3600, rawOption (fun value => str value.text)
          (.some (some (redirectSample "/" true))), rules (policy.errors.map policyError)])
  for redirect in redirectSamples do
    let policy : Policy :=
      { bindingCookieName := some (units "spoonbill_binding"),
        sessionCookieName := some (units "spoonbill_session"), allowedOrigins := some [exactOrigin.uri],
        secureCookies := true, cookieMaxAgeSeconds := 3600, logoutRedirect := .some (some redirect) }
    out := out.push (row ["errors", str (units "spoonbill_binding"), str (units "spoonbill_session"),
      originSet (some [exactOrigin]), bool true, long 3600,
      rawOption (fun value => str value.text) (.some (some redirect)), rules (policy.errors.map policyError)])
  -- The first of two origins alone: beside the same second origin, one that the rule refuses.
  for origins in ([[exactOrigin, secondOrigin], [plainHttp, secondOrigin]] : List (List OriginSample)) do
    let policy : Policy :=
      { bindingCookieName := some (units "spoonbill_binding"),
        sessionCookieName := some (units "spoonbill_session"), allowedOrigins := some (origins.map (·.uri)),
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
        allowedOrigins := some [exactOrigin.uri], secureCookies := true, cookieMaxAgeSeconds := maxAge,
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
