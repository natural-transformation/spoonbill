# Response lifetime experiments

Baseline `0ccb0046` after #173–180. The new tests use Scala 3.3.9, the
repository's JDK 21 shell and Lean 4.25.0. Manual socket trials ran on
macOS loopback. The [review guide](response-lifetime-review-guide.md)
links the code, covers the assumptions and gives the sbt commands.

## What failed and what changed

| Experiment | Observation | Change or remaining boundary |
| --- | --- | --- |
| Move only byte-file opening to first pull | The earlier review left all 30 text descriptors open on each actor host after reset. | Prepare both readers in the effect. Open on first demand. |
| Pair an old length with a renamed file | The preliminary implementation could deliver the first 100,000 bytes of a larger replacement as a successful response. File keys alone are optional and can be reused. | Separate captured bytes from a live path. Verify positive fixed lengths through EOF, including an extra chunk after an exact boundary. |
| Rely on nonfatal exception recovery alone | A missing native codec could kill a worker. A synchronous interrupted open or close left waiters pending on Cats Effect and Monix. | Protect construction and the worker operation. Preserve failures already delivered by the effect. |
| Make a Future continuation hook throw after opening | A read could fail before the worker started. A rejected close could strand the descriptor even after a second cancel. | Keep ownership changes and acquired file operations on protected bookkeeping. |
| Remove opening or release fallback finalizers | Both defective builds initially passed because an ordinary ZIO interrupt reached recovery. | Add an empty native cause that bypasses recovery. All six planted acquisition defects were then detected. The others bypassed the throw guard, classified factory cancellation as a stop, filtered typed errors or published a read error after cancellation. |
| Read one piece before HTTP/1.0 headers | Empty pieces followed by failure could look like a complete empty response. Failure after real data was also indistinguishable from normal close. | Stage under explicit limits until EOF and send the measured length. Reject before awaiting cleanup. An initial test wrongly assumed the client receiving 500 meant cleanup had already won. The regression now forces both orders. |
| End a page download and immediately forget the source | A later writer cancellation could return while a page finalizer was still pending. Waiting inline could instead create a cycle if cleanup needed peer EOF. | Give the page and writer a shared receipt. Page stop dispatches. A failed writer closes before joining. Closing 10,000 unused offers uses a stack-safe loop. |
| Remove withdrawal from the interruptible GET handoff | Three of six tests failed, including the live Netty interruption. A body already given to the driver still had its separate withdrawal. | Arm withdrawal when the GET takes the descriptor. Transfer only to the same body. An unscoped direct handler caller still owns its returned body. |
| Join failed ZIO reader cleanup inside the body finalizer | A peer waiting for EOF deadlocked on both fixed and chunked responses. Moving cleanup to request end fixed typed failures. A second raw probe still hung for native defects. | Close the channel on defects and interruption too, preserve the cause and run the already owed release at request end. |
| Infer delivery from HTTP flow completion | Prior host-order replay exposed 320 premature releases in 5,800 orders. A large strict predecessor needed no stream callback. Waiting for native binding termination alone lost 12 of 48 slow downloads in the review. | Give the owned HTTP/1.x listener the actual socket. Keep the queue through client half-close, observe the last write and sweep unclaimed offers only at close. |
| Wait for TLS peer shutdown after sending the response | A 16 MiB response arrived but the Akka wait expired after 12 s. | Once outbound TLS is done, stop ciphertext input while continuing to await the final write. Exercise a stalled handshake separately. |
| Rely on demand-driven reads to discover a reset | With one slot and a pending handler the next connection could not enter. | Keep one bounded read ahead. Send socket errors to both halves. A clean FIN ends only input. |
| Count only live sockets | Slow cleanup after many bodyless replies can accumulate on a single keep-alive connection. | Count pending invocations and unfinished uploads once per connection, plus a bounded backlog of disconnected peers. |
| Check Pekko with the synthetic remote-address header | The first combined build failed that assertion. | Check the native request attribute under the configured host setting on both adapters. |

## Checks on the resulting design

The source-level tests cover deterministic gates. The following counts are
from supplementary experiments and the generated decision tables.

- **Six effects.** 51,200 prior acquisition cases passed against
  `Stream.onFirstPull`. The expanded contract ran on Future, Cats Effect 2
  and 3, Monix and both ZIO versions. Extra page cancellation races passed
  900 of 900.
- **File matrix.** For each of standalone, ZIO HTTP, Akka and Pekko, use
  both a route and a page offer. Prepare live, manually sized live and
  captured data. Leave it alone, replace it with a longer, shorter or
  equal-size file, append in place, or delete it. Repeat each case five
  times. Per host, 80 replies carried exactly the original 100,000 bytes
  and 100 refused the changed live file with no payload. All 720 outcomes
  matched. A reset before headers counted only on a transport error with
  zero response bytes. Missing and directory paths also selected the
  handler's custom 404 before writer commitment on each server.
