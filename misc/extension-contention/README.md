# Extension runtime performance evidence

This fixture measures the actual `ExtensionRuntime` under concurrent writers,
backlog and bounded callback work. It is a synthetic runtime comparison, not an
HTTP/browser measurement or a prediction of application throughput.

[ADR 0004](../../docs/adr/0004-runtime-performance-validation.md) records the
measurement policy and current acceptance status. The
[final main comparison](evidence/2026-11-17-final-main.json) retains all 24 original
rows and six contended confirmation rows: the full gate failed at **93.50%**
contended throughput; the repeat measured **99.23%** and supplemental pooling
**95.19%**. The repeat does not replace the failure or establish aggregate
acceptance. A later full comparison of `d057488e` is retained separately in
[2026-11-18 evidence](evidence/2026-11-18-d057488e-main.json): contended delivery
p99 is **118.39%** of main, so that gate also fails. It is not pooled with the
earlier rows. Historical results below retain their original scope and sources.
The `d806539c` JSON keeps `fullComparison.rawRows` and
`contendedConfirmation.rawRows` separate because their trial labels repeat;
pooling is reported only for the contended statistic, not as a new four-cell gate.

## Delivery progress on current main

The baseline and candidate both include the correctness fixes in `ba9cd772`.
The candidate moves the delivery worker’s progress into a separate atomic
reference. This moves the writes off the runtime object. The JVM determines
physical cache-line placement, including after garbage collection. Both
builds ran the same fixture. All 36 trials passed its callback
count, per-writer order, backlog, teardown and histogram checks.

Three pairs per workload met the throughput, delivery p99 and allocation
budgets against that parent. Four-writer p99 was 0.701 ms on main and 0.705 ms
on the candidate. In six separate pairs of that workload, median p99 moved
from 0.837 to 0.7045 ms (lower in four pairs), throughput rose 4.75% and
allocation stayed within 0.01%. The ranges overlap. The one-minute load at
startup was 9.74, above the release cutoff of 2.00. The collections are
diagnostic and each is reported separately.
[Trial data, artifact hashes and paired results](evidence/2026-11-24-extension-delivery-progress.json)

For independent views, the candidate allocated 977.50, 1,072.03 and 977.98
bytes per notification across the three JVMs. Main ranged from 1,071.21 to
1,072.33. The reported 91.22% is the ratio of their medians. The cause of
the lower allocation in two candidate trials remains unverified.

## Waking a busy lane in 11.0.0

A writer enqueues its work and calls `wake()`. When a worker already owns the
lane, the candidate skips the queue inspection and the attempt to claim it.
An idle lane still requires a successful compare-and-set to schedule a worker,
and the worker still checks for arrivals when it gives up ownership.

In the six-round screen against the 11.0.0 release, the four-writer workload
delivered 11.5% more notifications per second and median delivery p99 fell
from 0.662 to 0.508 ms. In an independent three-pair confirmation, throughput
rose 12.9% and p99 fell from 0.637 to 0.518 ms. All four workloads met the
throughput, p99 and allocation budgets. The eight-extension workload's median
p99 rose from 22.7 to 23.1 ms. Both runs were diagnostic, with startup loads
of 5.03 and 4.48. The fixture checks callback order, delivery counts, backlog
drain and teardown in every JVM. [Measurements and source identities](evidence/2026-11-25-serial-lane-wake.json)

## Recording the last state received by each handler

The interpreter publishes the immutable state notification that the handler
entered. The pure extension machine selects this token and resolves the last
state during teardown. An entered state whose value is null remains distinct
from a handler that entered no state callback. Message callbacks preserve
the previous state.

The three-arm diagnostic compared released 11.0.0, the busy-lane change above,
and that change plus notification reuse. Relative to the busy-lane change,
median allocation fell from 1,065.52 to 1,017.12 B/notification for three
handlers on one view, and from 2,377.43 to 2,249.68 for eight handlers.
All three pairs in each workload showed lower allocation. The combined
candidate met all four workloads’ budgets against both comparison builds.

Evidence verification briefly overlapped one independent-view trial.
A separate nine-JVM comparison retained all three arms and also met the
budgets. Relative to the busy-lane change, independent-view p99 fell from
2.542 to 2.489 ms in the original run and rose from 2.382 to 2.524 ms
in the separate check. The allocation saving repeated in both.
[All trials and the separate control](evidence/2026-11-25-extension-received-state.json)

