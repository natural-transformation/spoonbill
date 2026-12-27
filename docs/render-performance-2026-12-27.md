# WebSocket click performance on large tables

Measured 27 December 2026 against `8d40c77d`. The target was twice as many
completed clicks per second on the same workload.

[Reproduce the comparison](../misc/event-latency/README.md#render-comparison) ·
[Final trial data and hashes](../misc/event-latency/evidence/2026-12-27-render-publication.json) ·
[Earlier trials, pilots and failures](../misc/event-latency/evidence/2026-12-27-render.json)

## Results

**Three of seven workloads exceeded 2× throughput.** With 512 interactive
rows, a single client reached 1,188 clicks/s, up from 247. Its p99 fell
from 4.95 to 1.27 ms. The single-client tests with 256 interactive rows
and 500 Japanese rows also cleared the target. Four clients, each with
256 interactive rows, reached 1.57×. All 42 matched runs on `3db489eb`
completed, with 126,000 measured clicks and zero reconnects.

**Tail latency rose on both English pages.** The p99 on the 50-row page rose
from 0.79 to 0.97 ms and on the 500-row page from 0.78 to 0.94 ms. Throughput on the
500-row page fell 3.4%. The ranges overlap and the host was shared.
The measurements do not establish the cause of these changes.

The throughput columns show the median and range of three fresh JVMs per
build. The last two columns give the median of each run's click-to-patch
percentiles in milliseconds. Each row is a separate comparison.

| Page | Users | Before, clicks/s | After, clicks/s | Speedup | p50 ms | p99 ms |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| 50 English rows | 1 | 2,862.1 (2,595.5–3,835.5) | 3,165.9 (3,107.8–3,865.7) | 1.11× | 0.30 → 0.25 | 0.79 → 0.97 |
| 50 Japanese rows | 1 | 1,952.5 (1,506.7–2,139.4) | 3,087.7 (2,825.4–3,213.8) | 1.58× | 0.46 → 0.27 | 0.99 → 0.74 |
| 500 English rows | 1 | 1,893.1 (1,878.0–1,940.7) | 1,827.9 (1,758.1–1,915.0) | 0.97× | 0.48 → 0.49 | 0.78 → 0.94 |
| 500 Japanese rows | 1 | 478.5 (466.2–479.0) | 1,338.4 (1,310.1–1,419.6) | **2.80×** | 2.03 → 0.69 | 2.94 → 1.06 |
| 256 button components | 1 | 798.0 (796.8–930.3) | 1,750.3 (1,577.6–1,867.4) | **2.19×** | 1.18 → 0.53 | 2.22 → 0.86 |
| 512 button components | 1 | 246.9 (245.3–280.9) | 1,188.0 (1,159.2–1,204.6) | **4.81×** | 4.00 → 0.77 | 4.95 → 1.27 |
| 256 button components | 4 | 3,409.9 (3,040.2–3,499.0) | 5,350.0 (4,639.5–6,708.3) | 1.57× | 1.11 → 0.68 | 2.86 → 1.46 |

## What changed

- **Publishing handlers.** Each interactive row has its own component and click
  handler. Iterating the old concatenated map views checked each earlier key
  against later siblings. Doubling a wide list roughly quadrupled the number
  of such checks. [ComponentInstance](../modules/spoonbill/src/main/scala/spoonbill/internal/ComponentInstance.scala)
  now traverses the rendered components once. The builder is local to that
  traversal. Only its immutable result survives. Later bindings still win
  on a duplicate key among rendered components.
  [ApplicationInstance](../modules/spoonbill/src/main/scala/spoonbill/internal/ApplicationInstance.scala)
  publishes that map at the same revision boundary. Views without revisions
  keep their lazy event lookup.
- **Encoding text.** [The JSON encoder](../modules/spoonbill/src/main/scala/spoonbill/internal/package.scala)
  used a formatter for each escaped UTF-16 code unit. It now writes four
  lowercase hex digits directly. The resulting escapes, including surrogate
  pairs, have the same wire representation. The Japanese labels exercise
  this path on every row. The English labels rarely need escaping.
- **Closing a long stream.** The Pekko and Akka publishers used a trailing
  `yield ()` in the recursive demand loop. With the built-in Future effect,
  each frame left a callback waiting for the rest of the stream to finish.
  Returning the next effect directly removes that chain. The timing runs
  use Pekko. Both adapters still use the same
  [publisher model](../modules/spoonbill/src/main/scala/spoonbill/internal/StreamPublisherMachine.scala)
  for demand, cancellation and terminal decisions.

## Experiments and failures

The exploratory runs used one user, 1,000 warmup clicks and 1,200 measured
clicks on the default JVM stack. These figures guided the changes and are
kept separate from the matched results.

| Experiment | Observation | Decision |
| --- | --- | --- |
| Skip concatenation at leaf components | At 256 rows, the original handled 914.9 and 852.1 clicks/s. The shortcut handled 958.9 and 980.2 in two alternating pairs. | Rejected. It reached 1.10× and still scanned siblings. |
| Build the handler map in one traversal | Single runs went from 926.3 to 1,718.7 clicks/s at 256 rows and from 259.4 to 1,100.7 at 512. | Kept. The smaller case missed 2× in the pilot. |
| Add direct Unicode escapes to the builder change | The 500-row Japanese page went from 455.6 to 1,404.4 clicks/s. The 50-row English control went from 2,897.4 to 2,927.9. The 256-component page reached 1,640.0. | Kept. The larger Japanese page reached 3.08× in the pilot. |

The first three pilots produced valid client measurements inside invalid
outer JSON. The plain server replied `Not found` to the optional stats query.
The evidence preserves the client measurements. The runner now uses an
empty stats object on an unsuccessful HTTP response.

**The first attempt at the longer comparison failed.** After 2,000 warmup and
3,000 measured clicks on 50 English rows, the baseline logged a
`StackOverflowError` on WebSocket detach. A diagnostic run on each build
reproduced it with the original publisher. Both stack traces repeated
`Promise.Transformation` and the built-in Future executor. All three rows
are recorded as failures even though they delivered every click.

The revised publisher completed the same session on the default stack.
A short component run checked the fixture, and a baseline run with
`-Xss8m` closed cleanly. The first complete comparison started afresh with that
stack size for **both** builds, the same click counts and trial order,
and the publisher fix in the candidate. Application defaults are unchanged.

### Review of render ownership

The first 42 runs measured 2.16× and 4.50× for 256 and 512 components,
2.96× for 500 Japanese rows and 1.95× for four clients with 256 components.
The 50-row Japanese page reached 1.65×. The English controls reached
1.02× and 1.04×.

A separate replacement test then exposed a problem on both the original
release and that candidate. A click on a paragraph ran the handlers of the
child button it replaced. The old child still belonged to the component
registry until cleanup, and the renderer copied its handlers into the
next revision before cleanup ran.

The fix uses the existing set of children marked during rendering to
collect the bindings under the component lock. Cleanup retains responsibility
for retiring obsolete instances. It no longer needs to rebuild the snapshot.
The existing frontend publication step still accepts the DOM revision and
its bindings together. No new cache, lifecycle flag or revision counter is
needed. This change concerns DOM handler selection only.

The benchmark now passes the requested layout to the renderer explicitly.
The results at the top use a fresh comparison of all seven workloads with
that fixture and the corrected snapshot. The two collections are separate.

## Correctness checks

The new [publisher regression test](../interop/pekko/src/test/scala/spoonbill/pekko/util/SpoonbillStreamPublisherSpec.scala)
requests one item at a time. After 20,000 items, one case fails the next
pull and another cancels while waiting for demand. On the default stack
the original Pekko build aborted with a stack overflow in the failure case.
The revised publishers deliver the failure once or cancel the source once.
This tests completion of a long series of individual demands. A single
unbounded request against an always-ready source has a different call pattern.

The [event test](../modules/spoonbill/src/test/scala/spoonbill/internal/ResumingViewSpec.scala)
checks two handlers per button, bubbling, replacement with ordinary elements
and selection while a new render waits for permission to publish.
The [escaping test](../modules/spoonbill/src/test/scala/spoonbill/internal/JsonEscapeSpec.scala)
checks short escapes, control characters and every code unit above printable
ASCII against the prior format.

The repository's [purity check](../scripts/check-core-purity.mjs) found no
violations in 20 core files and 56 state-machine files. The pure models
and their transition rules are unchanged. The check covers forbidden APIs
in those files. The tests above exercise the runtime ownership boundaries.

## Measurement boundaries

The [counter page](../misc/event-latency/shared/plain/bench/CounterPage.scala)
runs on the local Pekko adapter with in-memory page storage. Each client
loads the page, opens a WebSocket and clicks the increment button. All row
values change. The client checks every label on the first warmup patch,
counts the initial buttons for component pages and waits for both the
expected count and the updated event counter on every click. Each client
keeps one click outstanding. The clock stops before socket teardown.

The [runner](../misc/event-latency/measure-render.sh) uses three pairs per
workload in before/after, after/before, before/after order. The clients
share a warmup barrier and split 2,000 warmup and 3,000 measured clicks
evenly. Speedup divides the candidate median `measuredClicksPerSecond` by
the baseline median. Setup and warmup are outside that metric. The older
`clicksPerSecond` field includes them and was excluded.

An Apple M4 Max with 16 cores ran one benchmark JVM at a time on macOS
27.2.1, with Zulu 21.0.8, G1, a fixed 512 MiB heap and Node 24.12.0. The
two classpaths shared the fixture and all dependencies except the Spoonbill
runtime and Pekko adapter. No builds or tests ran during the comparison.
The host was shared. Three trials describe this run and the ranges show
its variation. These results exclude browser DOM application, remote
network delay, database access and authenticated sessions.
