# Reviewing scoped hub credit and retirement

This change builds on [PR #163](https://github.com/natural-transformation/spoonbill/pull/163)
at `d5ffe175`. The round 8 parent includes the CE3 handoff correction
and reporter regression. The routing code is unchanged. Review the
[routing code and tests](https://github.com/natural-transformation/spoonbill/commit/6312b41991f0de3965f77d069d02e87dc7c7ea97)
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

Run these commands from the performance branch. Compare with its
round 8 parent to exclude the preceding correctness changes.

```sh
git diff d5ffe175...HEAD -- modules/effect
git diff 7fdeb5be...HEAD -- docs/scoped-hub-credit-review-guide.md misc/stream-ownership-probes/hub-credit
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

**The short all-active trial was slower.** It measured 60 messages
per lane at this width. A second pair of Future measurements with reversed run
order gave 3.235 and 3.551 ms/message before, 3.380 and 2.951 after.
An experimental change from `updatedWith` to separate map update and
removal calls gave 3.968 and 2.907. I dropped the alternative because
the ordering changed between runs. The public control is substantially
faster. Account for subscriber lifetimes, dispatch and allocation
before considering a public migration.

### Longer all-active trials

The round 7 review added Cats Effect 3 and used a longer steady run.
`SteadyMain` opens all readers before timing, uses capacity 16 and
verifies the delivery count. It measures 300,000 deliveries after
three warmups of about 75,000 each. At 1,000 pages this gives 300
messages per page. Each entry below is elapsed microseconds per
message per page. The baseline uses the router in `b3f82853` and the
updated case uses the router in `7fdeb5be`.

| Pages | CE3 before | CE3 after | ZIO 2 before | ZIO 2 after |
| ---: | ---: | ---: | ---: | ---: |
| 30 | 2.2 | 2.0 | 1.8 | 1.7 |
| 100 | 3.3 | 2.0 | 1.9 | 2.0 |
| 300 | 6–7 | 1.8 | 1.8 | 1.9 |
| 1,000 | 20–31 | 2.0 | 6–7 | 2.0 |

Those are the reviewer's measurements. I repeated the comparison
with four JVM processors and a 3 GiB heap using the runner below.
Each measurement used a new JVM. The runner compiles only the two
machines against the same `62d7dc16` baseline in both cases.

| Pages | CE3 before | CE3 after | ZIO 2 before | ZIO 2 after |
| ---: | ---: | ---: | ---: | ---: |
| 30 | 2.56 | 2.01 | 1.72 | 1.80 |
| 100 | 3.24 | 1.94 | 1.83 | 1.93 |
| 300 | 6.01 | 1.87 | 1.76 | 1.72 |
| 1,000 | 18.87 | 1.97 | 5.25 | 1.88 |

The CE3 benefit was visible by 100 pages. ZIO 2 showed a substantial
improvement at 1,000. At that width the measured speedups were 9.6×
and 2.8× respectively. The review found no consistent all-active win
on Future or ZIO 1. Scheduling can let even active readers fall behind
briefly. The threshold depends on the runtime and workload.

```sh
review="$(git worktree list --porcelain | sed -n '1s/^worktree //p')/docs/pr-163-and-166-review-probes-2026-12-29-round-7"
nix develop --no-write-lock-file --command bash misc/stream-ownership-probes/hub-credit/run.sh pages "$review"
```

The optional arguments after the review directory select runtimes,
widths and order, for example `"ce3 zio2" "100 1000" "updated baseline"`.

The reviewer also tried rebuilding the lane table in one pass per
message. It saved up to 44% on isolated decisions but only 0–7% in
the running hub. I left that experiment out of the implementation.
Round 5 was faster in the review's earlier Future and ZIO 2 measurements.
That comparison includes changes in lifetime and failure handling.

## Verification

The round 8 review approved the existing routing changes. The
[executor measurements](scoped-stream-core-review-guide.md#remaining-limits)
concern the entire scoped traversal, including acquisition and release.
Improving hub credit alone cannot remove those sequential queue turns.
The [public registration changes](https://github.com/natural-transformation/spoonbill/pull/167)
remain on their own branch.

On the round 8 parent, the targeted effect and adapter checks passed.
An initial full build overlapped two other test servers and hit local
socket bind failures in the JDBC module. All other modules passed.
The isolated `securityJdbc/testFull` rerun passed 543 cases. Across
the runs, 5,114 ScalaTest cases and 42 ZIO tests passed, with six
fixture-dependent cases canceled. Core purity and package checks passed.

I also checked failure delivery on a temporary combination of PRs
#163 through #167. In 54,765 randomized pages with 40,010 injected
failures, the probe found zero ownership mismatches. It tracked
two limitations separately. The host interrupted a caller 55 times
after the engine had handed off an error, and two injected failures
never reached the engine. CE3 printed zero duplicate traces.

After incorporating the round 7 changes from `bbbed5c7`, the full
PostgreSQL-backed build passed 5,111 ScalaTest cases and 42 ZIO tests.
Six cases were canceled for unsupported storage fixture capabilities.
Core purity and package checks passed. The two optimized machines are
unchanged from `7fdeb5be`.

I ran the round 7 differential fixture on the two reviewed heads.
It compared 748,528 router histories with 25,825,286 events and
533,894 hub histories with 21,089,226 events. There were zero
differences, including buffer contents, counts, delivery, error
reporting and release. The fixture also tries event orders that the
interpreter would never produce.

I also combined this branch's effect classes with the adapters from
[PR #167](https://github.com/natural-transformation/spoonbill/pull/167)
on isolated classpaths. The initial local harness omitted the classpath
preparation step and stopped before running any probes. After preparing
the four classpaths, the round 7 shared-cursor probe exercised 80,989
pages and 1,931,256 values with zero mismatches. The round 6 generated
hub probe found zero differences in 17,966 programs. The concurrent
stop probe ended all 921,451 pages across 13 operations without leaving
an open handle. These checks cover the stream engine and adapters.
They do not exercise browser transports.

At `7fdeb5be` I also tested a temporary combination with the public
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