## Settling lane steps that have already succeeded

With the default Future instance, the lane no longer observes a step whose
Future has already succeeded. Such a step has nothing to report and nobody to
resume, so the worker goes on with the next step. Before, each step allocated
a flattening promise, an `onComplete` transformation, a callback, a `Right`
and its handoff `AtomicInteger`. A failed, pending or null result, a handler
that throws and the instrumented Future instances keep the original path.
Every result of a custom effect, null included, is observed through that
instance's `runAsync`.

The change targets the delivery tail through garbage collection. A young GC
pause delays every notification in flight. In this closed-loop fixture their
share of all notifications is about the window times the bytes per
notification, divided by the bytes allocated per young-generation cycle. At
`c2d63dc1` that share was about 2.9% for eight extensions and 5.7% for the
backlog workload. Both are above 1%, so p99 contained GC pauses. The
predictions recorded before timing: at least 50% fewer bytes per
notification and at least half the GC pauses in every workload, and no
workload with lower throughput.

Two candidates were measured, each with a diagnostic screen against
`c2d63dc1` on a 16-core M4 Max and one release qualification. Each
qualification ran the steps of the
[release comparison](../../.github/workflows/runtime-release-comparison.yml)
on the candidate commit, each reference on its own runner, three alternating
pairs per workload.

