# Phase 2 JDBC conformance SQL baseline

`JdbcBrowserPersistenceSpec` verifies these expectations during its ordinary CI
run. Each of the 33 inherited persistence and replacement laws runs normally
first, then repeats with SQL recording. No testkit API or production behavior is
changed. Missing expectations, statement count changes, connection-checkout
changes, and statement order changes fail the test and report the first difference.

The replay is one **operation lane**, not one physical PostgreSQL connection.
The provider holds a domain connection while using an independent durable-clock
connection. Each trace entry retains that connection's checkout ordinal and the
exact normalized SQL recorded by `db.statements`. The replay also asserts that
at most one JDBC execution is active at a time. Initialization is outside the
trace; fixture observations and provider close are included.

The one law that starts six overlapping `begin` calls still does so in the normal
pass. In the trace replay only, a test-local decorator waits for each `begin` to
complete before returning its Future. This gives a deterministic ordered trace
without sorting statements or weakening the ordinary law or the two-connection
lock suites.

Each tab-separated file contains a SQL dictionary (`sql`, index, SQL text),
followed by fixture traces (`fixture`, fixture number, comma-separated
`connection:statement` entries). A dash denotes an empty trace. Dictionary
indices are local to the file; connection numbering restarts for each fixture.
SQL whitespace is normalized, while parameter values are never captured.

Verify from the repository root:

```sh
env -u JAVA_HOME SBT_NATIVE_CLIENT=false nix develop --no-write-lock-file --command \
  bash scripts/with-test-postgres.sh sbt --batch --supershell=false \
  -Dsbt.server.autostart=false \
  'securityJdbc/testOnly spoonbill.security.jdbc.JdbcBrowserPersistenceSpec -- -z "A browser persistence provider" -z "An authenticated replacement provider"'
```

To propose a new baseline, prepend
`SPOONBILL_JDBC_SQL_BASELINE_DIR=/absolute/path/to/candidates` to that command's
environment. Generation writes candidates instead of comparing expectations;
normal CI leaves this variable unset. Review count, connection, and ordering
changes before copying candidates here. Phase 3's mechanical splits must pass
the existing expectations, rather than regenerate them.
