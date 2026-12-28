# Ready stream values and queued transitions

A long sequence of ready values used to overflow the stack in
`Stream.foreach`, `fold` and `foldAsync`. That also affected pages.
A component uses [`foreach`](../modules/spoonbill/src/main/scala/spoonbill/internal/ComponentInstance.scala)
to run its queued transitions in order. When a slow first transition
finished, draining the ready queue could stop partway through.

## What the first two fixes missed

The first fix (`76b36030`) bounded the call stack by submitting the next
turn to `ExecutionContext.parasitic`. That executor shares a last-in,
first-out batch across the thread. After enough nested callbacks, each
new transition could get ahead of work that the renderer needed to
finish, including a continuation in `Future.sequence`. In a two-loop
probe, changes 18 through 40 ran before render 18. Both the original
version and the revised version alternated all 40 changes and renders.

In an unbatched page this left the screen still. A later render read the
latest state and showed the final number early. The remaining requests
produced empty patches, each with a new revision. A click on that number
could therefore be stale. The original batched browser test waited for
an extra marker after the last render, masking this regression.

The second fix (`f5d71ba3`) gave each loop its own queue. It still used
`Future(m)(ec).flatten` to complete a turn. Scala 2.13.18 schedules the
last step of `flatten` on `parasitic`. When the caller was already running
a batch there, it retained a completion for every ready value. Even a
caller that never blocked could run out of memory while writing a file.

I reproduced both symptoms on JDK 21. The probe completed a promise with
40 callbacks chained on `parasitic`. Its last callback ran either a short
fold with a one-second timeout or a file write with one million ready
four-byte chunks. The write ran with a 32 MiB heap and 512 KiB stack.

| Within the last callback | Main | Separate queue (`f5d71ba3`) | Local completion (`f3a4d08d`) |
| --- | ---: | ---: | ---: |
| Sum of 1, 2 and 3 | 6 | Timed out | 6 |
| Bytes written | 4,000,000 | 783,736 before heap exhaustion | 4,000,000 |
| Live heap after GC at the last chunk | 2 MiB | Never reached | 2 MiB |

The partial file size can vary. The same builds all finished when called
from a single callback. Waiting for arbitrary asynchronous work on the
current executor can still deadlock. The regression tests sample the
result **before returning to the batch** without waiting for it.

## Review the ownership boundary

- In [Stream.scala](../modules/effect/src/main/scala/spoonbill/effect/Stream.scala),
  each sequential consumption creates one
  [StreamLoop](../modules/effect/src/main/scala/spoonbill/effect/StreamLoop.scala).
  The next ready turn uses the supplied Future effect's `fork` with that
  loop's execution context. Other loops can run independently on the same
  thread. The scheduler has no thread pool or thread-local queue.
- In [Effect.scala](../modules/effect/src/main/scala/spoonbill/effect/Effect.scala),
  the built-in `fork` uses `Future.delegate` only with a `StreamLoop`.
  This keeps result delivery on the same dispatcher. Other executors,
  `start` and `sequence` keep their previous behavior. In particular, a
  handler that chains its **own** transitions on `parasitic` can still
  delay a ready render on both main and this branch.
