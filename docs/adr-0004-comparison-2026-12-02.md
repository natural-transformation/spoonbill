# ADR 0004 comparison for Spoonbill 12.0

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

Proposed ADR status for this candidate:

```diff
-Status: measurement policy adopted. Aggregate performance acceptance for PR #34 remains unresolved. The latest full comparison, `d057488e`, fails contended delivery p99.
+Status: measurement policy adopted. The 12.0 candidate at `8888419f` passed all four workloads in separate quiet comparisons with historical main and 11.1.0. Earlier rollout measurements retain their recorded outcomes.
```
