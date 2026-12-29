# Reviewing scoped hub credit and retirement

This change builds on [PR #163](https://github.com/natural-transformation/spoonbill/pull/163)
at `b3f82853`. Review the [routing code and tests](https://github.com/natural-transformation/spoonbill/commit/6312b41991f0de3965f77d069d02e87dc7c7ea97)
first. The next commit contains the measurements and runners. The
private scoped hub is the intended beneficiary. The published hub
keeps its existing interpreter.

## Why this matters

A parked producer asks whether any lane needs a value and whether
every lane has room. Previously each check walked the lane map under
the producer's lock. A single full buffer can keep the producer parked
while every other subscriber exits a read and asks for another. This
made the work per message grow quadratically with subscriber count.
A similar scan checked whether the final queued values had drained.

[StreamRoutingMachine](../modules/effect/src/main/scala/spoonbill/effect/StreamRoutingMachine.scala)
now owns the lane map, its capacity and three derived counts together.
A single-lane update adjusts only that endpoint's contribution.
The credit and terminal buffer queries take constant time. Publishing
a value still visits its destinations. Immutable map and vector updates
still have a cost.

## What to check on GitHub

1. **One owner.** In `Lanes.changed`, compare the old and new endpoints.
   Each count refers to lanes. Two waiting pulls on one lane still count
   as one demanding lane. One buffered item and twenty buffered items
   each contribute one to `buffered`. The table's constructor and copy
   stay restricted so a caller cannot change a count independently.
2. **Buffer order.** An immutable vector supplies a cheap length when a
   subscriber falls behind. Trace append, head removal, explicit drain
   and detach. Confirm that partition failure drops the queue and buffered
   failure preserves accepted values. A targeted publication touches
   only its destination.
3. **Credit.** Read `canRead` together with `readAllowed`. Preserve the
   mode-specific rules for fanout, partition and buffering. Only a
   demanding lane with enough room across the hub can resume fanout.
4. **Retirement.** In [HubMachine](../modules/effect/src/main/scala/spoonbill/effect/scoped/HubMachine.scala),
   zero buffered lanes alone cannot authorize release. Require terminal
   publication and zero in-flight reads. Stop discards the lane table
   while leaving the obligation for an outstanding read with the hub.
5. **Independent checks.** [StreamRoutingDifferentialSpec](../modules/effect/src/test/scala/spoonbill/effect/StreamRoutingDifferentialSpec.scala)
   recomputes all three counts by scanning endpoints after each event.
   [StreamRoutingMachineSpec](../modules/effect/src/test/scala/spoonbill/effect/StreamRoutingMachineSpec.scala)
   tests construction restrictions and a deep FIFO. [HubMachineSpec](../modules/effect/src/test/scala/spoonbill/effect/scoped/HubMachineSpec.scala)
   compares the actual credit and drain decisions with full scans
   through membership changes, failure, EOF and stop.

## Local review

Run these commands from the performance branch. Use the fixed base to
exclude the preceding correctness changes.

```sh
git diff b3f82853...HEAD -- modules/effect
node scripts/check-core-purity.mjs
nix develop --no-write-lock-file --command sbt --batch --supershell=false \
  -Dsbt.server.autostart=false \
  'effect/testOnly *StreamRoutingMachineSpec *StreamRoutingDifferentialSpec *StreamRoutingSelectionSpec *HubMachineSpec *HubSpec'
nix develop --no-write-lock-file --command bash misc/stream-ownership-probes/hub-credit/run.sh decisions
```

[HubCost](../misc/stream-ownership-probes/hub-credit/HubCost.scala)
executes only legal transitions. A producer with an outstanding read
publishes once. Each active subscriber exits its read and requests
the next message. One idle lane can fill its only buffer position.
Each new round starts from the same immutable snapshot. The supplied
review fixture had edited the lane map directly to inject another
message while the hub was full. That would bypass the counts and
violate the credit rule.

The [runner](../misc/stream-ownership-probes/hub-credit/run.sh) builds
`62d7dc16`, the last implementation commit before the documentation
in `b3f82853`. It compiles the two modified machines from the checkout
ahead of that build. The same test source runs in both JVMs. Leave
`PROBE_BASE` unset for a fresh build.

## Measurements and failed experiments

On JDK 21 with four JVM processors and a 2 GiB heap, the pure decision
benchmark warmed up both cases at 100 lanes, calibrated at each width
and took the median of five batches. Each number is microseconds per
publication and the subsequent subscriber events. The stalled case
has one fewer delivery because one lane buffers the value.

| Lanes | All active before | All active after | One stalled before | One stalled after |
| ---: | ---: | ---: | ---: | ---: |
| 100 | 28.2 | 37.0 | 104.0 | 47.8 |
| 300 | 305.0 | 383.4 | 487.0 | 153.6 |
| 1,000 | 638.2 | 653.3 | 4,124.1 | 459.5 |
| 3,000 | 2,311.2 | 2,312.0 | 38,796.0 | 1,586.2 |
| 10,000 | 10,446.6 | 10,332.1 | 384,459.8 | 8,193.4 |

For the end-to-end comparison, the optional mode needs the separate
round 6 review fixtures. The following assumes they are in the main
working tree.

```sh
review="$(git worktree list --porcelain | sed -n '1s/^worktree //p')/docs/pr-163-review-probes-2026-12-29-round-6"
nix develop --no-write-lock-file --command bash misc/stream-ownership-probes/hub-credit/run.sh fanout "$review"
```

The `Fill` fixture opens 1,000 lanes and leaves one idle. It times
the first 1,000 messages until the idle buffer fills. `Fanout`
uses capacity 16 and checks every delivery with all readers active.
It takes the median of three samples at each width. These are elapsed
milliseconds per message at 1,000 subscribers in one run on a shared
machine. The public implementation is a control with a different
lifetime contract.

| Runtime and case | Before | After | Public control |
| --- | ---: | ---: | ---: |
| Future, one idle | 30.846 | 1.973 | 0.137 |
| ZIO 2, one idle | Timed out | 4.885 | 1.468 |
| Future, all active | 3.337 | 3.630 | 0.113 |
| ZIO 2, all active | 3.346 | 3.656 | 1.128 |

The Future fill case ran about 15.6 times faster. Before the change,
ZIO 2 readers received 10 to 135 messages each by the 25-second
deadline. Afterward all active readers received 1,000 messages in about
4.9 seconds. A separate direct-compiler run also timed out on ZIO 2
before the change and completed at 4.838 ms/message after it. In that
run the Future fill times were 30.912 and 1.860 ms/message.

**There is no general all-active speedup.** Both all-active rows above
were slower. A second pair of Future measurements with reversed run
order gave 3.235 and 3.551 ms/message before, 3.380 and 2.951 after.
An experimental change from `updatedWith` to separate map update and
removal calls gave 3.968 and 2.907. I dropped the alternative because
the ordering changed between runs. The public control is substantially
faster. Account for subscriber lifetimes, dispatch and allocation
before considering a public migration.

## Verification

The full PostgreSQL-backed build passed 5,105 ScalaTest cases and
42 ZIO tests. Six conformance cases were canceled because the fixtures
lack the required storage capabilities. The core purity and package
checks passed. I also tested a temporary combination with the public
hub and pool fixes in PRs #164 and #165. The `effect`, `ce3`, `zio`,
`zio2` and `zioStreams` suites passed together.

I reran the supplied generated hub cases on the performance classes
with each adapter on its own classpath. All 19,434 programs passed.
An initial manual setup put ZIO 1 ahead of ZIO 2 on the classpath
and failed before starting the ZIO 2 probe. The clean rerun isolated
the adapters. The ZIO 1 churn probe left zero reads and zero links
across 34,621 visits. The last source failure produced one report.
The 795 Future hook injections all had the expected disposition.

The branch targets the PR #163 branch so reviewers can see only the
hub changes. The [Scala CI workflow](../.github/workflows/scala.yml)
runs automatically for pull requests targeting `main`. Recheck CI
when moving this change onto `main`.
