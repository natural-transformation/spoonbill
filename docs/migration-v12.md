# Migrating to Spoonbill 12.0

Upgrade all Spoonbill artifacts together and recompile the application and its
adapters. The preview builds use `12.0.0-SNAPSHOT`. For deployments older
than 11, apply the [11.x migration guide](migration-v11.md) and its prerequisites first.

## Packages and value types

| 11.x usage | 12.0 migration |
| --- | --- |
| Pure types imported from `spoonbill.auth`, `security` or `sensitive` | Import their counterparts from `spoonbill.core.auth`, `spoonbill.core.security` or `spoonbill.core.sensitive`. Runtime coordinators, secret types and ports retain runtime packages. |
| HTTP sockets under `spoonbill.effect.io` | Import them from `spoonbill.http.io`. File I/O stays in `spoonbill.effect.io`. |
| Standalone `SpoonbillApp`, `buildServer` | Import `spoonbill.standalone.SpoonbillApp` and `spoonbill.standalone.buildServer`. The fs2 and scodec extensions live in packages `spoonbill.fs2` and `spoonbill.scodec`. |
| Raw device/session strings or a UUID-based view fence | Validate with `DeviceId.fromString` and `SessionId.fromString`. Use `Qsid.of` for known-valid literals. Build a `ViewFence` with its `ViewKey`, owner and epoch. Update custom ID generators. |
| Raw SHA-256 bytes, `RequestDigest` or JDBC `Digest256` | Use `spoonbill.core.security.Sha256Digest.fromBytes` at the storage boundary. It validates the 32-byte width. |
| Construct a browser configuration and then inspect `errors` | Handle `BrowserConfiguration.create(...)` when building the service. It reports all invalid settings before startup. |
| Raw binding strings and session tokens | Use `spoonbill.server.BrowserBindingSecret.fromString` and `BrowserSessionToken.fromString` at cookie ingress. Update provider decorators and completion callbacks to accept the corresponding types. |
| Construct records directly from stored rows | Use the validating `reconstitute` factories on `BrowserCeremonyRecord`, `BrowserSlot`, `ViewOwnership`, `BrowserReplacementReservation` and `OperationAuthorization`. Handle a refused row as a storage error. |

