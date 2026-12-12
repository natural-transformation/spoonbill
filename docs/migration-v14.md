# Migrating to Spoonbill 14.0

Upgrade all Spoonbill artifacts together to `14.0.1` and recompile the
application and its adapters. If you already use 14.0.0, see the
[14.0.1 patch notes](../CHANGELOG.md#1401--2026-12-12), including the
correction for custom ZIO errors. Deployments on 12.x first follow
the [13.0.0 changelog](../CHANGELOG.md#1300--2026-12-03): `spoonbill-pekko`
moves to Pekko 2. Deployments older than 12 apply the
[12.0 migration guide](migration-v12.md) first.

## Missing values in core records

`HostPrincipal`, `BrowserChallenge`, `BrowserPersistenceLimits`,
`BrowserPersistenceUsage` and `Sha256Digest.ofUtf8` now refuse a missing
(`null`) value with `IllegalArgumentException`, the exception of the core's
other checks. `BrowserOwnedViewPage` prints a fixed text. Code that builds
these records from valid values needs no change.

| 13.x behaviour | 14.0 behaviour | What to change |
| --- | --- | --- |
| `HostPrincipal` with a `null` subject threw `NullPointerException` | `IllegalArgumentException` | Nothing, unless code caught `NullPointerException`. |
| `HostPrincipal` with a `null` expiry was built, and its stamp held `null` | `IllegalArgumentException` | Give every principal an expiry. |
| `BrowserChallenge` with a `null` subject or reference threw `NullPointerException` | `IllegalArgumentException` | Nothing, unless code caught `NullPointerException`. |
| `BrowserPersistenceLimits(retention = null)` was built | `IllegalArgumentException` | Pass a `BrowserRetentionPolicy`, or leave the default. |
| `BrowserPersistenceUsage` with `null` limits was built, and `warnings` threw `NullPointerException` | `IllegalArgumentException` when the usage is built | A provider reports its usage with the limits it enforces. |
| `Sha256Digest.ofUtf8(null)` threw `NullPointerException` | `IllegalArgumentException` | Nothing, unless code caught `NullPointerException`. |
| `BrowserOwnedViewPage.toString` printed the number of views | It prints `BrowserOwnedViewPage(<redacted>)` | Read `views.size` where a log needs the count. |

## Stored challenges

A provider that reads a challenge from storage can use
`BrowserChallenge.reconstitute(subject, credentialVersion, policyVersion, reference)`.
It returns `None` where the constructor throws, so a refused row becomes a
storage error without catching an exception. `JdbcBrowserPersistence` uses it
for the challenge columns of a ceremony row.

## Region ids and purposes

`RegionId` and `Purpose` in `spoonbill.core.sensitive` are now final classes
instead of opaque types over `String`. Their constructor checks the rule of
`parse`, so neither a cast nor Java code can make a name that `parse` refuses,
such as an empty one or one with a line break. Scala code that builds names
with `parse` and reads `value` compiles unchanged.

| 13.x behaviour | 14.0 behaviour | What to change |
| --- | --- | --- |
| A cast such as `"text".asInstanceOf[RegionId]` made a name of any text | The cast throws `ClassCastException` | Build names with `RegionId.parse` and `Purpose.parse`. |
| Java code passed a `String` where a name was expected | Java code passes a `RegionId` or a `Purpose`; the constructor throws `IllegalArgumentException` for a name that `parse` refuses | Build names with `parse`. |
| `value` was an extension method | `value` is a member, `value()` from Java | Nothing in Scala. |
| A name was a `String` at run time, so it equalled its text, and a region id equalled a purpose with the same text | A name equals only a name of its own kind with the same text | Compare `value` with a text. |
| A name printed its text | Unchanged: `toString` is the name | Nothing. |
| A name in a state that Java serialization writes, in development mode or by `StateStorage.fromRepository`, was a `String` | It is serializable as its class, and is checked again when it is read back: a stream with a name that `parse` refuses throws `InvalidObjectException` | Nothing. |
| A state that 13.x wrote with Java serialization could hold a name, or name a class that mentions one | 14.0 does not read a state that holds one back as it was written, and 13.x cannot read one that 14.0 wrote. A state that holds none can fail too. See [States that 13.x stored](#states-that-13x-stored) | Remove such states when you upgrade. That section says when and where. |

The compiler points out a comparison of a name with a text: Scala 3 refuses
`region == "recovery"`, as it refused it for the opaque types of 13.x. It
does not point out every comparison whose answer changes. These compile:
`Option(region) == Some("recovery")`, `List(region).contains("recovery")`,
`region.equals("recovery")`, a comparison through `Any`, and one in Java. In
13.x they answered `true` for a region id with the text `recovery`; in 14.0
they answer `false`. `region == purpose` compiles too: in 13.x it answered
`true` when the two texts matched, and in 14.0 it answers `false`. Search
for such comparisons and compare `value` with the text:
`region.value == "recovery"`.

A name given where any value is taken is no text either. The value of
`access.property(element).set("value", purpose)` went to the page as a
quoted text in 13.x; in 14.0 it goes without quotes. The page cannot read
that message: on a WebSocket the property is not set, and on long polling
the page reloads. A name that reads as a JSON value, `true`, `false` or
`null`, sets the property to that value instead. Pass the text:
`purpose.value`.

## The browser slot holds its reservation

A `BrowserSlot` now keeps the ceremony, the successor session and the fixed
completion deadline of the replacement that reserved it. Before, it kept the
ceremony ID alone and read the successor and the deadline from the reservation
that a provider presented at activation. So a second reservation prepared from
the same admitted ceremony could activate its own successor. Now only the
reserved successor activates, before the reserved deadline.

| 13.x | 14.0 | What to change |
| --- | --- | --- |
| `BrowserSlot(generation, current, replacement: Option[CeremonyId])` | `BrowserSlot(generation, state: BrowserSlotState)`: `Anonymous`, `Active(sessionId)` or `Reserved(predecessor, SlotReservation(ceremonyId, successorSessionId, expiresAt))`. `current`, `replacement` and the new `reservation` read it back. | Code that reads `current` and `replacement` keeps working. |
| `BrowserSlot.reconstitute(generation, current, replacement: Option[CeremonyId])` | `BrowserSlot.reconstitute(generation, current, reservation: Option[SlotReservation])`. `SlotReservation.reconstitute` returns `None` for a stored row with a missing value. | A provider that stores a slot as a generation, a session and a ceremony ID also reads the successor and the deadline of the pending replacement when it rebuilds the slot. |
| `activateReplacement` with the fields of a row took the deadline and was `private[spoonbill]` | `activateReplacement(ceremonyId, expectedGeneration, predecessor, successor, now)` is public and reads the deadline from the slot | Drop the deadline argument. |
| `BrowserReplacementReservation.recover(scope, bindingKey, generation, currentSessionId, pendingAttempt, …)` | `recover(scope, bindingKey, slot, …)` | Pass the binding's slot. |
| A late presentation that named another ceremony, generation, predecessor or successor, or reached a slot without a reservation, was `Expired` | `Denied`: the slot checks what it holds before it reads its deadline | Nothing, unless code tells the two apart. |
| The deadline was read from the presented reservation | The reservation that `activateReplacement` receives must equal the held one, deadline included | Store the deadline at the precision that `prepare` received it, or truncate it before `prepare`. `JdbcBrowserPersistence` truncates it to microseconds, the precision of its column. |

## Allowed origins are written as a browser sends them

`BrowserPolicy` (so `BrowserConfiguration` and `AuthenticationCompletionConfig`,
see [the browser policy](#one-browser-policy-for-the-configuration-and-the-completion-transport))
reads each allowed origin with the new `BrowserOrigin.parse`, a parser of the
core's own, in place of `java.net.URI`. A request is allowed when its `Origin` header equals an
allowed origin as a text, so an origin is accepted only in the one form a
browser sends: `https://` or `http://`, the host, and a port only when it is
not the default. `BrowserOrigin` states the rule; its parts are `scheme`,
`host` and `port`, and `allowedWith(secureCookies)` says whether a
configuration may allow it.

| 13.x | 14.0 | What to change |
| --- | --- | --- |
| `https://app.example:`, `https://app.example:0443`, `https://app.example:443`, `http://localhost:80` were accepted | refused: a browser never sends an empty, padded or default port | Write `https://app.example`, `http://localhost`. |
| `https://APP.EXAMPLE` was accepted | refused: a browser sends the host in lower case | Write the host in lower case. |
| `https://app.example.` was accepted | refused on purpose, though a browser sends it: it would be another origin than `https://app.example` and lock that site out | Write the host without the last full stop. |
| An IPv4 address in another form (`https://0127.0.0.1`, `https://2130706433`) or an IPv6 address not in its shortest form (`https://[0:0:0:0:0:0:0:1]`, `https://[::01]`, `https://[2001:DB8::1]`) was accepted | refused: a browser sends the dotted-quad form and the shortest IPv6 form | Write the address as a browser sends it: four decimal octets without leading zeros (`https://127.0.0.1`) and the shortest IPv6 form (`https://[::1]`). |
| A label of 64 or more characters, or a host of 254 or more, was accepted | refused on purpose, though a browser sends it: no DNS name is that long | Use labels of at most 63 characters and hosts of at most 253. |
| A host whose last label starts with a digit and is no number (`https://host.3com`) was refused by `java.net.URI` | accepted, as a browser sends it | Nothing. |
| The configuration error said "Origins must be exact HTTPS origins; insecure mode is loopback only" | "Origins must be exact HTTPS origins, written as a browser sends them; insecure mode is loopback only" | Update code that matches the message. |

Check every place that an allowed origin comes from. An application that takes
it from another setting, such as the base URL of its links, with `java.net.URI`
keeps a default port and the case of the host: a base URL of
`https://APP.example:443/start` gave an origin that 13.x accepted, and with
which 14.0 does not start.

A label that starts with `xn--` is checked as ASCII only: its Punycode is not
decoded. Write an internationalized domain name in Punycode
(`https://xn--bcher-kva.example`); a text with other characters is refused.

## Host stamps, ceremony ids and capacity records check themselves

`HostPrincipalStamp` and `CeremonyId` check their own values now, as the other
records of the core do, and each has `reconstitute` for values read back from
storage: it returns `None` where the constructor throws. `HostPrincipal` holds
its stamp. `BrowserPersistenceUsage` refuses a negative count, and
`BrowserCapacityWarning` names its capacity with `BrowserCapacityResource`.

| 13.x | 14.0 | What to change |
| --- | --- | --- |
| `HostPrincipalStamp` with a missing or empty subject, one of more than 256 characters, a negative version or a missing expiry was built | `IllegalArgumentException` | Read a stored stamp with `HostPrincipalStamp.reconstitute`, and treat `None` as a storage error. |
| `CeremonyId(null)` was built | `IllegalArgumentException` | Read a stored id with `CeremonyId.reconstitute`. |
| `HostPrincipal` held `subject`, `securityVersion`, `policyVersion` and `expiresAt` as fields | It holds `stamp: HostPrincipalStamp`; the four are accessors, and `HostPrincipal(value, subject, securityVersion, policyVersion, expiresAt)` still builds one | A pattern `HostPrincipal(value, subject, ...)` becomes `HostPrincipal(value, stamp)`; `principal.copy(subject = s)` becomes `principal.copy(stamp = principal.stamp.copy(subject = s))`. |
| `BrowserPersistenceUsage` with a negative count was built | `IllegalArgumentException`, for `activeViews` too | Report counts of zero or more. |
| `BrowserCapacityWarning.resource` was a `String` such as `"retainedBindings"` | It is a `BrowserCapacityResource`, whose `toString` is that text, so log lines and metric names keep it | Compare with `BrowserCapacityResource.RetainedBindings`. The compiler refuses a comparison with the text, such as `warning.resource == "retainedBindings"`, but not every such comparison: `Option(warning.resource) == Some("retainedBindings")` compiles and is always `false`. `BrowserCapacityResource.valueOf` reads the case name, `"RetainedBindings"`, not the printed one. |
| `BrowserCapacityWarning` with a negative use, or a limit of zero or less, was built | `IllegalArgumentException` | Nothing: `warnings` builds valid warnings only. |
| `JdbcBrowserPersistence` answered a stored replacement stamp with a value that the core refuses as `Denied`, read a NULL successor version as version 0, and rolled the transaction back for an expiry text that is missing or no instant | A storage failure, as for the other stored values that the core refuses | Nothing. |

## One browser policy for the configuration and the completion transport

The cookie names, the allowed origins, the cookie setting and lifetime, and
the logout redirect make up a `BrowserPolicy`. `BrowserConfiguration` holds
one, with its scope and its two limits, and so does
`AuthenticationCompletionConfig`: both check the same rules, once, where the
policy is built. A cookie name is a `CookieName`, a logout redirect an
`OriginRelativePath`, and `BrowserProviderScope` checks its realm and cookie
namespace itself. Each factory reports typed errors: `BrowserPolicyError` and
`BrowserConfigurationError`, whose `message` is the text that 13.x reported.
`BrowserPolicyValidation` is gone.

The rule on a logout redirect reads characters, no longer what
`java.net.URI` parsed. It accepts what 13.x accepted, except for characters
beyond ASCII and for brackets in a query or a fragment.

| 13.x | 14.0 | What to change |
| --- | --- | --- |
| `BrowserConfiguration.create(scope, origins, bindingCookieName = …, …)` returned `Either[Vector[String], BrowserConfiguration]` | `BrowserConfiguration.parse(realm, cookieNamespace, origins, bindingCookieName = …, …)` takes the same settings, with the scope as its two texts, and returns `Either[Vector[BrowserConfigurationError], BrowserConfiguration]`. `BrowserConfiguration.create(scope, policy, maxPendingOperations, capacityWarningPercent)` takes a scope and a policy that are built already | Call `parse` with `scope.realm` and `scope.cookieNamespace`. Read an error's text with `message`, as in `errors.map(_.message).mkString("; ")`: `errors.mkString("; ")` still compiles, and gives names such as `Policy(InvalidOrigin)`. |
| `configuration.bindingCookieName`, `sessionCookieName`, `allowedOrigins`, `secureCookies`, `cookieMaxAgeSeconds` and `logoutRedirect` were fields of the configuration, as texts | They are fields of `configuration.policy`: two `CookieName`s, a `Set[BrowserOrigin]`, and an `Option[OriginRelativePath]` that a configuration always fills | Read `configuration.policy.bindingCookieName.value`, and so on. |
| `AuthenticationCompletionConfig(bindingCookieName, sessionCookieName, allowedOrigins, secureCookies, cookieMaxAgeSeconds, deliver, logout, logoutRedirect = None, replacement = None)` checked the settings in its constructor | `AuthenticationCompletionConfig(policy, deliver, logout, replacement = None)` | Build the policy with `BrowserPolicy.parse(bindingCookieName, sessionCookieName, allowedOrigins, secureCookies, cookieMaxAgeSeconds, logoutRedirect)`, and handle its errors. |
| `BrowserPolicyValidation.token(value)` | `BrowserPolicy.validToken(value)` | Rename the call. |
| `BrowserProviderScope` with a missing part, or one that is not 1 to 96 characters of `[A-Za-z0-9_.-]`, was built, and `create` reported it | `IllegalArgumentException`; `BrowserProviderScope.parse(realm, cookieNamespace)` returns `InvalidScope` instead | Build a scope from untrusted texts with `parse`. |
| A logout redirect such as `/café` or `/search?q=[1]` was accepted | `InvalidLogoutRedirect` | Escape the characters: `/caf%C3%A9`, `/search?q=%5B1%5D`. |
| An `Origin` header was compared with the allowed origins as texts by the transports | `BrowserPolicy.allowsOrigin(header)` compares it with the texts of the policy's origins, the same rule | Nothing. |
| A state that Java serialization writes could hold a `BrowserConfiguration` or an `AuthenticationCompletionConfig` | The write throws `NotSerializableException`. See [States that 13.x stored](#states-that-13x-stored) | Keep them out of the state. That section says what to keep instead. |

To change one setting of a configuration `c`, build it again:

- For `maxPendingOperations`, call
  `BrowserConfiguration.create(c.scope, c.policy, newLimit, c.capacityWarningPercent)`.
- For a setting of the policy, such as a cookie name, the cookie lifetime, an
  origin or the logout redirect, build `newPolicy` with `BrowserPolicy.create`
  from the new value and the other fields of `c.policy`. Then call
  `BrowserConfiguration.create(c.scope, newPolicy, c.maxPendingOperations, c.capacityWarningPercent)`.

Always give both limits: a limit that you leave out goes back to its default.

The compiler points out each field that moved to the policy, and it refuses
a comparison of a value with a text, such as
`policy.bindingCookieName == "spoonbill_binding"` or
`policy.allowedOrigins == Set("https://app.example")`. It does not point out
every such comparison: `policy.logoutRedirect == Some("/")` and
`policy.bindingCookieName.equals("spoonbill_binding")` compile and are always
`false`, because a `CookieName`, an `OriginRelativePath` and a
`BrowserOrigin` equal only a value of their own type. Compare `value` with
the text: `policy.bindingCookieName.value == "spoonbill_binding"`,
`policy.logoutRedirect.map(_.value) == Some("/")`.

## Device ids, session ids and view keys

`DeviceId`, `SessionId` and `ViewKey` in `spoonbill.core.security` are now
final classes instead of opaque types over `String`. The constructor of an id
checks the rule of `fromString`, and a key is built from two ids, so neither a
cast nor Java code can make an id or a key that `fromString` or `parse`
refuses. Scala code that builds ids with `fromString` or `Qsid.of`, builds keys
with `ViewKey(deviceId, sessionId)` or `ViewKey.parse`, and reads `value`,
compiles unchanged. The text of a key, the session id in the page and the
device cookie stay the same.

| 13.x behaviour | 14.0 behaviour | What to change |
| --- | --- | --- |
| A cast such as `"text".asInstanceOf[DeviceId]` made an id or a key of any text | The cast throws `ClassCastException` | Build ids with `DeviceId.fromString`, `SessionId.fromString` or `Qsid.of`, and keys with `ViewKey(deviceId, sessionId)` or `ViewKey.parse`. |
| Java code passed a `String` where an id or a key was expected, and `ViewKey.apply`, the `Qsid` constructor, `ViewFence` and `ViewOwnership` read it again | Java code passes a `DeviceId`, a `SessionId` or a `ViewKey`. The constructor of an id throws `IllegalArgumentException` for a text that `fromString` refuses, and the four refuse only a missing value | Build ids with `fromString`. |
| Code compiled against 13.x passed and received the ids and keys as `String`s, in `Qsid`, `StateStorage`, `PresentationStore` and `IdGenerator` among others | It passes and receives the classes | Recompile. |
| `value` was an extension method | `value` is a member, `value()` from Java | Nothing in Scala. |
| An id was a `String` at run time, so it equalled its text, and a device id equalled a session id with the same text | An id or a key equals only one of its own kind with the same text | Compare `value` with a text. |
| An id or a key printed its text | Unchanged: `toString` is the text | Nothing. |
| An id or a key in a state that Java serialization writes, in development mode or by `StateStorage.fromRepository`, was a `String` | It is serializable as its class, and is checked again when it is read back: a stream with a text that `fromString` or `parse` refuses throws `InvalidObjectException` | Nothing. |
| A state that 13.x wrote with Java serialization could hold an id, a key or a `Qsid`, or name a class that mentions one | 14.0 does not read a state that holds one back as it was written, and 13.x cannot read one that 14.0 wrote. A state that holds none can fail too. See [States that 13.x stored](#states-that-13x-stored) | Remove such states when you upgrade. That section says when and where. |

The compiler points out a comparison of an id with a text: Scala 3 refuses
`deviceId == "device"`, as it refused it for the opaque types of 13.x. It does
not point out every comparison whose answer changes. These compile:
`deviceId == sessionId`, `Option(deviceId) == Some("device")`,
`List(deviceId).contains("device")`, `deviceId.equals("device")`, a
comparison through `Any`, one in Java, and a lookup of an id in a collection
of texts: `contains` or `remove` of a `java.util.Set[String]`, `get`,
`containsKey` or `remove` of a `java.util.Map[String, _]`, which all take any
object, and `contains` of a `List[String]`. In 13.x they answered `true` when
the texts matched; in 14.0 they answer `false`, and the lookup finds nothing.
Compare and look up the text: `deviceId.value == "device"`,
`sessions.contains(sessionId.value)`.

An id given where any value is taken is no text either. The value of
`access.property(element).set("value", sessionId)` went to the page as a
quoted text in 13.x; in 14.0 it goes without quotes. The page cannot read
that message: on a WebSocket the property is not set, and on long polling
the page reloads. An id that reads as a JSON value, such as `12345`, `1e5`
or `true`, sets the property to that value instead. Pass the text:
`sessionId.value`.

## States that 13.x stored

This is about states written with Java serialization
(`spoonbill.state.javaSerialization`): by `StateStorage.fromRepository`, by a
storage of your own, or in development mode.

Java serialization ties a stored state to the classes that its stream names.
An id, a key, a region id or a purpose is a `String` in a stream of 13.x and
a class in a stream of 14.0.

- A state that **holds** an id, a key, a `Qsid`, a region id or a purpose does
  not read back in 14.0 as it was written, and 13.x cannot read one that 14.0
  wrote.
- A state that holds none **can fail too**, when a class that its stream names
  has one of them in a field, in a method or in a function. The stream
  names the classes of the state and of its parts. For a function that the
  state holds, it names the class in which the function was written.
- A state that holds a **record of browser authentication whose stored form
  14.0 changed** reads as no state: in 14.0 when 13.x wrote it, and in 13.x
  when 14.0 wrote it. There are nine such records, two of which 14.0 cannot
  write at all: `AuthenticationCompletionConfig`, `BrowserCapacityWarning`,
  `BrowserChallenge`, `BrowserConfiguration`, `BrowserProviderScope`,
  `BrowserSlot`, `CeremonyId`, `HostPrincipal` and `HostPrincipalStamp`. One
  can be inside another value: a `BrowserContinuation` holds a `CeremonyId`,
  and a `BrowserOwnedView` a `BrowserProviderScope`. A
  `BrowserRetentionPolicy` or a `BrowserPersistenceLimits` still reads back as
  it was written.
- 14.0 **cannot write** a state that holds a `BrowserConfiguration` or an
  `AuthenticationCompletionConfig`: the write throws
  `NotSerializableException`. Both hold a `BrowserPolicy`, whose
  `BrowserOrigin`, `CookieName` and `OriginRelativePath` values are not
  serializable. Removing the stored states is not enough: 14.0 cannot write
  the new ones either. Keep all these values out of the state. If the state
  needs a setting, keep its text, number or flag, and build the value again
  with `BrowserConfiguration.parse` or `BrowserPolicy.parse`.

How a state with an id, a key or a name fails depends on the classes that its
stream names. For example, with a `DeviceId`; the other ids, the key and the
names fail in the same ways:

- **No state.** `javaSerialization` answers no state where the serial version
  of a class changed, and where a field of a class with a fixed
  `@SerialVersionUID` cannot hold the value that the stream has for it, such
  as a text where the field is a `DeviceId` now. That is so for `Qsid`, for a
  class without `@SerialVersionUID` that has a field of type `DeviceId` or a
  public method that takes or returns an id, and for a field of type
  `DeviceId` in a class with a fixed `@SerialVersionUID`. A page without
  session access control whose top-level state reads as no state is told to
  reload when it connects, as one whose state is missing, and starts from a
  fresh state. A component whose own state reads as no state starts from its
  initial state, without a reload.
- **An exception when the state is read.** A function of an id, such as the
  ordering of a `TreeSet[DeviceId]`, can throw `InvalidObjectException`.
- **A text where the id was.** An id in a `List`, an `Option` or a `Map` reads
  back as its text. Code that then uses it as an id, such as reading `value`,
  throws `ClassCastException`. A comparison or a lookup answers `false` or
  finds nothing.

A state with several such parts, or with one of them and one of the nine
records, can end in any of these ways. 13.x, reading a state that 14.0 wrote
and that holds one, answers no state or throws.

When you upgrade:

1. Stop every 13.x server. A server that still runs writes the states of its
   open pages again.
2. Remove the states that hold an id, a key, a `Qsid`, a region id, a purpose
   or one of the nine records listed above, or that may name a class with one
   of the first five, wherever they are kept: the entries of the repository
   behind `StateStorage.fromRepository` or of your own storage, and in
   development mode the files under `target/spoonbill/sessions`, or under
   `sessions` in the directory that `spoonbill.dev.directory` names.

   Repair or remove as well the states that hold a value that 14.0 reads back
   but refuses to build: a `BrowserPersistenceUsage` with a negative count or
   without limits, or a `BrowserPersistenceLimits` without a retention policy.
   Reading a state back does not run the checks of these two records, so such
   a value can fail later, when it is used. Spoonbill itself builds none.

   If you are not sure which states those are, remove every state that 13.x
   stored with Java serialization.
3. Start 14.0.

If 14.0 has already run on such states, stop it and remove what it stored
since then as well: a state that 14.0 read and wrote back keeps the texts it
read. To go back to 13.x, stop the 14.0 servers and remove such states that
14.0 stored, before 13.x starts. Do not let 13.x and 14.0 servers share such
states.

## The heartbeat limit is at least 2

A page counts its heartbeats that have no reply yet; on long polling, one
whose request failed is not counted. At each `heartbeatInterval` it adds one:
below `heartbeatLimit` it sends that heartbeat, and at the limit it reloads
instead (a long-polling page polls again first). With a limit of 1 the page
reached the limit at its first interval, so it never sent a heartbeat: a
WebSocket page reloaded then, and a long-polling page polled again and
reloaded at the next interval. A limit of 0 or less was no limit on the page,
while the server still answered each heartbeat. 14.0 refuses such limits.

| 13.x | 14.0 | What to change |
| --- | --- | --- |
| `SpoonbillServiceConfig` took any `heartbeatLimit = Some(n)` | A limit below 2 throws `IllegalArgumentException` when the configuration is built | Use `Some(2)`, the default, or more. For what 0 or less did, use a large limit such as `Some(Int.MaxValue)`. `None` is no limit as well, but the server then does not answer heartbeats, so a long-polling page whose link came back hides its connection-lost notice only when a frame, or the end of `longPollingWait`, answers its poll. |
