# Spoonbill 12.0 runtime qualification

**The ADR 0004 gate remains open at `c2d63dc1`.** The build and native-browser
jobs passed. In the historical comparison, the eight-extension workload had
a median delivery p99 of 29.6 ms on the candidate and 26.2 ms on the reference.
That is 112.98%, above the 110% ceiling of 28.82 ms. The throughput and allocation
budgets passed in that workload. Against 11.1.0, sustained backlog also missed
the p99 limit at 108.9 ms versus 93.8 ms (116.10%). The implementation and migration guide are in
[PR #70](https://github.com/natural-transformation/spoonbill/pull/70).
[Full CI](https://github.com/natural-transformation/spoonbill/actions/runs/47005324838) ·
[Runtime measurements](https://github.com/natural-transformation/spoonbill/actions/runs/47005324847)

## Final head

Each reference ran on its own quiet four-vCPU runner. The same fixture used
three alternating pairs of fresh JVMs per workload, five seconds each for
warmup and measurement, and eight JVM-visible processors. The percentages
below divide candidate medians by reference medians. Each workload requires
at least 95% of reference throughput, at most 110% of its delivery p99, and
at most 110% of its allocation per notification. [ADR 0004](adr/0004-runtime-performance-validation.md)

### Historical main

Reference `3d8c6853` ran at one-minute startup load 1.77.

| Workload | Throughput | Delivery p99 | Bytes per notification | Result |
| --- | ---: | ---: | ---: | --- |
| Independent views | 99.80% | 102.00% | 96.15% | Pass |
| Four writers, one view | 104.88% | 85.65% | 96.21% | Pass |
| Eight writers, eight extensions | 100.18% | 112.98% | 94.96% | Fail |
| Sustained backlog | 100.37% | 100.00% | 96.44% | Pass |

### Spoonbill 11.1.0

Reference `e9304607` ran at one-minute startup load 1.91.

| Workload | Throughput | Delivery p99 | Bytes per notification | Result |
| --- | ---: | ---: | ---: | --- |
| Independent views | 97.34% | 103.09% | 99.68% | Pass |
| Four writers, one view | 104.05% | 87.37% | 100.00% | Pass |
| Eight writers, eight extensions | 100.46% | 98.35% | 100.02% | Pass |
| Sustained backlog | 98.37% | 116.10% | 100.04% | Fail |

Maven returned HTTP 429 before the first 11.1.0 job could start timing.
Only that job was retried. The two references' results remain separate.
The record contains all trial values, absolute medians and ranges, loads,
fixture and classpath manifest hashes and recording hashes.
[Final-head evidence](../misc/extension-contention/evidence/2026-12-03-runtime-c2d63dc1.json)

## Earlier comparisons and the control

The preceding head, `1fc4530d`, passed both references. The only change
between it and `c2d63dc1` scoped the standard Scala CI repository settings
to sbt so that independent worker JVMs could use their original output
protocol. The benchmark implementation, dependencies and measurement workflow
were unchanged. Earlier integrated runs also missed 11.1.0-relative p99.
Each collection retains its own verdict. [Preceding head's 48 trials](../misc/extension-contention/evidence/2026-12-03-runtime-1fc4530d.json) ·
[Integrated results and experiments](https://github.com/natural-transformation/spoonbill/blob/1fc4530d6dee8382e1dbc34981e5c98d5d80db0b/docs/adr-0004-comparison-2026-12-02.md)

A separate 24-trial control on a 16-core M4 Max used **the same frozen
11.1.0 classpath in both arms**. Startup load was 1.74. The control reported
94.51% throughput for independent views, below the 95% floor. All trials
met the fixture's correctness checks. This demonstrates that the protocol
can miss a numerical threshold on identical artifacts on this host. It does
not establish what caused the GitHub p99 differences.
[Identical-classpath control](../misc/extension-contention/evidence/2026-12-03-identical-classpath-control.json)

## Interpretation

The original historical runtime and the 12.0 candidate passed the same
71 direct Future extension/lane contract tests in nine suites. The original
already implemented the relevant notification ordering, guard failure and
teardown behaviors. The shared tests omit two internal diagnostic assertions
whose accessor exists only on the later implementation. They cover the
direct measured path; transport, native-effect lifecycles and representation-
specific retention probes have separate contracts.

The actual 11.1.0 and integrated 12.0 local classpaths had identical executable
instructions, exception tables and lambda bootstrap methods in 124 inspected
classes covering the fixture, extension runtime, serial lane and Future
interpreter. Of these, 116 class files were byte-identical. The other eight
differed only in their 16-byte TASTy attributes. All 24 dependency JARs
matched. The corresponding GitHub manifests matched all inspected candidate
class hashes and 123 of 124 reference class hashes; the reference benchmark's
static entry-point forwarder differed. This evidence limits attribution to the
source changes. It does not explain JIT compilation or scheduling across JVMs.

Two candidate changes to notification queue storage were tested separately
and rejected against their predeclared promotion criteria. Neither is in the
release candidate. The earlier passes, controls and experimental results do
not override the historical p99 failure. The implementation PR remains open
without a release waiver or a change to the ADR thresholds.
