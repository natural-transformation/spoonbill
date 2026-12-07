import SpoonbillCore.BrowserPolicy.Configuration
import SpoonbillCore.Tables.Policy

/-!
# Tables of the browser policy and the configuration

The rows of `BrowserPolicy.parse`, `create` and the constructor, and of
`BrowserConfiguration.parse`, `create` and the constructor.
-/

namespace SpoonbillCore.Tables

open BrowserPolicy

/-- The names of `BrowserPolicyError`. -/
def policyError : PolicyError → String
  | .cookieName => "InvalidCookieName"
  | .sameNames => "DuplicateCookieNames"
  | .deviceCookie => "ReservedDeviceCookieName"
  | .hostPrefix => "HostPrefixRequiresSecure"
  | .lifetime => "InvalidCookieLifetime"
  | .noOrigins => "MissingOrigins"
  | .origin => "InvalidOrigin"
  | .logoutRedirect => "InvalidLogoutRedirect"

/-- The names of `BrowserConfigurationError`, as Scala prints them. -/
def configurationError : ConfigurationError → String
  | .scope => "InvalidScope"
  | .pendingOperations => "NonPositivePendingOperations"
  | .warningPercent => "InvalidCapacityWarningPercent"
  | .missingPolicy => "MissingPolicy"
  | .missingRedirect => "MissingLogoutRedirect"
  | .policy rule => "Policy(" ++ policyError rule ++ ")"

/-- The broken rules in order, comma-separated. -/
def rules (broken : List String) : String := ",".intercalate broken

/-- A set of origin texts: `null` when it is missing, else `[` and its texts separated by `|`. -/
def originSet (set : Option (List OriginSample)) : String :=
  match set with
  | none => "null"
  | some samples => "[" ++ "|".intercalate (samples.map fun sample => nullable str sample)

/-- A set of origins as `create` takes them, written as their texts. -/
def typedOrigins (set : Option (List (Option PolicyOrigin))) : String :=
  originSet (set.map fun origins => origins.map fun origin => origin.map (·.origin.text))

/-- The redirect of a policy as a text option. -/
def redirectText : RawOption RelativePath → RawOption Str
  | .null => .null
  | .none => .none
  | .some value => .some (value.map (·.text))

/-- The six cells of a policy's values, as `create` takes them. -/
def settingsCells (settings : Settings) : List String :=
  [nullable str settings.bindingText, nullable str settings.sessionText, typedOrigins settings.allowedOrigins,
    bool settings.secureCookies, long settings.cookieMaxAgeSeconds,
    rawOption str (redirectText settings.logoutRedirect)]

/-- A policy in one cell: its six values separated by `~`, which no text holds. -/
def policyCell (settings : Settings) : String := "~".intercalate (settingsCells settings)

/-- A scope in one cell: its two parts separated by `~`. -/
def scopeCell (scope : Scope) : String := str scope.realm ++ "~" ++ str scope.cookieNamespace

/-- Whether the values of a policy are the texts that `parse` was given. -/
def keptTexts (policy : Policy) (settings : Settings) : Bool :=
  settings.bindingText = policy.bindingCookieName && settings.sessionText = policy.sessionCookieName &&
    settings.origins.map (·.map (·.origin.text)) = policy.origins && settings.secureCookies = policy.secureCookies &&
    settings.cookieMaxAgeSeconds = policy.cookieMaxAgeSeconds &&
    redirectText settings.logoutRedirect = policy.logoutRedirect

/-- The rows of `BrowserPolicy.parse` for these texts. -/
def policyParseRow (policy : Policy) : String :=
  row ["policyParse", nullable str policy.bindingCookieName, nullable str policy.sessionCookieName,
    originSet policy.allowedOrigins, bool policy.secureCookies, long policy.cookieMaxAgeSeconds,
    rawOption str policy.logoutRedirect,
    match policy.parse with
    | .ok made => if keptTexts policy made.settings then "ok" else "changed"
    | .error broken => "err:" ++ rules (broken.map policyError)]

/-- The values of these texts as `create` takes them: a text that its type refuses is missing. -/
def typedSettings (policy : Policy) : Settings :=
  { bindingCookieName := CookieName.parse policy.bindingCookieName,
    sessionCookieName := CookieName.parse policy.sessionCookieName,
    allowedOrigins := policy.allowedOrigins.map fun origins => origins.map PolicyOrigin.parse,
    secureCookies := policy.secureCookies, cookieMaxAgeSeconds := policy.cookieMaxAgeSeconds,
    logoutRedirect :=
      match policy.logoutRedirect with
      | .null => .null
      | .none => .none
      | .some value => .some (RelativePath.parse value) }

