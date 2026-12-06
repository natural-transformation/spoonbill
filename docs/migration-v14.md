# Migrating to Spoonbill 14.0

Status: in development. This guide grows with each change of the 14.0.0
train. The release version will be `14.0.0`. Upgrade all Spoonbill artifacts
together and recompile the application and its adapters. Deployments on
12.x first follow the [13.0.0 changelog](../CHANGELOG.md#1300--2026-12-03):
`spoonbill-pekko` moves to Pekko 2. Deployments older than 12 apply the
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

The compiler does not point out the change of equality. Without
`-language:strictEquality`, Scala 3 accepts `region == "recovery"` both
before and after, and the answer changes from `true` to `false`. Search for
such comparisons and write `region.value == "recovery"`.
