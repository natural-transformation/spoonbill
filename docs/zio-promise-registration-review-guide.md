# Reviewing effectful callback registration

This PR builds on [PR #163](https://github.com/natural-transformation/spoonbill/pull/163)
at `30a4e5ad`. It can be reviewed independently of the hub optimization.
It covers the six built-in implementations of
[`Effect.promiseF`](../modules/effect/src/main/scala/spoonbill/effect/Effect.scala).
The synchronous `promise` API has its own [registration rules](scoped-stream-core-review-guide.md#round-7).

## Round 10

Start with the [table ownership change](https://github.com/natural-transformation/spoonbill/commit/0e22f5b255f392bf8fa9d3672f3bf01cac8480d9).
The adapter owns registration. [AsyncTable](../modules/effect/src/main/scala/spoonbill/effect/AsyncTable.scala)
owns a key and the right to publish its result. Even a protected
factory can restore interruption or join a canceled loader. One
supervisor can interrupt both the loader and the caller. In these
cases recovery can miss the factory exit.

| Action | Who may settle the entry |
| --- | --- |
| First fill on an absent key | The new fill receives an identity in the waiting entry. Readers join that entry without taking ownership. |
| Normal success or failure | Only the matching fill publishes and takes the waiting callbacks. |
| Exit before publication | The registration finalizer settles the matching entry with one cancellation failure. All its readers share it. The owner's native cancellation can still propagate. |
| Explicit publication | The explicit result wins. A displaced factory sees a conflict on success and keeps its own error on failure. Its identity is forgotten when it exits. |
| Removal | Current waiters receive `RemovedBeforePutException`. A late owner cannot populate an absent key or interfere with a new entry. |

This changes the previous behavior after removal. Reusing the key
requires a fresh fill or an explicit put. An earlier plain `get` still
creates a wait for explicit publication. The release runs inside
registration, where it stays with the factory on CE2 and Monix even
when the caller leaves early.

Review [ZioTableFillSpec](../misc/zio-error-mapping-tests/ZioTableFillSpec.scala)
on both versions and the replacement cases in
[AsyncTableLifecycleSpec](../modules/effect/src/test/scala/spoonbill/effect/AsyncTableLifecycleSpec.scala).
Four cases failed against the old table. A removed key reappeared, old
success and failure could reach a replacement's readers, and a fresh
explicit put could be mistaken for a conflict with the original fill.
The [ZIO recovery change](https://github.com/natural-transformation/spoonbill/pull/168)
uses a conservative test for external interruption. With it, the
same-supervisor and direct-interruption probes still need the table
finalizer. All 60 settlement checks completed with both changes.

The focused run passed 61 checks across the six built-in adapters.
With three seconds per randomized workload on each cancelable runtime,
the round 8 replay recorded 585,020 registration schedules and 483,988
table schedules with zero mismatches. Every adapter recovered a throw
and completed 40 further calls. These random tests cover the original
registration rules. The gated tests above cover the new ownership races.

## Round 8

Start with the [adapter changes and regression tests](https://github.com/natural-transformation/spoonbill/commit/95e200a15ecaa33806c23e8a52fb271f8182e6c0).
The common rule is that external cancellation cannot cut off a
registration that has started. A waiting caller can recover a nonfatal
throw during construction or a registration failure before an answer.
Register one callback and supply at most one answer.

| Runtime | May the caller continue before registration ends? | What happens if registration fails after replying? |
| --- | --- | --- |
| [Future](../modules/effect/src/main/scala/spoonbill/effect/Effect.scala) | No. Construction is strict and the resulting Future waits for registration. | Registration failure wins. |
| [CE3](../interop/ce3/src/main/scala/spoonbill/cats/IO3Effect.scala), [ZIO 1](../interop/zio/src/main/scala/spoonbill/zio/ZioEffect.scala), [ZIO 2](../interop/zio2/src/main/scala/spoonbill/zio/Zio2Effect.scala) | No. The calling fiber masks external cancellation until registration ends. | Registration failure wins. |
| [CE2](../interop/ce2/src/main/scala/spoonbill/cats/package.scala), [Monix](../interop/monix/src/main/scala/spoonbill/monix/MonixTaskEffect.scala) | Yes. A reply can win and a canceled caller can leave. Registration continues independently. | A delivered reply stands. The runtime can report the late failure. |

1. Trace the registration function itself as well as the effect it
   returns. CE3 3.3.12 needs `IO.defer` to catch a throw while building
   that effect. In ZIO, `delayAsync` lifts construction failures through
   the application's error mapping. Explicit defects in returned ZIO
   effects keep their existing meaning. Future returns a failed value
   that the caller can handle even when registration throws immediately.
2. On CE2 and Monix protect registration alone. CE2 also needs an
   explicit error reply when registration fails. Joining as on ZIO
   would hold up the deadline in `SessionsService.required` when
   `runAsync` executes a blocking operation inline. The reviewer's
   rejected variant took a second to return a 100 ms timeout.
   A finalizer can still run concurrently with registration on these
   two runtimes. It cannot safely reclaim something registration uses.
3. [RegistrationContract](../modules/effect/src/test/scala/spoonbill/effect/RegistrationContract.scala)
   checks returned and thrown failures and drives a deadline separately
   from the blocked check. The CE2 and Monix subclasses exercise inline
   blocking, early replies and an interrupted table fill. The other
   adapters use their blocking pools. The [build](../build.sbt) shares
   these cases through test-only dependencies. [FutureInstanceSpec](../modules/effect/src/test/scala/spoonbill/effect/FutureInstanceSpec.scala)
   calls the strict adapter directly, without wrapping it in another effect.

## What can go wrong

The first `AsyncTable.getFill` caller for an absent key installs the
waiting entry and runs the factory during registration. The old ZIO
adapters forked the registration. The caller could leave, interrupt the
child and leave the key waiting with nobody to publish its result.
An early answer could also let the caller finish while the child was
still working. Which result won if the child then failed depended on
scheduling.

### Who owns each decision on ZIO

| Responsibility | Owner | Rule |
| --- | --- | --- |
| Registration | Calling fiber | Run the function and its returned effect with external interruption masked. Only successful completion permits a reply. |
| Answer | One fresh promise per execution | The first callback stores the original `Either`. Ignore duplicates. An early answer cannot make a failed registration succeed. |
| Wait | Calling fiber | Restore its incoming interruption status. An interrupted wait can leave without receiving a reply. |
| Key | [AsyncTable](../modules/effect/src/main/scala/spoonbill/effect/AsyncTable.scala) | The entry grants one publication right per fill. Only the matching fill or an explicit publication may settle it. |
| Navigation | [ComponentInstance](../modules/spoonbill/src/main/scala/spoonbill/internal/ComponentInstance.scala) | Read and route before registration. A still-live owner must admit a write. The lease protects the write and notification. The render owns confirmation. |

**ZIO compatibility.** An external interruption can now wait for registration
to finish. A caller that replies and then fails registration gets that
failure. Changes to fiber-local values during registration now stay with
the caller. Keep the work bounded. In particular, bound a slow factory
at its source. A deadline around the whole call cannot terminate
uninterruptible registration. A factory that never exits can still
prevent publication. On a native exit that bypasses recovery,
readers get the table's cancellation failure.

## Review on GitHub

1. [Move routing outside registration](https://github.com/natural-transformation/spoonbill/commit/391e1987a5a448771bf9ecd49850d01f79099d3b).
   Follow `updateFromHistoryRendered`. A user router can wait indefinitely.
   The owner-checked state read and application computation run with the
   original cancellation status. Once a state is ready, `commitTurn`
   reuses the ordinary turn's admission and [lease](../modules/spoonbill/src/main/scala/spoonbill/internal/ComponentOwnership.scala).
   Check retirement between preparation and write. An unchanged state
   still confirms without a render. [NavigationConfirmationSpec](../modules/spoonbill/src/test/scala/spoonbill/server/internal/services/NavigationConfirmationSpec.scala)
   holds the route and the render waiter independently.
2. [Finish registration on the caller](https://github.com/natural-transformation/spoonbill/commit/6b6be7f5b620a82afdf7365321d4bfabad3d9665).
   In [ZIO 1](../interop/zio/src/main/scala/spoonbill/zio/ZioEffect.scala)
   and [ZIO 2](../interop/zio2/src/main/scala/spoonbill/zio/Zio2Effect.scala)
   check allocation inside suspension, the mask around registration,
   and restoration only after success. ZIO 1 shares `awaitAnswer` with
   the synchronous adapter. The supplied trial allocated a second
   promise there. ZIO 2 uses its existing asynchronous wait.
3. [PromiseFContract](../modules/effect/src/test/scala/spoonbill/effect/PromiseFContract.scala)
   runs with CE3 and both ZIO versions. It uses the native worker harness
   only to request interruption and observe actual exit. Inspect the
   first answer, repeat execution, registration failure, caller finalizer
   and table checks. The [typed error test](../misc/zio-error-mapping-tests/ZioErrorMappingSpec.scala)
   checks fiber identity and interruptibility on both ZIO versions.
4. Other callers already protect cleanup or delegate work.
   [WebSocket release](../modules/spoonbill/src/main/scala/spoonbill/server/WebSocketResponse.scala)
   and [legacy session creation](../modules/spoonbill/src/main/scala/spoonbill/server/internal/services/LegacySessionLifecycle.scala)
   already mask cancellation. [Session deadlines](../modules/spoonbill/src/main/scala/spoonbill/server/internal/services/SessionsService.scala)
   and [guarded setup](../modules/spoonbill/src/main/scala/spoonbill/server/internal/services/GuardedSessionLifecycle.scala)
   dispatch work separately. Forced component transitions enqueue the
   turn and wait for its callback.

## Local review

```sh
git show 0e22f5b2
git show 95e200a1
git diff 30a4e5ad...HEAD -- modules interop misc/zio-error-mapping-tests build.sbt
nix develop --no-write-lock-file --command sbt --batch --supershell=false \
  -Dsbt.server.autostart=false \
  'effect/testOnly *FutureInstanceSpec *AsyncTable*' \
  'ce2/testOnly *PromiseFSpec' 'monix/testOnly *PromiseFSpec' \
  'ce3/testOnly *PromiseFSpec' \
  'zio/testOnly *PromiseFSpec *ZioPromiseSpec *ZioErrorMappingSpec *ZioTableFillSpec' \
  'zio2/testOnly *PromiseFSpec *ZioErrorMappingSpec *ZioTableFillSpec' \
  'spoonbill/testOnly *NavigationConfirmationSpec'
```

To replay the [round 8 checks](../misc/stream-ownership-probes/round-8/registration.sh)
with the supplied fixtures in the main checkout, run

```sh
review="$(git worktree list --porcelain | sed -n '1s/^worktree //p')/docs/pr-163-166-and-167-review-probes-2026-12-30-round-8"
BUSY=1 nix develop --no-write-lock-file --command bash misc/stream-ownership-probes/round-8/registration.sh "$review"
```

Omit `BUSY=1` to skip the ZIO timing loop. The original review runner's
`prepare`, `throws`, `limit`, `promisef` and `busy` steps reproduce the
historical controls. Run the throwing control in its isolated JVM.

With the supplied round 7 fixtures in the main checkout, replay
the [registration trials](../misc/stream-ownership-probes/round-7/registration.sh)
on this committed branch. The script runs each adapter on an isolated
classpath. For the historical comparison use the supplied `run.sh`
steps `prepare` and `promisef` in the same scratch directory.

```sh
review="$(git worktree list --porcelain | sed -n '1s/^worktree //p')/docs/pr-163-and-166-review-probes-2026-12-29-round-7"
nix develop --no-write-lock-file --command bash misc/stream-ownership-probes/round-7/registration.sh "$review"
```

## Experiments and failed controls

### Round 8

At `821a8ba5` an interrupted fill left both the waiting and later
readers pending in all 40 trials on each of CE2 and Monix. The CE2
caller also timed out in all 40 pre-answer registration failures.
The CE3 throwing control left zero of four compute workers alive.
The Future probe's outer `delayAsync` caught a throw that escaped a
direct call. On ZIO 1 the throw bypassed `Effect.recover`. A separate
typed test checks the application error channel on both ZIO versions.

At `95e200a1` all six adapters recovered a throw and completed 40
further calls. CE3 kept all four workers. On each cancelable runtime
both readers got 7 in all 40 cancellation trials, with one fill per
key. The supplied random schedules found zero mismatches in 1,235,704
registrations and 912,295 table cases. On CE2 and Monix the random
oracle permits either a registration error or the first answer to
win a race. It does not check diagnostics for late errors. The fixed
early-reply scenario returned 1 in all 40 trials on each of those two
runtimes and the losing errors appeared on stderr.

All five cancelable adapters let the 100 ms deadline win against
a one-second blocking check. Several elapsed times reached 676–686 ms
as earlier checks occupied the workers. Blocking the sole ZIO 2 compute
worker in the initial test starved the reply. The corrected test keeps
blocking work on the runtime's blocking pool where available. CE2 and
Monix still block the dedicated caller to cover the inline case.

### ZIO under load

The round 8 reviewer measured 200 busy fibers. A settled `getFill`
fell from 3.9 ms on ZIO 1 and 4.9 ms on ZIO 2 to under 0.01 ms on
both. Cross-thread replies fell from 4.1 to 1.3 ms and 3.9 to 0.6 ms
respectively. I repeated the workload using four JVM processors and
50 µs of work per competing fiber before each yield. These are medians
in microseconds, with the first quarter of 120 samples discarded.

| Operation at 200 competitors | Before #167 | Reviewed #167 | Round 8 |
| --- | ---: | ---: | ---: |
| ZIO 1, settled key | 3,822.2 | 0.9 | 0.6 |
| ZIO 1, cross-thread reply | 3,755.0 | 1,305.9 | 2,350.4 |
| ZIO 2, settled key | 4,879.7 | 0.5 | 0.3 |
| ZIO 2, cross-thread reply | 7,837.6 | 808.5 | 553.0 |

These are synthetic loads. Some runs overlapped builds. At 1,000
competitors the ZIO 2 cross-thread median varied from 25.8 ms on the
reviewed head to 223.1 ms in the round 8 run. The latter was slower
than the 182.3 ms baseline. The settled key still took under 1 µs.
I repeated the ZIO 2 comparison with a fresh JVM per sample, running
the new version first and last. At 1,000 competitors the cross-thread
medians were 38.5 and 0.6 ms on the new version and 12.9 and 41.5 ms
on the reviewed version. There is too much variation to infer a
reliable change in cross-thread latency at that load.

### Round 7

The original adapters at `b3f82853`, the trial patch and this implementation
ran the supplied fixture. Each number below counts correct results in
40 runs. Both ZIO versions with the trial patch also passed all 40 in
each row. CE3 passed throughout.

| Observation | Original ZIO 1 | Original ZIO 2 | Revised ZIO 1 | Revised ZIO 2 |
| --- | ---: | ---: | ---: | ---: |
| Registration finished before interrupted caller left | 1 | 0 | 40 | 40 |
| Registration finished before an early reply resumed the caller | 0 | 0 | 40 | 40 |
| Failure after reply reached the caller | 2 | 32 | 40 | 40 |

Both original adapters left a joined and a later reader pending past
the fixture deadlines. Both corrected versions returned 7 to each
reader with one factory invocation. A replay against an archive of
`6b6be7f5` gave the same results.

Using the new tests with old adapters failed four cases on ZIO 1
and five on ZIO 2. Interruption alone did not always expose the race
on ZIO 1. The fiber identity check caught both versions. With the new
adapters, 20 runs of each nine-test suite at one and four processors
passed all 720 cases. The new held-route check failed on the original
component. All 19 navigation cases passed with the revised boundary.

The round 7 [full PostgreSQL-backed build](scoped-stream-core-review-guide.md#local-review)
passed 5,127 ScalaTest cases and 42 ZIO tests, including the ZIO HTTP
module. Six cases were canceled because the storage fixtures lack
the corresponding capabilities. Core purity and package checks passed.

## Integration and CI

I ran the database-backed checks for this PR, the hub branch and
the five-PR combination in parallel initially. The three builds
reported local socket bind failures while opening JDBC connections,
and the combined build also failed to open an HTTP test connection.
I switched to fresh databases in sequence for verification.

On this branch only `securityJdbc` failed in the first run. Its
isolated `securityJdbc/testFull` rerun passed 543 tests. Counting each
suite once across the runs gives 5,152 passing ScalaTest cases and
42 ZIO tests, with six cases canceled for unsupported storage fixture
capabilities. Core purity and published-package checks passed. I also
repeated all five cancelable adapters' registration suites 20 times
apiece at one and four processors. All 1,360 cases passed.

This branch targets PR #163. The [Scala workflow](../.github/workflows/scala.yml)
runs on pull requests targeting `main`. Recheck CI when changing the base.
