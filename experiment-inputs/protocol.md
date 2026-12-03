### Follow-up extension experiments — protocol recorded before timing

Parent is the reviewed PR head `c2d63dc1`. Two independent prototypes preserve the existing queued Check/Call steps, guard decisions and effect handoffs.

| Prototype | Change | Primary endpoint |
| --- | --- | --- |
| Receipt | Let the pure model specify whether to record the existing state-notification token. Avoid the read of the previous volatile receipt on state callbacks. | Eight-extension delivery p99 |
| Observer | Consume default-Future Unit completions in the private lane without allocating a fresh success wrapper. Keep delayed construction, flattening and onComplete scheduling. | Sustained-backlog delivery p99; also expect fewer bytes per notification there |

**Screen.** After correctness checks and provenance verification, use the unmodified PR harness on one quiet runner. The three arms are the parent (`baseline`), receipt (`cas`, the harness's legacy label), and observer (`observer`). Run six rotating rounds of all four ADR workloads, 72 independent JVMs total. Use five seconds warmup and five seconds measured, the same JDK and dependencies, a 256 MiB G1 heap, and eight JVM-visible processors. Require at least eight available processors and one-minute load ≤2 immediately before collection. No builds or profiling in the timing window.

**Decision.** Each prototype must pass the fixture's correctness checks and every parent-relative ADR budget (throughput ≥95%, delivery p99 ≤110%, bytes/notification ≤110%). It also needs a strictly lower median p99 on its named primary endpoint, with lower p99 in at least four of six matched rounds; the observer must show lower median allocation on backlog. Report medians and ranges from every valid row, including unfavorable ones. A failed screen ends that direction.

A screen success advances to separate full four-workload comparisons against historical main and 11.1.0, using the existing three-pair release protocol for each reference. Screen results alone cannot clear the PR gate. The two prototypes will not be combined or retuned against these observations. Earlier release results retain their own verdicts.