**First candidate `3691784c`.** Its screen met the ADR budgets in all four
workloads, with 23–26% of the parent's bytes per notification. Its
qualification passed both comparisons. In all eight cells every candidate trial
had a lower p99 than every reference trial. GC pauses per measurement fell from
7 to 2 for eight extensions and from 5 to 1 for the backlog.
[Protocol and all trials](evidence/2026-12-03-sync-settle.json) ·
[Qualification run](https://github.com/natural-transformation/spoonbill/actions/runs/47089863303)

**Corrected candidate `9246e147`.** A review found that the first candidate
also read a null result of a custom effect as "already succeeded". Such an
effect could use null as its `never`, so the lane would advance past a handler
that never completes. The correction leaves the default Future path as it was.

Its screen did not pass. Four-writer throughput was 90.30% of the parent,
below the 95% floor, because two of the parent's three JVMs ran at about
3.5M notifications/s in that workload. A supplemental four-writer diagnostic
rotated the parent and both candidates over six rounds. Their median rates were
2.849, 3.140 and 3.195 million notifications/s. The parent's fast mode occurred
in 2 of its 12 JVMs. One possible explanation for the candidates' rates is that
the lane catches up with the four writers and needs more wake-ups. Testing that
explanation would require measuring lane idleness and wake-ups. The failed screen
stands; the maintainer chose to run the decisive qualification anyway. It
passed both comparisons:

| Workload | Historical `3d8c6853`: throughput, p99, bytes | 11.1.0 `e9304607`: throughput, p99, bytes |
| --- | --- | --- |
| Independent views | 107.98%, 95.50%, 24.51% | 123.11%, 86.39%, 27.53% |
| Four writers, one view | 168.45%, 56.82%, 23.46% | 167.09%, 25.60%, 24.40% |
| Eight writers, eight extensions | 110.32%, 68.96%, 21.86% | 108.54%, 62.35%, 22.76% |
| Sustained backlog | 106.63%, 72.06%, 24.95% | 105.85%, 92.30%, 25.77% |

The startup loads were 1.83 and 1.98. In seven cells every candidate trial had
a lower p99 than every reference trial. In the backlog against 11.1.0 one
candidate trial, 94.6 ms, was above the lowest reference trial, 93.7 ms. Two of
the three candidate JVMs there had p999 above 125 ms with one GC pause each, so
on that runner part of the tail is not GC. All trials of both qualifications
passed the fixture's count, order, drain, allocation-boundary and histogram
checks.
[Protocol, screen, diagnostic and all trials](evidence/2026-12-03-sync-settle-9246e147.json) ·
[Qualification run](https://github.com/natural-transformation/spoonbill/actions/runs/47106372462)

**Merged head `543f8d5b`.** One more run of the release comparison measured
the head that merged into `main`. Its candidate and reference classpath
manifests match those of the `9246e147` run, and it passed both comparisons
again. GC pauses per measurement fell from 7 to 2 for eight extensions
against the historical reference and from 5 to 1 for the backlog against
11.1.0. [Results](#120-release-comparison)

## Workloads and controls

Each fresh JVM uses G1, a 256 MiB heap and `ActiveProcessorCount=8`. Five-second
warmup precedes five seconds of writing; admitted notifications drain before the
measurement ends. Three pairs per workload alternate order. The processor flag
is a JVM hint, not CPU affinity. Avoid concurrent builds or profiling during
comparative collection and record other host load.

| Scenario | Views | Writers | Extensions/view | Window/view | CPU work/callback |
| --- | ---: | ---: | ---: | ---: | ---: |
| isolated | 16 | 16 | 3 | 32 | 1 microsecond |
| contended | 1 | 4 | 3 | 1,024 | none |
| extensions | 1 | 8 | 8 | 2,048 | 1 microsecond |
| backlog | 1 | 4 | 3 | 8,192 | 2 microseconds |

Callback work is a bounded spin. Every callback checks its writer's sequence;
missing, duplicated or reordered delivery fails the run. The last callback
releases an in-flight permit. Counts, bounded backlog and teardown must pass;
closing a socket cannot hide pending callbacks. Smoke runs check these controls
but their metric magnitudes are not comparative evidence.

The JDK 21 total-allocation counter includes fixture and all JVM-thread overhead;
it is not an allocation-site profile. It can temporarily omit exiting threads
([OpenJDK implementation](https://raw.githubusercontent.com/openjdk/jdk21u/jdk-21.0.8%2B9/src/hotspot/share/services/management.cpp)).
The fixture waits for producer startup, keeps producers and workers alive through
sampling, and requires total allocation to include producer-local deltas in both
warmup and measurement. Older post-join allocation rows remain provisional. The
analyzer rejects mixing boundary protocols; the gate requires
`producers-alive-through-sample`.

Delivery latency spans the `state` call through the last callback. Admission
latency measures that call, excluding permit wait. Histograms give upper bounds
with 1-microsecond buckets below 10 ms and 100-microsecond buckets thereafter;
overflow is rejected. Throughput includes backlog drain. Teardown is outside the
resource window but must finish. JFR `GCPhasePause` events provide pauses within
the measured interval. Raw recordings stay local because they may include process
metadata; retained hashes identify them.

## Reproduction

Pin both revisions and validate their contracts separately. Use the applicable
repository-local Nix flake for preparation, execution and analysis:

```sh
nix develop --no-write-lock-file --command bash misc/extension-contention/prepare.sh \
  /path/to/reference /tmp/runtime-check/reference.txt --runtime-only
nix develop --no-write-lock-file --command bash misc/extension-contention/prepare.sh \
  /path/to/candidate /tmp/runtime-check/candidate.txt --runtime-only
nix develop --no-write-lock-file --command bash misc/extension-contention/run.sh \
  /tmp/runtime-check/reference.txt /tmp/runtime-check/candidate.txt \
  /tmp/runtime-check/new-comparison 3 5
nix develop --no-write-lock-file --command node misc/extension-contention/analyze.mjs \
  /tmp/runtime-check/new-comparison 3
nix develop --no-write-lock-file --command node misc/extension-contention/check-gate.mjs \
  /tmp/runtime-check/new-comparison/summary.json
```

`prepare.sh` uses temporary sbt source settings; it changes no build or runtime
file. Default mode also compiles contract tests; `--runtime-only` compiles only
the fixture and does not replace correctness validation. Use the same mode on
both sides. Freeze class directories and local JARs before collection; do not
recompile them while their exported classpaths are in use. New output directories
preserve failed and unfavorable runs. A one-pair, two-second invocation provides
eight smoke rows; only the full comparison supplies gate metrics.

The analyzer accepts per-trial files or a combined `trials.jsonl`, checks complete
matched workloads and reports per-version medians/ranges. `check-gate.mjs` requires
at least three trials per version and all four workloads: throughput ≥95%, delivery
p99 ≤110% and allocation ≤110% of the reference, plus the corrected sampling
boundary. Its `baseline`/`main` labels mean the explicitly recorded reference,
not automatically the repository's current main. Do not mix data after inspecting
results or use a passing repeat to overwrite a failed comparison.

An optional sixth `run.sh` argument supplies a third classpath and a seventh names
it (`locked` by default). This collects 36 rows in three rotating orders; analyze
with `3 baseline,cas,locked` (or the chosen third label). Workloads and controls
are unchanged. Report each workload and candidate separately.

## Experiments excluded from PR #47

The follow-up compared handoff changes, direct admission tokens and Future
completion shortcuts. The [failed-experiments note](../../docs/failed-extension-performance-experiments-2026-11-25.md)
records the failed checks, the allocation and latency tradeoffs, and the
results of the independent fallback and backend tests.

## Historical diagnostics and evidence

`StateCellRetryBenchmark` supports the CAS implementation through `18548af3`,
not later ownership-split designs. On that pinned checkout, prepare with
`--with-cas-retries`, then run `spoonbill.internal.StateCellRetryBenchmark` in Nix
with arguments `writers extensions maximum-waiting writes-per-writer` (for
example `4 3 1024 25000`). It counts transition-function attempts minus successful
calls using one consumer and bounded producers. It omits handlers, handler tables
and effect scheduling; its counts are not runtime retry counts and its timing is
not delivery latency. The monitor baseline has no corresponding CAS-retry count.

Retained evidence files:

- [Corrected live-producer pilot](evidence/2026-11-17-live-allocation/), a pass for
  that historical source, not final-rollout acceptance.
- [Final main comparison and confirmation](evidence/2026-11-17-final-main.json),
  the `d806539c` result described in ADR 0004.
- [Fresh `d057488e` comparison](evidence/2026-11-18-d057488e-main.json). Contended
  delivery p99 misses the guide; aggregate acceptance remains unresolved.
- [Delivery progress compared with its parent](evidence/2026-11-24-extension-delivery-progress.json).
  All four workloads met the parent-relative budgets in a diagnostic run.
- [Waking a busy lane](evidence/2026-11-25-serial-lane-wake.json). Both the screen and the four-workload confirmation use the 11.0.0 release.
- [Last state received by each handler](evidence/2026-11-25-extension-received-state.json). The parent and combined candidate are compared separately with v11.0.0.
- [Failed extension performance experiments](evidence/2026-11-25-failed-experiments.json).

Intermediate exploratory screens and variant patches from earlier pilot iterations
were pruned before merge.
## 12.0 release comparison

The release workflow runs two independent comparisons. The historical reference
is `3d8c6853`, the parent of the original rollout in ADR 0004. The upgrade
reference is `e9304607`, the tagged 11.1.0 release, which includes later
extension and stream correctness fixes. Only the latter establishes the cost
of upgrading from 11.1. The recorded candidate is the exact PR head.

Build the same fixture against both versions in each pair. The runner must
reach a one-minute load of 2 or less before starting. Use the four configurations
above and three alternating pairs per configuration, with five seconds each
for warmup and measurement. Each trial has its own JVM. Retain every trial,
its load observations and recording hash. Analyze the historical and upgrade
comparisons separately with `check-gate.mjs`. For each comparison, all four
workloads must independently meet the throughput, delivery p99 and allocation
budgets in ADR 0004. A later repeat is supplemental evidence. A changed
candidate opens a new collection.

The final head of PR #70, `543f8d5b`, passed both comparisons. `main`
received it as `47f36d59`, with the same tree. Startup loads were 1.88 and
1.90:

| Workload | Historical `3d8c6853`: throughput, p99, bytes | 11.1.0 `e9304607`: throughput, p99, bytes |
| --- | --- | --- |
| Independent views | 110.05%, 99.53%, 26.97% | 106.93%, 96.85%, 25.29% |
| Four writers, one view | 165.41%, 35.13%, 23.46% | 199.20%, 40.12%, 24.39% |
| Eight writers, eight extensions | 110.64%, 80.00%, 21.84% | 108.32%, 78.96%, 22.75% |
| Sustained backlog | 105.56%, 98.69%, 25.00% | 106.67%, 77.08%, 25.66% |

In seven of the eight cells every candidate trial had a lower p99 than every
reference trial; in the historical independent-view cell the ranges overlap.
Maven Central returned HTTP 429 while the first historical job downloaded
sbt, before any trial, and only that job ran again. Earlier heads keep their
own verdicts. [All trials and both attempts](evidence/2026-12-03-runtime-543f8d5b.json) ·
[Qualification summary](../../docs/adr-0004-release-qualification-2026-12-03.md) ·
[Run](https://github.com/natural-transformation/spoonbill/actions/runs/47110716446)