Replace the removed in-memory security-store traits with the relevant browser
persistence or operation-authorization API. `GrantDefinition` and
`InvocationStatus` live in `spoonbill.core.security`. The changelog lists
the removed methods, optional-argument changes and new failure cases.
[12.0 changelog](../CHANGELOG.md#unreleased)

## Service configuration

Select a single `sessionMode` in `SpoonbillServiceConfig`.

| Application | Configuration and lifetime |
| --- | --- |
| Ordinary state storage | `SessionMode.Legacy()` allocates a store for each service. Pass `SessionMode.Legacy(Some(store))` for a host-supplied store. |
| Custom guard | `SessionMode.CustomGuard(access, completion, bootstrapStorage)` takes optional completion settings and storage. The service removes acquired bootstrap state during teardown and retries a failed removal before restoration. The host closes its external resources. |
| Browser authentication | Build `BrowserAuthentication` with the desired reporter and set `sessionMode = SessionMode.BrowserAuth(browser.bundle())`. The bundle installs access control, completion and the coordinator's presentation store together. The host closes the coordinator, including if startup fails. |

Remove the separate `stateStorage`, `sessionAccessControl`,
`authenticationCompletion` and `browserSecurityInstallation` arguments.
Keep WebSockets enabled and compression disabled for guarded sessions. Use the
public-action overloads of `begin`, `resume` and `recover` for sign-in and the
replacement operations for an authenticated change. Handle `AlreadyActive` in
exhaustive matches. Optional callback and transport arguments now take
`Some(value)` or `None`. [Session modes](../modules/spoonbill/src/main/scala/spoonbill/server/SessionMode.scala)

## Providers and JDBC ownership

Pass one `JdbcOwnershipMode` to `JdbcBrowserPersistence`. Choose the mode
that matches the host resolution protocol and the number of active owners.

| Configuration | Mode |
| --- | --- |
| One owner | `Exclusive(host)` |
| One owner with concurrent checks | `Exclusive(host, Some(checks))` |
| Shared views with ordinary host resolution | `Shared(host)` |
| Shared views with held resolution | `SharedHeld(heldHost)` |
| Shared views with held resolution and concurrent checks | `SharedHeld(heldHost, Some(checks))` |

An 11.x shared host that implemented `JdbcHeldHostSessions` automatically
used its held resolution hook. Select `SharedHeld` explicitly to preserve
the hook, idle refresh and clock-checkpoint behavior. Keep the reserved clock
source for concurrent checks. Use `JdbcBrowserPersistence.transact` for
protected host writes, `projectedSnapshots` for inline recovery, and
`snapshotReferences` for reference-backed recovery. Migrate direct calls
to the retired v3 session and snapshot engines to those provider APIs.

An external provider must implement `BrowserPersistence.replacement`.
Return `None` if it only supports ordinary authentication. For replacement,
return a `BrowserReplacementCapability` whose operations honor the wrapper's
policy. Preserve transaction ownership in `prepare` and `prepareReplacement`:
a host rejection aborts the transaction and an unknown commit outcome requires
reconciliation. Use the shared `spoonbill.security.CredentialVault` and run the
published `spoonbill-auth-testkit` laws against the adapter.
[External provider example](../misc/auth-provider-consumer/README.md)

## PostgreSQL browser authentication

12.0 uses PostgreSQL schema V8. A fresh database can use
`JdbcBrowserPersistence.initialize(connection)`. For an existing installation,
use the migration files in the application schema with its migration role.
All realms and namespaces in the schema upgrade together.

1. Drain and stop every old reader, writer and retention or payload-cleanup
   worker. Preserve the vault keys, host session store, payload store, and
   browser retention and clock metadata.
2. Bring pre-V7 installations up to V7 using the missing files, in order, from
   [the PostgreSQL migration directory](../modules/security-jdbc/src/main/resources/spoonbill/migrations/postgresql/).
   In particular, V4/V5 deployments need the V6 migration file to add activity
   columns to existing tables. Follow the [V6 enrollment and V7 reference procedures](request-admission-lifecycle.md#postgresql-v6-migration-restart-and-rollback).
3. Apply [V8__normalize_browser_auth_columns.sql](../modules/security-jdbc/src/main/resources/spoonbill/migrations/postgresql/V8__normalize_browser_auth_columns.sql)
   once, with the application's schema first on the search path.
   For example, from a source checkout with the migration connection selected:

   ```sh
   psql -X -v ON_ERROR_STOP=1 -f modules/security-jdbc/src/main/resources/spoonbill/migrations/postgresql/V8__normalize_browser_auth_columns.sql
   ```

4. Start 12.0 with the same realm, namespace, host, vault and payload adapter.
   Resume requests and maintenance after checking a surviving authenticated view
   and reading its stored projection.

V8 locks the affected tables and validates every stored `view_id` before its
first change. The old encoding is `<device length>:<device><session>`. The new
encoding uses a comma. The length must be canonical decimal, the device must
contain 1–128 characters, and the session must contain 1–60. Both accept ASCII
letters, digits and `._~-`. The session cannot be `.` or `..`.
The migration preserves the immediate snapshot-to-view foreign key throughout
the rewrite. It also renames `cookie_namespace` to `namespace` and `attempt` to
`completion_id` on the affected tables. Allow room for the temporary copy of
view rows and PostgreSQL's normal row and index updates during the drain.

**If preflight refuses a key**, the error gives the realm, namespace, table,
stored key and failed rule. PostgreSQL rolls back the statement, so the 11.x
deployment can resume with both schema and data intact. Look up the exact
`(realm, cookie_namespace, view_id)` in `spoonbill_browser_view`,
`spoonbill_view_snapshot`, `spoonbill_snapshot_reference` and
`spoonbill_snapshot_read_pin`. Use `(realm, namespace, view_id)` in
`spoonbill_browser_replacement`. A historical reference or replacement may
outlive its view.

Correct any custom ID generator on 11.x. Retire the affected view through
normal release, expiry, retention and payload maintenance. Let pending
replacements, read pins and deletion obligations settle under the old provider.
If the application needs the presentation after retirement, export it through
its existing 11.x reader and re-create it through the application with valid
IDs. Preserve issuance counters, generation and epoch floors, and every
uncertain cleanup obligation. Once the affected records have aged out, drain
again and rerun V8.

**To roll back to 11.x**, drain every 12.0 process and worker, then apply
[V8__restore_browser_auth_columns.sql](../modules/security-jdbc/src/main/resources/spoonbill/rollback/postgresql/V8__restore_browser_auth_columns.sql)
with the same migration connection. This reverse migration restores the colon
keys, column names, constraint names and index names in one statement. Restore
the matching V7 entry in your migration tool's version history if applicable.
Start the V7-aware 11.x deployment with the same stores and verify an existing
session and its projection before reopening traffic. The separate V6/V7
retention and reference compatibility requirements still apply to older releases.

## Repository-backed state

`StateStorage.fromRepository` passes `<device length>,<device><session>` to
its callbacks by default. The length prefix distinguishes IDs containing
hyphens, and Windows permits the comma separator. Filesystems can still fold
case or strip a final period. File-backed repositories can use the lowercase
hex SHA-256 digest of the complete key as the filename, as development mode
does. PostgreSQL V8 updates only the framework tables.

If a host repository already has a custom `key`, keep it. To keep the 11.x
default during a transition, supply
`key = (device, session) => s"${device.value}-${session.value}"`. This is
appropriate only if the host can guarantee unique legacy keys. To migrate,
drain repository access and use the authoritative device/session pairs to
copy or rename each legacy record under `ViewKey(device, session).value`.
Verify the state before switching all callbacks to the new key. Resolve any
collision using host records: splitting a legacy key on a hyphen is ambiguous.
Reverse that mapping before resuming the old default on rollback.


## Cancellation and guarded shutdown

If a guarded session is waiting on an admitted write for ten seconds, the
reporter emits `event=guarded_cleanup_stalled` with `stage=DrainWrites`.
The guard and attachment stay fenced until that write settles. Diagnose the
outstanding write in the application's storage or projection adapter before
attempting to reopen the view.

If cancellation happens before projected-snapshot initialization publishes its
revision, retry on the same session. Once the revision is published, the
session is initialized and can accept commits even if its caller missed the
initialization result. After a successful durable commit, its local revision is acknowledged
inside the same cancellation mask, so a later commit uses the correct revision.
Guarded attach cancellation also releases late guards on Cats Effect 3.5.7.
[Cancellation verification](lifecycle-cancellation-verification-2026-12-02.md)

## PairTime and VAT SaaS

For a PairTime installation using a held JDBC host to renew idle sessions,
select the matching `SharedHeld` mode above. Exercise login, idle renewal,
reconnect on a second node, and recovery of an existing projection in the
application's own staging scope. Keep its vault and payload adapter configured
through the V8 drain and restart. [Clustered deployment guide](clustered-browser-authentication.md)

For a VAT SaaS integration using ZIO HTTP, align the ZIO 2 and ZIO HTTP
Spoonbill artifacts with the runtime version, recompile the application’s
guard and cookie callbacks, then verify an authenticated page and a second
request over the same keep-alive connection. Apply the PostgreSQL procedure
where that installation uses Spoonbill's JDBC provider. The release's native
browser jobs use the public example, so application-specific routing, host
authorization and storage need their own staging checks. [ZIO HTTP example smoke](../scripts/test-zio-http-browser-auth.sh)
