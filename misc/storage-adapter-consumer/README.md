# External page storage adapter

This independent sbt project compiles `storageconsumer.ExternalStorageAdapter`
against the published `spoonbill` API alone. The adapter checks payloads
before forwarding commands and rebuilds the identifiers returned by the
receiver. It delegates atomic decisions, receipts and fencing to PostgreSQL.
It exercises the external contract without implementing a second database.

The test dependencies supply `spoonbill-storage-testkit`,
`spoonbill-security-jdbc` and the PostgreSQL driver. Every law in
`StorageConformance` runs through two independently opened adapters against
one store. The fixture controls the database clock in a fresh schema.
An additional test moves that clock backwards and checks that the supervised
`Future` client reports lost authority to the host before returning the failure.

## Run from the repository root

```sh
env -u JAVA_HOME SBT_NATIVE_CLIENT=false nix develop --no-write-lock-file --command \
  sbt --batch --supershell=false -Dsbt.server.autostart=false \
    'core/publishLocal' 'bytes/publishLocal' 'effect/publishLocal' 'web/publishLocal' \
    'spoonbill/publishLocal' 'storageTestkit/publishLocal' 'securityJdbc/publishLocal'
env -u JAVA_HOME SBT_NATIVE_CLIENT=false nix develop --no-write-lock-file --command \
  bash misc/storage-adapter-consumer/check.sh
```

`check.sh` uses the repository's [disposable PostgreSQL runner](../../scripts/with-test-postgres.sh).
It starts a fresh loopback database and removes it when the consumer exits.
The build checks that all resolved Spoonbill modules have the same version
before running the tests. These commands verify local packaging. They do
not check availability on Maven Central.
