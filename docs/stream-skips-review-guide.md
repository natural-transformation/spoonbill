# Review guide for skipping ready stream inputs

A consumer can be stack-safe between outputs and still overflow **inside
one pull**. A file with 65,536 comment lines ahead of its first data row
is a concrete example. Every rejected line used to start another pull
before the preceding one returned.

## What to inspect

1. [Stream.collect](../modules/effect/src/main/scala/spoonbill/effect/Stream.scala)
   tests the first input directly. One miss takes one extra stack frame.
   The second miss starts the pull's own [StreamLoop](../modules/effect/src/main/scala/spoonbill/effect/StreamLoop.scala).
   Further retries share that dispatcher, even if a pending pull resumes
   on a different thread. Each source result goes through the supplied
   `flatMap`. Each scheduled Future turn uses the supplied `fork`.
2. [StreamMergeMachine](../modules/effect/src/main/scala/spoonbill/effect/StreamMergeMachine.scala)
   models which slots are live and whether the outer stream has ended.
   The single consumer supplies a cursor. The model picks a slot and
   computes the following cursor, wrapping at the requested width.
   The interpreter stores child handles in an array. Clearing an entry
   releases its reference. Only the model decides whether to read it.
   The width-one constants contain immutable decisions without handles.
3. Follow both retry paths in `flatMapMergeAsync`. A newly opened child
   may be empty. Also the outer stream may end while thousands of
   children still need their last pull. Both paths reuse one dispatcher
   per downstream pull. A sorted set lets the cursor jump over holes
   after the outer stream ends.
4. A child that previously produced an item can be replaced in the same
   slot on its turn. If that replacement is empty, the next slot gets a
   turn. No child is pulled again after EOF. At width two the children
   `[1,2]`, `[3,4,5]`, `[]`, `[6]`, `[7,8]` produce
   `1,3,2,4,5,6,7,8`. At width one this is the implementation of
   `flatMapAsync` and `unchunk`.
5. Check when slot selection occurs. A built-in Future executes at
   construction. Other effects use `delayAsync` so repeating the same
   lazy pull selects the next slot each time. This fixes a dropped
   value when reusing one Monix task.

**Compatibility.** Concurrency must be positive. Zero and negative widths
now fail immediately with `IllegalArgumentException`. The caller still
serializes pulls. This operator does no speculative reading. Cancellation
delegates to the outer stream. A [follow-up](stream-exhaustion-review-guide.md)
applies the merge rules to `flatMapMerge`, `flatMap` and `flatMapConcat`.
This change does not guarantee fairness or termination for an
infinite input with no matches.

## Run locally

```sh
nix develop --no-write-lock-file --command sbt --batch --supershell=false \
  -Dsbt.server.autostart=false \
  'effect/testOnly *StreamReadySpec *StreamLoopSpec *StreamRoutingMachineSpec *StreamSpec *StreamSkipSpec *StreamMergeMachineSpec *FileWriteSpec *FileOutputMachineSpec' \
  'monix/testOnly *StreamSkipTaskSpec'
nix develop --no-write-lock-file --command node scripts/check-core-purity.mjs
```

[Model tests](../modules/effect/src/test/scala/spoonbill/effect/StreamMergeMachineSpec.scala)
enumerate every remaining slot subset and starting cursor up to width
seven. [Public stream tests](../modules/effect/src/test/scala/spoonbill/effect/StreamSkipSpec.scala)
check order, duplicates, custom effect operations, failure and cancellation.
The [Monix test](../interop/monix/src/test/scala/spoonbill/effect/StreamSkipTaskSpec.scala)
runs one task six times and refuses a foreign scheduler.

Against the #158 JAR at `-Xss512k`, four controls overflowed the stack.
They filtered a long rejected prefix, skipped empty child streams,
flattened empty chunks and drained 8,192 exhausted slots. The empty
file case threw `IOException: Stream closed`, the strict iterator refused
a second EOF read, and the Monix test missed `-65536`. All 70 focused
tests passed on the updated build. A separate `-Xss512k -Xmx32m` probe
also read past 65,536 comment lines and delivered the data row.

## Cost of successful pulls

The [fixture](../misc/stream-operator-cost/skip/SkipCost.scala) constructs
fresh streams and checks exactly 1,024 results in order and one EOF per
round. It reads ready Futures directly, including construction and result
validation in the timing. Each fresh JVM warms up on 1,048,576 outputs
and measures 2,097,152 more. Three pairs per case alternate order, with
the baseline first in pairs 1 and 3. The probe records calling-thread CPU
time and allocated bytes for this synchronous workload. These figures
do not represent an asynchronous application or a release gate.

| Workload | Median CPU ns/output, #158 → retained | Median bytes/output, #158 → retained |
| --- | ---: | ---: |
| Collect all | 18.88 → 18.75 | 172.34 → 172.34 |
| Collect every other input | 30.43 → 30.72 | 284.38 → 293.20 |
| One-item child streams | 59.83 → 62.70 | 540.36 → 556.46 |
| Four slots, 16 values per child | 24.01 → 29.64 | 187.44 → 201.59 |
| Unchunk groups of 16 | 24.44 → 24.62 | 186.40 → 180.63 |
| Unchunk groups alternating with empty groups | 35.66 → 38.30 | 212.65 → 215.50 |