/--
The `create` row and the `construct` row of a policy's values. A success says
whether the policy holds the values it was given. The constructor, as the
case-class mirror calls it, refuses what `create` refuses.
-/
def policyCreateRows (settings : Settings) : Array String :=
  #[row (["policyCreate"] ++ settingsCells settings ++
      [match settings.create with
        | .ok made => if made.settings = settings then "ok" else "changed"
        | .error broken => "err:" ++ rules (broken.map policyError)]),
    row (["policyConstruct"] ++ settingsCells settings ++
      [match settings.create with
        | .ok made => if made.settings = settings then "ok:same" else "ok:changed"
        | .error _ => "throws"])]

/-- The `parse` row of a configuration's texts. A success says whether it holds what it was given. -/
def configurationParseRow (configuration : ConfigurationText) : String :=
  row ["configurationParse", nullable str configuration.scope.realm, nullable str configuration.scope.cookieNamespace,
    originSet configuration.allowedOrigins, nullable str configuration.bindingCookieName,
    nullable str configuration.sessionCookieName, bool configuration.secureCookies,
    long configuration.cookieMaxAgeSeconds, long configuration.maxPendingOperations,
    nullable str configuration.logoutRedirect, long configuration.capacityWarningPercent,
    match configuration.parse with
    | .ok made =>
      let kept := made.scope.map (fun scope => (scope.realm, scope.cookieNamespace)) =
          (match configuration.scope.realm, configuration.scope.cookieNamespace with
            | some realm, some cookieNamespace => some (realm, cookieNamespace)
            | _, _ => none) &&
        made.policy.map (fun policy => keptTexts configuration.policy policy.settings) = some true &&
        made.maxPendingOperations = configuration.maxPendingOperations &&
        made.capacityWarningPercent = configuration.capacityWarningPercent
      if kept then "ok" else "changed"
    | .error broken => "err:" ++ rules (broken.map configurationError)]

/-- The `create` row and the `construct` row of a configuration's values. -/
def configurationCreateRows (configuration : Configuration) : Array String :=
  let cells : List String :=
    [nullable scopeCell configuration.scope, nullable (fun policy => policyCell policy.settings) configuration.policy,
      long configuration.maxPendingOperations, long configuration.capacityWarningPercent]
  #[row (["configurationCreate"] ++ cells ++
      [match configuration.create with
        | .ok made => if made = configuration then "ok" else "changed"
        | .error broken => "err:" ++ rules (broken.map configurationError)]),
    row (["configurationConstruct"] ++ cells ++
      [match configuration.create with
        | .ok made => if made = configuration then "ok:same" else "ok:changed"
        | .error _ => "throws"])]

