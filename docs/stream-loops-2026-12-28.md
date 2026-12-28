# Ready stream values and queued transitions

A long sequence of immediately available values could overflow the stack
in `Stream.foreach`, `fold` and `foldAsync`. That also affected pages.
A component uses [`foreach`](../modules/spoonbill/src/main/scala/spoonbill/internal/ComponentInstance.scala)
to run its queued transitions in order. When a slow first transition
finished, draining the ready queue could stop partway through.

## Review the fix

- In [Stream.scala](../modules/effect/src/main/scala/spoonbill/effect/Stream.scala),
  follow a ready pull through the handler and the next pull. The supplied
  effect still runs the handler and its continuations. For Future values
  only, `again` schedules the next turn through the same instance's
  `fork` with `ExecutionContext.parasitic`. Scala can unwind the call
  stack before starting another turn. No separate worker, queue or
  mutable loop counter is required.
- The decision uses the pull already in hand. The initial trial called
  `F.unit` just to detect Futures on each turn. The final implementation
  avoids this additional call to custom effects. A custom Future instance
  needs to honor the execution context supplied to `fork`. Keep callbacks
  nonblocking.
- [FileIO.scala](../modules/effect/src/main/scala/spoonbill/effect/io/FileIO.scala)
  shares the sequential loop. The sink still suspends each pull with
  `delayAsync`, including the first one. A synchronous exception must reach
  the file's existing cleanup. Ownership, single-use and error precedence
  stay with the [file writer](file-write-review-guide.md).

## Reproduce the regression tests

From the repository root, run the focused Scala suites and the real-service
browser matrix.

```sh
nix develop --no-write-lock-file --command sbt --batch --supershell=false \
  -Dsbt.server.autostart=false \
  'effect/testOnly *StreamReadySpec *StreamSpec *FileWriteSpec *FileOutputMachineSpec' \
  'monix/testOnly *FileWriteTaskSpec' 'zio2/testOnly *FileWriteZioSpec'
nix develop --no-write-lock-file --command bash scripts/test-renderer-acceptance.sh
```

[StreamReadySpec](../modules/effect/src/test/scala/spoonbill/effect/StreamReadySpec.scala)
checks order and totals for 65,536 ready values on the built-in and
composed Future instances. The original effect JAR overflowed in each
of the three built-in cases and in the queue test. The changed loops
drain the queue in order and propagate delayed failures. A separate
file-write probe with `-Xss512k -Xmx32m` still delivered one million
chunks and closed once for each ready, deferred and mixed source.

### What the browser test establishes

[The burst scenario](renderer-acceptance.md#queued-transitions) holds the
first transition until 10,000 increments are queued. It waits for a new
marker after the final forced render, then clicks again. The original
loop stopped at 1,897 in a Chromium control run. The new loop must reach
10,001 and then 10,002 on the same document and socket. The fixture
batches renders at 1 ms and uses its existing one-minute heartbeat.

**A visible count alone can give a false pass.** An earlier diagnostic
sent one frame per transition and clicked after a fixed six seconds.
In one Chromium run the page already showed 10,001 while only 4,848
of 10,002 DOM revisions had arrived. An empty patch still advances the
revision. The server discarded the stale click. In two of three such
10,000-transition runs with the trial fix, a heartbeat reply queued behind
the patches arrived too late and the page reloaded. A longer heartbeat
interval prevented the reload in two follow-up runs, but clicks made
before the browser caught up could still be discarded.

The production heartbeat, event admission rules and render frequency are
unchanged. A sufficiently large backlog of unbatched output can still
trigger a reload. The regression test isolates the stack overflow from
that separate delivery problem.

## Cost on ordinary clicks

The [30 JVM trials](../misc/event-latency/evidence/2026-12-28-stream-loops.json)
used the same Pekko server and loopback WebSocket client. Only the effect
JAR changed. Each workload used five pairs in alternating order, baseline
first in the first pair. Every JVM warmed up with 2,000 clicks, then
measured 3,000 across all clients. All 90,000 measured clicks completed
with zero reconnects.

| Page | Clients | Clicks/s before → after | Change | Patch p50, ms | Patch p99, ms |
| --- | ---: | ---: | ---: | ---: | ---: |
| 50 text rows | 1 | 3,209.9 → 3,456.8 | +7.7% | 0.25 → 0.24 | 0.92 → 0.78 |
| 50 text rows | 4 | 9,343.8 → 9,491.0 | +1.6% | 0.33 → 0.33 | 1.51 → 1.32 |
| 256 components | 1 | 1,636.7 → 1,632.7 | −0.2% | 0.54 → 0.54 | 1.12 → 1.14 |

Each entry is the median of five JVM results per build. Throughput uses
`measuredClicksPerSecond` after the warmup barrier. Patch time ends at
receipt by the client, before browser DOM work. The host was shared.
On the single-client text page the baseline ranged from 2,611.7 to
3,670.3 clicks/s. The median of its five within-pair throughput ratios
was 1.022. The spread makes a general speedup claim unwarranted.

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