- **Descriptors.** Hold the route after preparation. Send 30 requests per
  reader and host, confirm they reached preparation, then reset the clients
  before the answer. Count the target file with `lsof` on the server PID.
  Each of the eight groups went from zero to zero open descriptors.
  A whole-file control passed before and after each group. This checks
  open descriptors at observation time. No forced garbage collection was
  used.
- **Transport.** 156 adapted review scenarios per actor runtime all drained.
  These included a delayed source EOF, a zero cancellation delay, a third
  pipelined call timing out, late requests after stop and resets either
  side of a claim. Twelve slow half-closed clients received 6 MB each,
  at 0.5 MB/s, with a 35-second hard deadline. They had only 5.25 MB
  when drain completed. The actor system exited immediately after that
  signal and the remaining bytes arrived through the operating system.
  A machine crash or network loss is outside this observation.
- **Direct calls.** In a separate stress run, 418 of 3,000 interrupted
  in-process ZIO calls had an unread body outstanding before page close.
  These calls had no Netty request owner. They had already transferred
  the response to the caller. Use explicit acquisition and release there.
  The live driver tests cover the two sides of the actual transfer.

## Integrated results at `c7d10c4a`

The first full run caught the remote-address expectation above. A second
run included the new failing ZIO cleanup cases before the runtime fix.
After fixing both, the combined PostgreSQL-backed `testFull` run passed
5,803 ScalaTest cases and 42 ZIO tests. Six existing storage laws
canceled themselves for adapters to which they do not apply. The 404
Node checks also passed. All generated first-party artifacts passed the
split-package check. The ZIO runtime checker verified the replacement
classes, source archive, digest manifest, license, POM and classpath.

## PR #181 review follow-up

The baseline for these checks was `c7d10c4a`. Each regression below
failed on the original implementation.

- **Writer effect.** Arm a throwing Future continuation hook inside an
  asynchronous first pull that succeeds with `abc`. HTTP/1.1 sent 200.
  HTTP/1.0 returned 500 because the body drove the staging loop with its
  own effect. Both now send 200 with all three bytes in two pulls and no
  cancellation. The shared fold takes its loop effect from the consumer.
  The source still controls the work inside each pull.
- **Opening diagnostic.** An exception constructed with a null cause
  threw while formatting its message. It now keeps the base diagnostic.
  An unprintable cause still falls back to its class name.
- **Short body.** After one byte of a declared two, the first EOF failed
  the pull but a retry returned a successful EOF. A short body now retains
  the same error through later pulls and repeated cancellation. The source
  has already ended, so the writer owes no cancellation.
- **Saturated listener.** On JDK 21.0.8 with one socket slot and one
  virtual-thread carrier, waiting for capacity occupied the carrier
  needed to serve the accepted socket. All three one-byte writes stalled
  until unbind. A condition on a reentrant lock lets the
  acceptor park. All three writes then completed before unbind. With
  parallelism set to one and the default maximum pool size, both versions
  succeeded. The listener regression below needs both JVM properties
  to expose the original stall.

Run the listener tests in a fresh JVM so the test process controls the
scheduler settings.

```sh
nix develop --no-write-lock-file --command bash -c '
  set -e
  sbt --batch --supershell=false -Dsbt.server.autostart=false spoonbill/Test/printClasspath
  java -Djdk.virtualThreadScheduler.parallelism=1 -Djdk.virtualThreadScheduler.maxPoolSize=1 \
    -cp "$(cat target/out/jvm/scala-3.3.9/spoonbill/test-classpath.txt)" \
    org.scalatest.tools.Runner -oW -s spoonbill.server.internal.services.ActorTcpListenerSpec
'
```

These fixes preserve the framing and admission decisions in Lean. The
Scala tests cover the choice of interpreter, diagnostic formatting,
terminal error replay and JVM scheduling.

## Repeat the proof checks

```sh
nix develop .#formal --no-write-lock-file --command bash scripts/verify-core-formal.sh
nix develop .#formal --no-write-lock-file --command bash -c '
  set -euo pipefail
  sweep=misc/core-formal-probes/model-sweep.mjs
  node "$sweep" --list |
    awk "/^[0-9]+\\/[0-9]+ (Acquisition|FileSelection|Download|Commitment|Connection|Listener|Lifetime|ResponseScope)\\.lean:/ { split(\$1,n,\"/\"); print n[1] }" |
    xargs node "$sweep"
'
```

The formal audit found 535 source theorems across the whole library, 111
catalogued invariants and no unapproved axioms. The seven new tables add
2,308 checks to the original 403,109. They cover 79 file cases, 56
acquisition transitions, 383 commitment decisions, 1,281 connection
cases, 120 listener cases, 25 download and handoff decisions and 364
ZIO request histories. All matched. All 44 condition and bound changes
generated for these new models broke a proof. This sweep changes numeric
bounds and predicates. Constructor-only branches also need the Scala
regressions and targeted faulty implementations above.
