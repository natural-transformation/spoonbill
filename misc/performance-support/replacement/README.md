# Measuring JDBC replacement recovery

`ReplacementSqlCountSpec` reports one row for each combination of recovery or pending probe, pending or active successor, predecessor or successor cookie, and supplied or omitted ceremony ID. It checks the provider's response and remaining delivery budget. Each measured call uses a fixed clock, a real host session table and a disposable PostgreSQL schema. The reported counts cover SQL executions through the JDBC API and completed transactions (commits plus rollbacks). Setup, activation and the explicit delivery-budget checks run outside the measured calls.

Set the fixture directory once in the candidate checkout. Run the command from each checkout being compared with the same absolute fixture directory. The command selects the provider constructor and credential vault available in that checkout. Both checkouts must contain the JDBC lock-order test fixture and the performance support sources used by `securityJdbc`.

```bash
export SPOONBILL_REPLACEMENT_SQL_DIR="$PWD/misc/performance-support/replacement"
```

```bash
if test -f modules/security-jdbc/src/main/scala/spoonbill/security/jdbc/JdbcOwnershipMode.scala; then
  PROVIDER_DIR=ownership-mode
elif test -f modules/spoonbill/src/main/scala/spoonbill/security/CredentialVault.scala; then
  PROVIDER_DIR=credential-vault
else
  PROVIDER_DIR=jdbc-credential-vault
fi
env -u JAVA_HOME SBT_NATIVE_CLIENT=false nix develop --no-write-lock-file --command \
  bash scripts/with-test-postgres.sh sbt --batch --supershell=false -Dsbt.server.autostart=false \
  "set securityJdbc / Test / unmanagedSources ++= Seq(file(\"$SPOONBILL_REPLACEMENT_SQL_DIR/ReplacementSqlCountSpec.scala\"), file(\"$SPOONBILL_REPLACEMENT_SQL_DIR/$PROVIDER_DIR/ProviderFactory.scala\"))" \
  'securityJdbc/testOnly spoonbill.security.jdbc.ReplacementSqlCountSpec'
```

Compare the 16 `REPLACEMENT_SQL` rows by their first four fields. The final two fields are executed SQL statements and transactions for one call.