**Remaining cost.** The four-slot merge used 23.4% more CPU per output.
The JVM medians above came from ranges of 24.00–24.45 ns and 29.35–29.76 ns.
Empty groups cost 7.4% more CPU. The model tracks exhaustion and retires
handles even when a short, well-behaved input could tolerate a repeated read.

### Wide merges with short children

The four-slot case above does not show the cost of replacing a child
after **every** value. Each replacement changes the sorted set of live
slots. The [reviewer's width probe](../misc/stream-operator-cost/skip/WideCost.scala)
was rerun on the same baseline and retained JARs. Each JVM generated
65,536 values per round and checked the count. It warmed up for 25 rounds
and measured 25 more per case. These medians come from
[three alternating pairs](../misc/stream-operator-cost/skip/wide.csv).

| Slots | Values per child | CPU ns/value, #158 → retained | Bytes/value, #158 → retained |
| ---: | ---: | ---: | ---: |
| 4 | 1 | 69 → 125 | 744 → 1,064 |
| 64 | 1 | 72 → 197 | 744 → 1,506 |
| 1,024 | 1 | 85 → 328 | 745 → 2,047 |
| 4,096 | 1 | 175 → 487 | 750 → 2,317 |
| 64 | 16 | 23 → 33 | 207 → 247 |
| 1,024 | 16 | 34 → 50 | 208 → 284 |

At width 1,024 with singletons, the median increase was 243 ns per
value, with ranges of 82–90 ns on #158 and 321–351 ns here. This cost
is specific to the workload. The width-one operators reuse immutable
decisions and the ordinary outbound filter never touches the slot set.

### Trials, including rejected designs

[All 216 JVM trials](../misc/stream-operator-cost/skip/trials.jsonl)
and [hashes and machine details](../misc/stream-operator-cost/skip/manifest.json)
keep each comparison separate. Each percentage compares that series to
its own #158 control. The shared host makes small differences uncertain.

| Series | Observation |
| --- | --- |
| `initial` | A lazy dispatcher, a copied cursor and an action object on each turn doubled four-slot CPU time. A half-selective filter allocated 87% more. |
| `single` | Reusing immutable width-one decisions and delaying dispatcher creation reduced allocation for singleton children, but a single rejected input still started a dispatcher. |
| `isolated-miss` | One inline retry and direct selection for strict built-in Futures brought the CPU increase for half-selective filtering down to 11%. An extra closure still cost memory on every match. |
| `cursor` | Inlining the selection and separating cursor movement from changes to the live set brought four-slot allocation overhead down to 8.1%. All-match CPU rose 25.2% in this run. |
| `retained` | Same algorithm after documenting the public contract and handle storage. The exact final JAR gave the table above. The all-match CPU increase did not recur. |
| `bitmap` | A compact set up to width 64 cut four-slot allocation overhead to 0.7%, but CPU was still 22.8% higher. Kept one index representation for all widths. |

A [separate four-client check](../misc/stream-operator-cost/skip/clicks.jsonl)
used the Pekko WebSocket fixture with 50 text rows. Each of five alternating
pairs used 2,000 warmup and 3,000 measured clicks per client. All 120,000
measured clicks completed without a reconnect. Median throughput went
from 17,608.0 to 17,174.3 clicks/s (−2.5%) and patch p99 from 0.43 to
0.47 ms. This exercises the ordinary outbound filter. It does not measure
the four-slot merge.

### Repeat the operator comparison

Use Bash in `nix develop --no-write-lock-file` from the PR checkout. The
merge of #158 has the same tree as the measured `eaec6b88`.

```bash
set -euo pipefail
out=$(mktemp -d)
mkdir "$out/base"
git archive d5d77e21956c50cee0e626d14a5c6d8c8e38fc66 | tar -xf - -C "$out/base"
dir="$PWD/misc/stream-operator-cost"
bash "$dir/prepare.sh" "$out/base" "$out/cp" "$dir/skip/SkipCost.scala"
sbt --batch --supershell=false -Dsbt.server.autostart=false effect/Test/printClasspath
jar=target/out/jvm/scala-3.3.9/spoonbill-effect/spoonbill-effect_3.jar
bash "$dir/skip/compare.sh" "$out/base/$jar" "$PWD/$jar" "$out/cp" "$out/trials"

# Optional width probe. Compile after the preceding comparison because
# prepare.sh reuses the test output in the temporary baseline checkout.
bash "$dir/prepare.sh" "$out/base" "$out/wide-cp" "$dir/skip/WideCost.scala"
for root in "$out/base" "$PWD" "$PWD" "$out/base" "$out/base" "$PWD"; do
  java -Xms512m -Xmx512m -XX:ActiveProcessorCount=4 \
    -cp "$root/$jar:$(cat "$out/wide-cp")" probe.WideCost
done
```

The runner reports medians and ranges, checks the loaded JAR and verifies
artifact hashes before and after the trials. The click comparison follows
the [same classpath substitution](stream-loops-2026-12-28.md#repeat-the-comparison)
using the #158 and updated JARs. Run each variant with
`BENCH_WARMUP_BARRIER=1 BENCH_PAGE=plain BENCH_ROWS=50 bash misc/event-latency/run.sh "$variant" plain 4 3000 2000`.
