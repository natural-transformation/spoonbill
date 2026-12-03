# Spoonbill 12.0 runtime qualification

**The ADR 0004 gate passed on the final integrated head, `543f8d5b`.** All four
workloads met the throughput, delivery p99 and allocation budgets against both
references in 48 trials. PR #70 merged into `main` as `47f36d59`, which has the
same tree. The thresholds did not change and no waiver was used. The previous
head, `c2d63dc1`, failed the gate, and its record below is unchanged.
[PR #72](https://github.com/natural-transformation/spoonbill/pull/72) changed
how a serial lane settles extension steps whose default Future has already
succeeded. The implementation and migration guide are in
[PR #70](https://github.com/natural-transformation/spoonbill/pull/70).
[Runtime measurements](https://github.com/natural-transformation/spoonbill/actions/runs/47110716446) ·
[Final-head evidence](../misc/extension-contention/evidence/2026-12-03-runtime-543f8d5b.json)

## Final integrated head

Each reference ran on its own quiet four-vCPU runner. The same fixture used
three alternating pairs of fresh JVMs per workload, five seconds each for
warmup and measurement, and eight JVM-visible processors. The percentages
below divide candidate medians by reference medians. Each workload requires
at least 95% of reference throughput, at most 110% of its delivery p99, and
at most 110% of its allocation per notification. [ADR 0004](adr/0004-runtime-performance-validation.md)

### Historical main

Reference `3d8c6853` ran at one-minute startup load 1.88.

| Workload | Throughput | Delivery p99 | Bytes per notification | Result |
| --- | ---: | ---: | ---: | --- |
| Independent views | 110.05% | 99.53% | 26.97% | Pass |
| Four writers, one view | 165.41% | 35.13% | 23.46% | Pass |
| Eight writers, eight extensions | 110.64% | 80.00% | 21.84% | Pass |
| Sustained backlog | 105.56% | 98.69% | 25.00% | Pass |

### Spoonbill 11.1.0

Reference `e9304607` ran at one-minute startup load 1.90.

| Workload | Throughput | Delivery p99 | Bytes per notification | Result |
| --- | ---: | ---: | ---: | --- |
| Independent views | 106.93% | 96.85% | 25.29% | Pass |
| Four writers, one view | 199.20% | 40.12% | 24.39% | Pass |
| Eight writers, eight extensions | 108.32% | 78.96% | 22.75% | Pass |
| Sustained backlog | 106.67% | 77.08% | 25.66% | Pass |

Both workloads that failed at `c2d63dc1` passed. Eight-extension p99 was
24.8 ms against 31.0 ms on the historical reference. Backlog p99 was 73.3 ms
against 95.1 ms on 11.1.0. In both cells every candidate trial had a lower p99
than every reference trial. All 48 trials passed the fixture's correctness
checks.

Maven Central returned HTTP 429 while the first historical job downloaded
sbt, before any trial. Only that job ran again. The candidate and reference
classpath manifests match those of the `9246e147` qualification in PR #72,
which also passed both references.
[`9246e147` record](../misc/extension-contention/evidence/2026-12-03-sync-settle-9246e147.json)

## Previous head `c2d63dc1`

The gate failed at this head. The build and native-browser jobs passed. In
the historical comparison, the eight-extension workload had a median delivery
p99 of 29.6 ms on the candidate and 26.2 ms on the reference. That is 112.98%,
above the 110% ceiling of 28.82 ms. The throughput and allocation budgets
passed in that workload. Against 11.1.0, sustained backlog also missed the p99
limit at 108.9 ms versus 93.8 ms (116.10%). The protocol was the same as above.
[Full CI](https://github.com/natural-transformation/spoonbill/actions/runs/47005324838) ·
[Runtime measurements](https://github.com/natural-transformation/spoonbill/actions/runs/47005324847)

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
[`c2d63dc1` evidence](../misc/extension-contention/evidence/2026-12-03-runtime-c2d63dc1.json)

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

## Interpretation before PR #72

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
not override the historical p99 failure. The implementation PR stayed open
without a release waiver or a change to the ADR thresholds. The final head
above passed under the same rules.
