# ADR 0004 comparison for Spoonbill 12.0

The final integrated head, `543f8d5b`, passed all four workloads against both
references. PR #70 merged into `main` as `47f36d59`, with the same tree. The
sections below record each candidate in order, each with its own verdict.
[Final integrated head](#final-integrated-head)

Candidate `8888419f` passed the throughput, delivery p99 and allocation budgets
in all four workloads against both reference revisions. Each comparison used
a separate quiet GitHub-hosted VM. Each number below is the candidate median
as a percentage of its own reference median. Thresholds were 95% or higher
for throughput and 110% or lower for p99 and allocation.
[Raw trial values, medians, ranges and hashes](../misc/extension-contention/evidence/2026-12-02-spoonbill-12-qualification.json) · [Qualification run](https://github.com/natural-transformation/spoonbill/actions/runs/46988385441)

## Historical rollout reference

The reference was `3d8c6853`. The one-minute load immediately before collection was 1.74.

| Workload | Throughput | Delivery p99 | Bytes per notification | Gate |
| --- | ---: | ---: | ---: | --- |
| Independent views | 98.78% | 103.68% | 96.55% | Pass |
| Four writers, one view | 119.39% | 87.91% | 96.03% | Pass |
| Eight writers, eight extensions | 103.71% | 106.48% | 94.95% | Pass |
| Sustained backlog | 103.27% | 94.25% | 96.32% | Pass |

## Upgrade from Spoonbill 11.1.0

The reference was `e9304607`. The one-minute load immediately before collection was 1.96.

| Workload | Throughput | Delivery p99 | Bytes per notification | Gate |
| --- | ---: | ---: | ---: | --- |
| Independent views | 100.09% | 100.92% | 109.34% | Pass |
| Four writers, one view | 98.62% | 100.83% | 99.99% | Pass |
| Eight writers, eight extensions | 102.05% | 90.20% | 99.98% | Pass |
| Sustained backlog | 100.48% | 91.23% | 99.98% | Pass |

Each workload used three pairs of independent JVMs with five seconds of warmup
and five measured seconds. Pair order alternated. All 48 trials satisfied the
delivery, ordering, histogram and allocation-boundary checks. The record includes
every trial, machine details, startup and per-trial load, the fixture and
classpath manifest hashes, and the recording hashes.
[Workload definitions and collection protocol](../misc/extension-contention/README.md#120-release-comparison)

The two references answer different questions. The first is the parent of the
historical rollout. The second includes the subsequent correctness fixes and
measures the cost of upgrading an 11.1 installation. The measurements belong to
this candidate and protocol. The previously recorded failed collections remain
part of the history in [ADR 0004](adr/0004-runtime-performance-validation.md).

### Correctness scope of the historical reference

Both `3d8c6853` and the integrated candidate `e4d7db30` passed the same 71 direct
extension and lane tests in nine suites. The original implementation already
included snapshot-error redaction, per-extension last-delivered state, cleanup of
late setup results, bounded teardown, scheduling refusal handling and guard-failure
semantics. The comparison used the final contract sources with two internal
`retainedDelivery` assertions omitted on both arms because that diagnostic did
not exist on the original. Representation-specific allocation and retention
probes and transport contracts are outside this shared test set. This establishes
the tested behaviors of the direct Future workload. The historical comparison
does not qualify application transport or native-effect lifecycle changes.

## Integrated candidate

At `e4d7db30`, all 24 trials against 11.1.0 satisfied the delivery and
allocation-boundary checks. The eight-extension workload missed the delivery p99
budget. The reference median was 28.4 ms and the candidate median was 34.1 ms,
or 120.07% of the reference. The allowed maximum was 31.24 ms. Three candidate
trials measured 34.1, 41.2 and 26.7 ms. The corresponding reference trials
measured 28.4, 26.5 and 34.0 ms. Throughput was 100.23% of reference, bytes per
notification were 99.97%, and the other three workloads passed. Startup load
was 1.78 on the four-vCPU runner. The historical comparison stopped during sbt
dependency resolution after HTTP 429 responses, before it collected a trial.
[Integrated measurements](../misc/extension-contention/evidence/2026-12-03-spoonbill-12-integrated.json) · [Run](https://github.com/natural-transformation/spoonbill/actions/runs/46995778366)

The benchmark fixture, extension runtime, serial lane, Future interpreter and
dependency JARs had identical class or JAR hashes in the two candidate
collections. The failure applies to the integrated run. The data do not
establish a cause or support pooling the two collections.

## Queue publication experiment

A separate 36-trial comparison on a 16-core M4 Max tested publishing a
notification's existing check and callback steps with one queue operation.
The experiment preserved per-step scheduling and passed 183 correctness tests.
Startup load was 1.67. The original, unmodified integrated build also ran in
this collection. Against 11.1.0, its eight-extension p99 was 101.78% while its
contended p99 was 111.88% and contended throughput was 92.40% of the reference
(floor 95%). The queue-publication candidate measured 100.89% and 112.33%
for those p99 cells, with contended throughput at 98.27%. Its contended p99 exceeded the 110% ceiling,
so the change stays out of the release. All 36 trials are retained separately
from the GitHub measurements. [Protocol, source change and raw data](../misc/extension-contention/evidence/2026-12-03-queue-publication-comparison.json)

## Historical comparison after resolver repair

At `259de3e1`, both references compiled from Maven Central. Against the
original rollout reference, all four workloads met the ADR budgets. Throughput
ranged from 100.95% to 122.17% of reference, delivery p99 from 87.70% to
102.01%, and allocation from 95.00% to 96.35%. The startup load was 1.79.

The independent 11.1.0 collection on the same candidate missed delivery p99
in the contended (230.48%) and eight-extension (111.23%) workloads. Its
startup load was 1.81. All four throughput and allocation comparisons passed.
The resolver and reporting changes left the measured runtime implementation
unchanged. This collection supplements the previous 11.1.0 result; the
two-reference qualification failed. [All 48 rows and both verdicts](../misc/extension-contention/evidence/2026-12-03-spoonbill-12-historical-and-upgrade.json) · [Run](https://github.com/natural-transformation/spoonbill/actions/runs/47001589225)

## Compact queue entries

A final 36-trial diagnostic tested keeping the same steps in one queue entry
per multi-handler notification. Four or nine logical steps occupied one entry
and retained the existing per-step effect and scheduling boundaries. The
candidate passed 187 focused correctness tests, including asynchronous guard
denial with several handlers. Startup load on the 16-core M4 Max was 1.98.

All four candidate workloads met the 11.1.0-relative numerical budgets. For
eight extensions the candidate used 95.06% of the unmodified integrated build's
bytes per notification. Its p99 was 101.79% of that same build, missing the
predeclared requirement to improve the targeted tail latency. The unmodified
build also met the four 11.1.0-relative numerical budgets in this particular
collection. The compact representation remains experimental. This diagnostic
does not qualify a production change or supersede the earlier misses.
[Protocol, source change and raw data](../misc/extension-contention/evidence/2026-12-03-compact-notification-group.json)

## Synchronous settle of lane steps

The change stops observing a lane step whose default Future has already
succeeded. Each candidate opened a new collection, and the `c2d63dc1` verdicts
stand. The predeclared theory was that p99 in the eight-extension and backlog
workloads contained young GC pauses. One predeclared qualification run measured
each candidate against both references, each on its own runner.

| Workload | `3691784c`, historical p99 | `3691784c`, 11.1.0 p99 | `9246e147`, historical p99 | `9246e147`, 11.1.0 p99 |
| --- | ---: | ---: | ---: | ---: |
| Independent views | 92.16% | 94.56% | 95.50% | 86.39% |
| Four writers, one view | 40.67% | 32.68% | 56.82% | 25.60% |
| Eight writers, eight extensions | 78.52% | 74.02% | 68.96% | 62.35% |
| Sustained backlog | 89.23% | 63.71% | 72.06% | 92.30% |

- **First candidate `3691784c`:** passed both comparisons. In every cell each
  candidate trial had a lower p99 than each reference trial, and GC pauses per
  measurement fell from 7 to 2 and from 5 to 1 in the two target workloads.
- **Corrected candidate `9246e147`:** follows a review finding. A custom
  effect's null result must reach its `runAsync`. The correction did not change
  the default Future path. Its local screen missed four-writer throughput at
  90.30% of the parent, because two parent JVMs ran in a fast mode; that failure
  stands. The maintainer chose to run the qualification anyway, and it passed
  both comparisons.
- **Both candidates:** throughput was 105.85% to 168.45% of the references, and
  bytes per notification 21.74% to 27.53%.
- **One overlap:** in the backlog against 11.1.0 for `9246e147`, one candidate
  trial was above the lowest reference trial.

[Mechanism and results](../misc/extension-contention/README.md#settling-lane-steps-that-have-already-succeeded) ·
[First candidate's record](../misc/extension-contention/evidence/2026-12-03-sync-settle.json) ·
[Corrected candidate's record](../misc/extension-contention/evidence/2026-12-03-sync-settle-9246e147.json) ·
[First run](https://github.com/natural-transformation/spoonbill/actions/runs/47089863303) ·
[Corrected run](https://github.com/natural-transformation/spoonbill/actions/runs/47106372462)

## Final integrated head

PR #72 merged into the PR #70 branch as `543f8d5b`. That head also contains
`main` up to `9ed3ff91`. One run of the release comparison measured it
against both references, each on its own runner. All four workloads met the
throughput, delivery p99 and allocation budgets in both comparisons.

| Workload | Historical p99 | 11.1.0 p99 |
| --- | ---: | ---: |
| Independent views | 99.53% | 96.85% |
| Four writers, one view | 35.13% | 40.12% |
| Eight writers, eight extensions | 80.00% | 78.96% |
| Sustained backlog | 98.69% | 77.08% |

- **Other budgets:** throughput was 105.56% to 199.20% of the references, and
  bytes per notification 21.84% to 26.97%.
- **The two cells that failed at `c2d63dc1`:** eight extensions against the
  historical reference and the backlog against 11.1.0. In both, every
  candidate trial had a lower p99 than every reference trial.
- **Same measured code:** the candidate and reference classpath manifests
  match those of the `9246e147` run.
- **One retry:** Maven Central returned HTTP 429 while the first historical
  job downloaded sbt, before any trial. Only that job ran again.

PR #70 then merged into `main` as `47f36d59`, which has the same tree as
`543f8d5b`.
[Final head's record](../misc/extension-contention/evidence/2026-12-03-runtime-543f8d5b.json) ·
[Qualification summary](adr-0004-release-qualification-2026-12-03.md) ·
[Run](https://github.com/natural-transformation/spoonbill/actions/runs/47110716446)
