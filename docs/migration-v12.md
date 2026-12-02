# Migrating to Spoonbill 12.0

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
