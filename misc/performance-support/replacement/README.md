# Measuring JDBC replacement recovery

`ReplacementSqlCountSpec` reports one row for each combination of recovery or pending probe, pending or active successor, predecessor or successor cookie, and supplied or omitted ceremony ID. It checks the provider's response and remaining delivery budget. Each measured call uses a fixed clock, a real host session table and a disposable PostgreSQL schema. The reported counts cover SQL executions through the JDBC API and completed transactions (commits plus rollbacks). Setup, activation and the explicit delivery-budget checks run outside the measured calls.

Set the fixture path once in the candidate checkout. Run the command from each checkout being compared with the same absolute fixture path. Both checkouts must contain the JDBC lock-order test fixture and the performance support sources used by `securityJdbc`.

```bash
export SPOONBILL_REPLACEMENT_SQL_FIXTURE="$PWD/misc/performance-support/replacement/ReplacementSqlCountSpec.scala"
```

```bash
env -u JAVA_HOME SBT_NATIVE_CLIENT=false nix develop --no-write-lock-file --command \
  bash scripts/with-test-postgres.sh sbt --batch --supershell=false -Dsbt.server.autostart=false \
  'set securityJdbc / Test / unmanagedSources += file(sys.env("SPOONBILL_REPLACEMENT_SQL_FIXTURE"))' \
  'securityJdbc/testOnly spoonbill.security.jdbc.ReplacementSqlCountSpec'
```

Compare the 16 `REPLACEMENT_SQL` rows by their first four fields. The final two fields are executed SQL statements and transactions for one call.