- Follow the [dispatch decisions](adr/0002-stream-routing-and-effect-instances.md#progress-of-independent-stream-loops)
  through `execute` and `drain`. One monitor protects the FIFO and ownership.
  Only the owner runs callbacks, outside that monitor. Reentrant and
  concurrent submissions wait their turn. An escaping fatal error abandons
  the failed drain's pending work and releases its claim.
- The decision uses the pull already in hand. An early trial called
  `F.unit` just to detect Futures on each turn. The revised loop calls
  the supplied `flatMap` and `fork` even for composed instances.
  [Custom Future instances](effect-future-instances.md#custom-semantics-through-composition)
  must honor the execution context supplied to `fork`.
- [FileIO.scala](../modules/effect/src/main/scala/spoonbill/effect/io/FileIO.scala)
  shares the sequential loop. The sink still suspends each pull with
  `delayAsync`, including the first one. Ownership, single-use and error
  precedence stay with the [file writer](file-write-review-guide.md).

## Reproduce the regression tests

From the repository root, run the focused Scala suites and the real-service
browser matrix.

```sh
nix develop --no-write-lock-file --command sbt --batch --supershell=false \
  -Dsbt.server.autostart=false \
  'effect/testOnly *StreamReadySpec *StreamLoopSpec *StreamRoutingMachineSpec *StreamSpec *FileWriteSpec *FileOutputMachineSpec' \
  'spoonbill/testOnly *QueuedTransitionsSpec' \
  'monix/testOnly *FileWriteTaskSpec' 'zio2/testOnly *FileWriteZioSpec'
nix develop --no-write-lock-file --command bash scripts/test-renderer-acceptance.sh
```

[StreamReadySpec](../modules/effect/src/test/scala/spoonbill/effect/StreamReadySpec.scala)
checks order and totals for 65,536 ready values on the built-in and
composed Future instances. The original effect JAR overflowed in each
of the three built-in cases and in the queue test. The tests also check
that one loop can feed a second one and that the supplied effect's hooks run.
[StreamLoopSpec](../modules/effect/src/test/scala/spoonbill/effect/StreamLoopSpec.scala)
controls reentrant and cross-thread submissions, checks failure isolation
and submits 80,000 turns from four threads. [FileWriteSpec](../modules/effect/src/test/scala/spoonbill/effect/io/FileWriteSpec.scala)
checks that the ready file sink has closed exactly once inside the batch.

A separate stress probe ran 76,044 loops with 30,441,176 turns, two
producers per loop and a mix of inline and asynchronous completions.
It observed no loss, overlap or per-producer reordering. A file-write
probe with `-Xss512k -Xmx32m` delivered one million chunks and closed
once for each ready, deferred and mixed source.

### Rendering and the next click

[QueuedTransitionsSpec](../modules/spoonbill/src/test/scala/spoonbill/internal/QueuedTransitionsSpec.scala)
checks the publication of each synchronous unbatched render before the
next queued transition. An ordinary transition can still finish before
an asynchronous render. Use `transitionForce` to wait for publication.

In [the browser matrix](renderer-acceptance.md#queued-transitions),
`queued` clicks as soon as the page shows 300, with no batching or
extra marker. It must reach 301. The existing `burst` case holds the
first transition until 10,000 increments are queued. It uses 1 ms render
batching and waits for a new marker after the final forced render.
It must reach 10,001 and then 10,002 on the same document and socket.

Separate standalone Chromium probes ran the original main, `76b36030`
and `f5d71ba3` side by side
with default settings. A single run per workload gave these observations.
The slow cases measured gaps between visible count changes. The quick
cases clicked 250 ms after the final number appeared.

| Workload | Main | Shared batch (`76b36030`) | Per-loop dispatcher |
| --- | ---: | ---: | ---: |
| 40 transitions with 100 ms of work each | 40 updates, 145 ms max gap | 18 updates, 2,538 ms | 40 updates, 150 ms |
| 100 rows with 20 ms of work each | 100 updates, 42 ms max gap | 19 updates, 1,978 ms | 100 updates, 42 ms |
| 300 quick transitions, then one click | 301 | 300 | 301 |
| 1,000 quick transitions, then one click | 1,001 | 1,000 | 1,001 |

Timing varies. In another run the click after 300 worked even with the
shared batch. The deterministic publication test checks the underlying order.

**Separate limit.** A sufficiently large backlog of unbatched frames can
delay a heartbeat reply and trigger a reload. The earlier unbatched
10,000-transition diagnostic saw two reloads in three runs. Isolating
loop scheduling restores progress but does not bound the transport
backlog. This change keeps production heartbeat settings, render frequency
and stale-event checks intact.

## Cost on ordinary clicks

### Local completion (`f3a4d08d`)

The [final comparison](../misc/event-latency/evidence/2026-12-28-stream-completion.json)
uses the same five alternating pairs per workload described below.
All 90,000 measured clicks completed without a reconnect. The table
shows medians across the five JVMs for each build.

| Page | Clients | Clicks/s main → local completion | Patch p50, ms | Patch p99, ms |
| --- | ---: | ---: | ---: | ---: |
| 50 text rows | 1 | 2,879.6 → 2,887.5 | 0.29 → 0.28 | 0.99 → 1.02 |
| 50 text rows | 4 | 5,499.6 → 5,056.9 | 0.61 → 0.69 | 1.82 → 2.02 |
| 256 components | 1 | 1,412.1 → 1,382.7 | 0.62 → 0.63 | 1.47 → 1.52 |

The four-client median fell 8.0% and its p99 rose 11.0%. Throughput
ranged from 4,350.5 to 6,895.1 on main and 3,140.9 to 5,990.3 with
local completion. The median of within-pair throughput ratios was
0.968. The shared host and wide ranges limit attribution. Keep this
slowdown visible when assessing the cost of the stack and heap bounds.

The CPU probe described below used one JVM per build in this run.
It measured the cost of individual turns and ready batches separately.

| Median CPU ns/turn | Main | Separate queue (`f5d71ba3`) | Local completion |
| --- | ---: | ---: | ---: |
| One value at a time | 54.1 | 100.2 | 80.8 |
| Ready batches | 640.7 | 566.9 | 552.3 |

### Per-loop dispatch before the completion fix (`f5d71ba3`)

The [revised comparison](../misc/event-latency/evidence/2026-12-28-stream-dispatch.json)
and [separate repeat](../misc/event-latency/evidence/2026-12-28-stream-dispatch-repeat.json)
use the same Pekko server and loopback WebSocket client. Only the effect
JAR changed. Each workload used five pairs in alternating order, baseline
first in the first pair. Every JVM warmed up with 2,000 clicks, then
measured 3,000 across all clients. Both series completed all 90,000
measured clicks apiece without reconnecting. Entries are medians of JVM results.
Throughput uses `measuredClicksPerSecond` after the warmup barrier.
Patch timing ends at the client before browser DOM work.

| Series | Page | Clients | Clicks/s main → revised | Patch p50, ms | Patch p99, ms |
| --- | --- | ---: | ---: | ---: | ---: |
| First | 50 text rows | 1 | 3,348.1 → 3,392.6 | 0.24 → 0.24 | 0.79 → 0.76 |
| First | 50 text rows | 4 | 6,882.6 → 8,309.7 | 0.41 → 0.36 | 2.84 → 1.71 |
| First | 256 components | 1 | 1,476.0 → 1,515.9 | 0.58 → 0.59 | 1.52 → 1.16 |
| Repeat | 50 text rows | 1 | 3,337.9 → 3,304.3 | 0.24 → 0.25 | 0.69 → 0.70 |
| Repeat | 50 text rows | 4 | 7,874.8 → 8,552.3 | 0.44 → 0.42 | 1.06 → 1.01 |
| Repeat | 256 components | 1 | 1,652.1 → 1,641.9 | 0.53 → 0.53 | 1.18 → 1.15 |

The host was shared. In the first series, four-client throughput on
unchanged main ranged from 2,851.8 to 9,193.7 clicks/s. Its ratio of
medians was 1.207, while the median of the five within-pair ratios was
1.036. The repeat used the same frozen JARs and workload order. Its
corresponding ratios were 1.086 and 0.987. The results do not establish
a consistent speedup. The [earlier measurements](../misc/event-latency/evidence/2026-12-28-stream-loops.json)
are for the superseded shared-batch implementation at `76b36030`.

A separate CPU probe measured the current thread while offering values
to a waiting queue and draining batches of 500 ready items. Each JVM
warmed up for 12 rounds and then measured 15 rounds of 500,000 turns per
case. The extra dispatch has a measurable cost per turn.

| Median CPU ns/turn | Main | Shared batch | Per-loop dispatcher |
| --- | ---: | ---: | ---: |
| One value at a time | 42.3 | 81.6 | 76.8 |
| Ready batches | 464.1 | 486.5 | 490.5 |

### Repeat the comparison

Use Bash inside `nix develop --no-write-lock-file` from the PR checkout.
The reference below is the merge of #157, whose tree matches the tested
head `d80ca056`. The evidence includes source and JAR hashes.

```bash
set -euo pipefail
ref=$(mktemp -d)
git archive 7d42ed500d5e3ea5e0bd92a5ac9aca24531448a8 | tar -xf - -C "$ref"
build_effect() {
  sbt --batch --supershell=false -Dsbt.server.autostart=false 'effect/Test/printClasspath'
}
(cd "$ref" && build_effect)
build_effect
bash misc/event-latency/prepare.sh
dir=misc/event-latency/target
jar=target/out/jvm/scala-3.3.9/spoonbill-effect/spoonbill-effect_3.jar
for label in beforeLoops afterLoops; do
  root=$PWD
  if [[ "$label" == beforeLoops ]]; then root=$ref; fi
  test -s "$root/$jar"
  node - "$dir/cp-local.txt" "$root/$jar" > "$dir/cp-$label.txt" <<'NODE'
const paths = require('node:fs').readFileSync(process.argv[2], 'utf8').trim().split(':')
const match = paths.filter(path => path.includes('/spoonbill-effect/'))
if (match.length !== 1) throw new Error('Expected exactly one effect JAR')
console.log(paths.map(path => path === match[0] ? process.argv[3] : path).join(':'))
NODE
done
bash misc/event-latency/measure-stream-loops.sh "$dir/loops-$(date +%Y%m%d-%H%M%S)"
```
