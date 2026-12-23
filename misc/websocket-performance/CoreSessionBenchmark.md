# Core guarded-session lifecycle benchmark

`CoreGuardedSessionBenchmark.scala` is compiled unchanged against baseline and
candidate, with exactly one version of `CoreResponseAccess.scala` adapting the
response and guard APIs. The matching `configureGuard.scala` installs the guard
and its ephemeral storage. On Spoonbill 15 the fixture supplies this store
directly to the internal session service to keep the historical workload.
This benchmark does not measure managed page ownership.
Every operation creates a real guarded session through
`SessionsService` and `MessagingService`, consumes its first live output frame,
and completes disposal. Baseline closes application input; candidate executes the
explicit response finalizer. Both await the guard-close signal and assert the
application is absent and guard/input counts are zero before continuing. Reusing
one view identifier also exercises attachment retirement on the next operation.

Both variants use the same direct execution context. This makes baseline's
terminal cleanup chain complete synchronously when EOF is signaled; assertions,
not sleeps or polling, establish completed work. This is a serial in-process
microbenchmark. It does not measure concurrent scheduling, browser behavior,
network handshake, timer cancellation cost in HTTP adapters, or idle-connection
memory. The retired-state cache is bounded to one entry. It does not claim total
heap retention is zero.

After checks and output complete, the executable exits explicitly so the
same harness can also run on older releases with non-daemon scheduler threads.
Failures exit nonzero. This does not replace the per-operation cleanup assertions.

Each fresh JVM runs warmup and measured operations and emits one JSON block with
individual-operation latency percentiles, whole-process CPU, JVM-wide allocated
bytes when supported, per-operation averages and resource counters. Unsupported
allocation metrics are `null`, not zero. Fixture assertions and measurement
overhead are identical across variants. The block has a 120-second bound, with
five-second operation waits. No benchmark output is supplied by these sources.

Compile through each checkout's repository Nix flake; no build-file edits:

```sh
env -u JAVA_HOME SBT_NATIVE_CLIENT=false nix develop --no-write-lock-file --command \
  sbt -Dsbt.server.autostart=false \
  'set spoonbill / Test / unmanagedSources ++= Seq(file("misc/websocket-performance/CoreGuardedSessionBenchmark.scala"), file("misc/websocket-performance/candidate/CoreResponseAccess.scala"), file("misc/performance-support/managed-pages/configureGuard.scala"))' \
  'spoonbill/Test/compile' \
  'export spoonbill/Test/fullClasspath'
```

On a checkout whose `project/build.properties` names sbt 2, replace
`'export spoonbill/Test/fullClasspath'` with `'spoonbill/Test/printClasspath'`:
sbt 2 prints virtual references there instead of paths.

Copy this fixture directory unchanged into the baseline export. For baseline use
that checkout and the `baseline/CoreResponseAccess.scala` factory.
Copy the matching `configureGuard.scala` from `misc/performance-support/` into
each export. Use `managed-pages/` for the managed service default in Spoonbill 15.
On older checkouts, use `session-mode/` if the checkout contains
`modules/spoonbill/src/main/scala/spoonbill/server/SessionMode.scala`. For
earlier checkouts, use `separate-session-fields/` in the compile command.
The fixture uses the package names and the id types of 12.0. When
`misc/performance-support/package-layout.sh` prints `before-12` for a checkout,
copy `misc/performance-support/before-12/` into it too and add
`file("misc/performance-support/before-12/SecurityAliases.scala")` to the sources of
that checkout. When `misc/performance-support/id-layout.sh` prints `string-ids`,
also copy `misc/performance-support/string-ids/` and add
`file("misc/performance-support/string-ids/IdAliases.scala")`.
Save the exported classpath, source/artifact identities, fixture hashes, flake
lock hash, JVM settings and Java version with the raw results. Run using matching
JVM settings through Nix:

```sh
nix develop --no-write-lock-file --command sh -c \
  'java -Xms512m -Xmx512m -cp "$(cat /tmp/spoonbill-core-candidate.classpath)" spoonbill.performance.CoreGuardedSessionBenchmark candidate SOURCE_ID BLOCK_ID 200 1000'
```

Arguments are variant, source identity, block ID, warmup count and measured count.
Use independent balanced baseline/candidate blocks plus baseline/baseline
calibration. Increase counts if noise dominates; do not silently discard failed
blocks or infer a performance pass from uncalibrated candidate-only measurements.
