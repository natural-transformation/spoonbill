# V8 compatibility with the actual 11.1.0 provider

This supplementary proof compiles the **unmodified v11.1.0 production sources** at
`e9304607` with a disposable test fixture. It complements `JdbcBrowserMigrationSpec`,
which checks the current 12.0 provider and full migration catalog/data parity.

The fixture installs the frozen V4–V7 schema and populates an active session, view,
snapshot, reference, read pin and replacement record for each of two browsers.
One view has a one-character device and a 61-character session, accepted by 11.x.
Both the inline and external-reference variants use actual old `capture`, `claim`,
`projectedSnapshots`, `snapshotReferences.acquireRead` and `finishRead` APIs:

- Both views read successfully before migration and after its refusal.
- Refusal leaves every framework row, column, constraint and index unchanged.
- After removing the incompatible view and its dependent test data, V8 upgrades
  and reverses with immediate snapshot foreign keys intact.
- The survivor reads again through the actual 11.1.0 provider after rollback.

The host session resolver and immutable external payload bytes are synthetic.
The legacy fixture does not run 12.0, or migrate a live mixed-version deployment.
The checked-in 12.0 suite separately reads its upgraded survivor through 12.0 APIs.

Run from the repository root (choose a new temporary directory):

```bash
bash misc/migration-v8-proof/prepare.sh /tmp/spoonbill-v8-legacy-proof
cd /tmp/spoonbill-v8-legacy-proof
env -u JAVA_HOME SBT_NATIVE_CLIENT=false nix develop --no-write-lock-file --command \
  bash scripts/with-test-postgres.sh sbt --batch --supershell=false \
  -Dsbt.server.autostart=false \
  'set Global / concurrentRestrictions += Tags.limit(Tags.Test, 1)' \
  'securityJdbc/testOnly spoonbill.security.jdbc.V8LegacyBinaryProofSpec'
```

The preparer copies only the proof fixture and current forward/reverse migration
resources into the clone; it does not modify the old provider. PostgreSQL is
created and stopped by the repository wrapper. Keep the clone until its output is
recorded, then remove that disposable clone. The shared clone depends on the
source repository's Git objects.

Verified on 2026-12-02: **2 tests passed** against PostgreSQL 14 in the repository's
Nix environment (inline and reference-backed cases).