def browserConfiguration : Array String := Id.run do
  let mut out := #[]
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
  let root : RawOption Str := .some (some [47])
  let redirects : List (RawOption Str) :=
    [root, .null, .none, .some none, .some (some (units "//evil.example")), .some (some (units "/home")),
      .some (some (units "home")), .some (some (units "/a b")), .some (some (units "/\\evil")),
      .some (some (units "/café")), .some (some (units "/a?x=[1]"))]
  let policyOf (bindingName sessionName : Option Str) (origins : Option (List OriginSample)) (secure : Bool)
      (maxAge : Int) (redirect : RawOption Str) : Policy :=
    { bindingCookieName := bindingName, sessionCookieName := sessionName, allowedOrigins := origins,
      secureCookies := secure, cookieMaxAgeSeconds := maxAge, logoutRedirect := redirect }
  -- `parse`: every combination of the samples.
  for bindingName in bindingNames do
    for sessionName in sessionNames do
      for origins in originSets do
        for secure in [true, false] do
          for maxAge in ([3600, 0, 31536000, 31536001] : List Int) do
            for redirect in redirects do
              out := out.push (policyParseRow (policyOf bindingName sessionName origins secure maxAge redirect))
  let standardBinding : Option Str := some (units "spoonbill_binding")
  let standardSession : Option Str := some (units "spoonbill_session")
  -- Each origin on its own, and each redirect on its own, with every other setting valid:
  -- a rule that reads one part of the parsed text decides these rows alone.
  for sample in originSamples do
    for secure in [true, false] do
      out := out.push (policyParseRow (policyOf standardBinding standardSession (some [sample]) secure 3600 root))
  for path in pathSamples do
    out := out.push
      (policyParseRow (policyOf standardBinding standardSession (some [exactOrigin]) true 3600 (.some (some path))))
  -- The first of two origins alone: beside the same second origin, one that the rule refuses.
  for origins in ([[exactOrigin, secondOrigin], [plainHttp, secondOrigin]] : List (List OriginSample)) do
    out := out.push (policyParseRow (policyOf standardBinding standardSession (some origins) true 3600 root))
  -- Each lifetime and each cookie name at its bounds, with every other setting valid.
  for maxAge in ([1, 0, -1, 31536000, 31536001] : List Int) do
    out := out.push (policyParseRow (policyOf standardBinding standardSession (some [exactOrigin]) true maxAge root))
  for name in ([some (units "b"), some (List.replicate 80 97), some (List.replicate 81 97)] :
      List (Option Str)) do
    out := out.push (policyParseRow (policyOf name standardSession (some [exactOrigin]) true 3600 root))
    out := out.push (policyParseRow (policyOf standardBinding name (some [exactOrigin]) true 3600 root))
  -- Every character in the first and in the last place of each cookie name. A cookie header
  -- separates on `;`, `=`, `,` and the space, and no name may hold one of them.
  for unit in everyCharacter do
    for name in ([[unit, 120], [120, unit]] : List Str) do
      out := out.push (policyParseRow (policyOf (some name) standardSession (some [exactOrigin]) true 3600 root))
      out := out.push (policyParseRow (policyOf standardBinding (some name) (some [exactOrigin]) true 3600 root))
  -- Every character in the first and in the last place of the redirect.
  for unit in everyCharacter do
    for path in ([[unit, 97], [47, unit]] : List Str) do
      out := out.push
        (policyParseRow (policyOf standardBinding standardSession (some [exactOrigin]) true 3600 (.some (some path))))
  -- Valid texts in which every value differs from its default and from the other values. A
  -- factory that replaced one of them, or took one for another, would return other values.
  for (secure, origins, maxAge) in ([(true, some [exactOrigin, secondOrigin], 60),
      (false, some [loopbackHttp], 31536000), (true, some [secondOrigin], 1)] :
      List (Bool × Option (List OriginSample) × Int)) do
    for redirect in ([.some (some (units "/home")), .none] : List (RawOption Str)) do
      out := out.push
        (policyParseRow (policyOf (some (units "bind_cookie")) (some (units "sess_cookie")) origins secure maxAge redirect))
  -- `create` and the constructor: the values of the samples, where a text that its type refuses
  -- is a missing value.
  let typedBindings : List (Option Str) :=
    [standardBinding, none, some (List.replicate 80 97), some (units "deviceId"), some (units "__Host-binding"),
      standardSession]
  let typedSessions : List (Option Str) :=
    [standardSession, none, some (units "deviceId"), some (units "__Host-session")]
  let typedOriginSets : List (Option (List OriginSample)) :=
    [some [exactOrigin], none, some [], some [exactOrigin, secondOrigin], some [exactOrigin, plainHttp],
      some [loopbackHttp], some [loopbackHttp, loopbackHttps], some [plainHttp, loopbackHttp],
      some [exactOrigin, missingOrigin], some [plainHttp, secondOrigin]]
  let typedRedirects : List (RawOption Str) :=
    [root, .null, .none, .some none, .some (some (units "/home"))]
  for bindingName in typedBindings do
    for sessionName in typedSessions do
      for origins in typedOriginSets do
        for secure in [true, false] do
          for maxAge in ([3600, 0, 31536000, 31536001] : List Int) do
            for redirect in typedRedirects do
              out := out ++ policyCreateRows (typedSettings (policyOf bindingName sessionName origins secure maxAge redirect))
  for (secure, origins, maxAge) in ([(true, some [exactOrigin, secondOrigin], 60),
      (false, some [loopbackHttp], 31536000), (true, some [secondOrigin], 1)] :
      List (Bool × Option (List OriginSample) × Int)) do
    out := out ++ policyCreateRows
      (typedSettings (policyOf (some (units "bind_cookie")) (some (units "sess_cookie")) origins secure maxAge
        (.some (some (units "/home")))))
  -- `BrowserConfiguration.parse`: each scope, each limit and each setting of the policy that
  -- breaks a rule, then every character in each part of a scope.
  let configurationOf (scope : ScopeText) (bindingName : Option Str) (origins : Option (List OriginSample))
      (redirect : Option Str) (pending percent : Int) : ConfigurationText :=
    { scope, allowedOrigins := origins, bindingCookieName := bindingName, sessionCookieName := standardSession,
      secureCookies := true, cookieMaxAgeSeconds := 3600, maxPendingOperations := pending,
      logoutRedirect := redirect, capacityWarningPercent := percent }
  let settings : List (Option Str × Option (List OriginSample) × Option Str) :=
    [(standardBinding, some [exactOrigin], some [47]), (some (units "deviceId"), some [exactOrigin], some [47]),
      (standardBinding, none, some [47]), (standardBinding, some [exactOrigin], none),
      (standardBinding, some [exactOrigin], some (units "//evil.example"))]
  for scope in scopeSamples do
    for pending in ([256, 0, -1, 1] : List Int) do
      for percent in ([80, 0, 1, 99, 100, -1] : List Int) do
        for (bindingName, origins, redirect) in settings do
          out := out.push (configurationParseRow (configurationOf scope bindingName origins redirect pending percent))
  let standardScope : ScopeText := ⟨some (units "realm"), some (units "browser")⟩
  for unit in everyCharacter do
    for part in ([[unit, 120], [120, unit]] : List Str) do
      for scope in ([⟨some part, some (units "browser")⟩, ⟨some (units "realm"), some part⟩] : List ScopeText) do
        out := out.push
          (configurationParseRow (configurationOf scope standardBinding (some [exactOrigin]) (some [47]) 256 80))
  -- One setting alone. Each row differs from the standard texts in one setting of the policy,
  -- and that one breaks a rule: a factory that took the standard value in its place would
  -- accept the row. The origins differ as one set, and as each of two origins.
  let standardText : ConfigurationText := configurationOf standardScope standardBinding (some [exactOrigin]) (some [47]) 256 80
  for origins in ([[plainHttp], [exactOrigin, secondOrigin], [plainHttp, secondOrigin],
      [exactOrigin, plainHttp]] : List (List OriginSample)) do
    out := out.push (configurationParseRow { standardText with allowedOrigins := some origins })
  out := out.push (configurationParseRow { standardText with secureCookies := false })
  out := out.push (configurationParseRow { standardText with cookieMaxAgeSeconds := 0 })
  for name in ([some (units "deviceId"), standardBinding, some (units "a;b")] : List (Option Str)) do
    out := out.push (configurationParseRow { standardText with sessionCookieName := name })
  for unit in everyCharacter do
    for text in ([[unit, 120], [120, unit]] : List Str) do
      out := out.push (configurationParseRow { standardText with bindingCookieName := some text })
      out := out.push (configurationParseRow { standardText with sessionCookieName := some text })
    for path in ([[unit, 97], [47, unit]] : List Str) do
      out := out.push (configurationParseRow { standardText with logoutRedirect := some path })
  -- Valid texts in which every value differs from its default and from the other values.
  let ownScope : ScopeText := ⟨some (units "tenant"), some (units "portal")⟩
  for (secure, origins, maxAge) in ([(true, some [exactOrigin, secondOrigin], 60),
      (false, some [loopbackHttp], 31536000), (true, some [secondOrigin], 1)] :
      List (Bool × Option (List OriginSample) × Int)) do
    out := out.push (configurationParseRow
      { scope := ownScope, allowedOrigins := origins, bindingCookieName := some (units "bind_cookie"),
        sessionCookieName := some (units "sess_cookie"), secureCookies := secure, cookieMaxAgeSeconds := maxAge,
        maxPendingOperations := 7, logoutRedirect := some (units "/home"), capacityWarningPercent := 42 })
  -- `BrowserConfiguration.create` and the constructor: each scope and each policy, present or
  -- missing, with each limit. The policies are ones that `parse` built.
  let parsed (policy : Policy) : Option PolicyValue :=
    match policy.parse with
    | .ok made => some made
    | .error _ => none
  let policies : List (Option PolicyValue) :=
    [parsed (policyOf standardBinding standardSession (some [exactOrigin]) true 3600 root),
      parsed (policyOf standardBinding standardSession (some [exactOrigin]) true 3600 .none), none,
      parsed (policyOf (some (units "bind_cookie")) (some (units "sess_cookie")) (some [loopbackHttp]) false 60
        (.some (some (units "/home"))))]
  let scopes : List (Option Scope) :=
    [Scope.parse standardScope, none, Scope.parse ownScope]
  -- `allowsOrigin`: each header against policies of one and of two origins, with secure cookies
  -- and the standard names, lifetime and redirect: it reads only the origins. Then every
  -- character in the first and in the last place of a header.
  let allowsRow (origins : List OriginSample) (header : Option Str) : Array String :=
    match parsed (policyOf standardBinding standardSession (some origins) true 3600 root) with
    | some held =>
      #[row ["allowsOrigin", originSet (some origins), nullable str header, bool (held.settings.allowsOrigin header)]]
    | none => #[]
  for origins in ([[exactOrigin], [secondOrigin], [exactOrigin, secondOrigin], [secondOrigin, exactOrigin],
      [loopbackHttps, secondOrigin], [exactOrigin, loopbackHttps]] : List (List OriginSample)) do
    for header in originSamples do
      out := out ++ allowsRow origins header
  for unit in everyCharacter do
    for header in ([[unit] ++ units "ttps://app.example", units "https://app.exampl" ++ [unit]] : List Str) do
      out := out ++ allowsRow [exactOrigin] (some header)
  for scope in scopes do
    for policy in policies do
      for pending in ([256, 0, -1, 1, 7] : List Int) do
        for percent in ([80, 0, 1, 99, 100, -1, 42] : List Int) do
          out := out ++ configurationCreateRows
            { scope, policy, maxPendingOperations := pending, capacityWarningPercent := percent }
  return out

end SpoonbillCore.Tables
