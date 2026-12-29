# Reviewing the scoped stream core

## Decision for [PR #163](https://github.com/natural-transformation/spoonbill/pull/163)

Start with the [changes since the revision 7 review](https://github.com/natural-transformation/spoonbill/compare/4d94b6b4309ec540bd6002717cab19d10a30c425...78349d052d7d7ac2dd18904108053c7436d9887e)
and the [new evidence](stream-ownership-experiments.md#revision-7-implementation).
The [revision 7 proposal](stream-merge-cancellation-proposal.md#what-changed-in-revision-7)
now describes the private implementation. Its [acceptance cases](stream-merge-cancellation-proposal.md#revision-7-acceptance-cases)
also list the transport tests required before public migration.

The original PR head `0470c6e8` was the first implementation of
[revision 5](https://github.com/natural-transformation/spoonbill/blob/0470c6e8b715ed629e59c3ae945dd318d733d43a/docs/stream-merge-cancellation-proposal.md).
The [follow-up evidence](stream-ownership-experiments.md#pr-163-follow-up)
includes failures the original tests missed.
The [scoped package](../modules/effect/src/main/scala/spoonbill/effect/scoped/)
remains private. The shared `delayAsync` correction affects existing
applications that install a Future continuation hook. Two commits
(`f52ad975` and `e130aa3b`) are shared with the pool fix. Review the
public [pool](https://github.com/natural-transformation/spoonbill/pull/165) and [hub](https://github.com/natural-transformation/spoonbill/pull/164)
changes separately. Review the pool first. The hook correction alone
prevents overlapping loans but leaves five fault-injection cases
without a usable loan. The pool PR addresses those cases.

## Review from `4d94b6b4`

Each row covers one commit. On GitHub, start with the listed files and
their adjacent tests. Locally, run `git show <commit>` from the PR branch.

| Commit | Question to resolve |
| --- | --- |
| [26596427](https://github.com/natural-transformation/spoonbill/commit/2659642783709ddb11ff0058ceac91a564d42b39) | Does withdrawal of `open`, `offer` or `hub` join the opening child before an enclosing bracket unwinds? Check the native gate and the foreign queue and hub cases in [InterpreterRulesSpec](../modules/effect/src/test/scala/spoonbill/effect/scoped/InterpreterRulesSpec.scala). |
| [dc32447e](https://github.com/natural-transformation/spoonbill/commit/dc32447eaea1c53d5414aa49ef683a08bf767d58) | Follow the source and sink through [StreamEngine](../modules/effect/src/main/scala/spoonbill/effect/scoped/StreamEngine.scala) and [TransferSpec](../modules/effect/src/test/scala/spoonbill/effect/scoped/TransferSpec.scala). A delayed write must keep both handles live. An empty stream must still finish. Then check [ReceiptMachine](../modules/effect/src/main/scala/spoonbill/effect/scoped/ReceiptMachine.scala) and [ReceiptSpec](../modules/effect/src/test/scala/spoonbill/effect/scoped/ReceiptSpec.scala). |
| [b193ec6d](https://github.com/natural-transformation/spoonbill/commit/b193ec6df4d549f13d1e0704c6a863c62fb08eba) | At the [queue](../modules/effect/src/main/scala/spoonbill/effect/scoped/StreamQueue.scala), hold cleanup and stop both scopes between the two permission samples. Check one decision covers offer, take and promotion. |
| [241c2cb2](https://github.com/natural-transformation/spoonbill/commit/241c2cb2cd9f47af835520439d4d00c210aeca01) | Follow [HubMachine](../modules/effect/src/main/scala/spoonbill/effect/scoped/HubMachine.scala) through detach during delivery, failure after owner withdrawal and retirement with a slow lane. [HubSpec](../modules/effect/src/test/scala/spoonbill/effect/scoped/HubSpec.scala) uses gates and 200 producers. [FutureDispatchSpec](../modules/effect/src/test/scala/spoonbill/effect/scoped/FutureDispatchSpec.scala) rejects executor submissions before and after enqueue. |
| [78349d05](https://github.com/natural-transformation/spoonbill/commit/78349d052d7d7ac2dd18904108053c7436d9887e) | Check the shared [native contract](../modules/effect/src/test/scala/spoonbill/effect/scoped/NativeStreamContract.scala) on CE3 and both ZIO versions. Time out only the wait on a pending pull. Also interrupt a blocked offer and a receipt waiter, and inspect interruption inside a real file read. |

## Earlier review of `0470c6e8`

1. **Check the physical exit.** In [StreamEngine](../modules/effect/src/main/scala/spoonbill/effect/scoped/StreamEngine.scala)
   follow `Reader.execute` through withdrawal. A stop request returns
   promptly. The interrupted caller waits for its own traversal before
   its bracket can close the file. The adapter tests hold a write open
   and run a sibling before letting it finish.
2. **Check a second pull.** A completed manual value keeps the cursor
   busy until caller handoff. Committing delivery also removes the old
   caller's stop right. The [CE3 controls](../interop/ce3/src/test/scala/spoonbill/cats/Ce3StreamBackendSpec.scala)
   stop the first caller on each side of that boundary. In the later case
   the second step waits for that cancellation to return.
3. **Throw from a hook.** Compare [Effect](../modules/effect/src/main/scala/spoonbill/effect/Effect.scala),
   [FutureStreamBackend](../modules/effect/src/main/scala/spoonbill/effect/scoped/FutureStreamBackend.scala)
   and [FutureHookSpec](../modules/effect/src/test/scala/spoonbill/effect/scoped/FutureHookSpec.scala).
   The application can reject entry. An entered operation retains its
   uses until exit. A synchronous interruption must still settle the task.
4. **Review the test contract.** [InterpreterRulesSpec](../modules/effect/src/test/scala/spoonbill/effect/scoped/InterpreterRulesSpec.scala)
   controls cleanup dispatch and waits for fixture pages to exit.
   [NativeStreamContract](../modules/effect/src/test/scala/spoonbill/effect/scoped/NativeStreamContract.scala)
   runs the outcome matrix and the acceptance gates on the three native
   adapters. The [build](../build.sbt) shares those tests through a test
   dependency. Verify that every independent primary or cleanup failure
   has exactly one recipient.

## Review on GitHub

Read the changes by responsibility. Collapse `misc/stream-ownership-probes`
during the first pass. That folder contains historical snapshots, including
intentionally broken variants, and optional measurements. The core,
native adapters, probe archive and documentation are separate commits.

| Start here | Check |
| --- | --- |
| [StreamApi](../modules/effect/src/main/scala/spoonbill/effect/scoped/StreamApi.scala) | A plan is inert. A caller cannot construct a live offer or close a cursor. The selected backend supplies the exact effect instance. |
| [ScopeMachine](../modules/effect/src/main/scala/spoonbill/effect/scoped/ScopeMachine.scala) and [WorkSpec](../modules/effect/src/test/scala/spoonbill/effect/scoped/WorkSpec.scala) | The ticket role is fixed on admission. Operations, linked children and revocation links have different exit obligations. A release must have no outstanding use or interrupt. |
| [OpeningMachine](../modules/effect/src/main/scala/spoonbill/effect/scoped/OpeningMachine.scala) and [OfferMachine](../modules/effect/src/main/scala/spoonbill/effect/scoped/OfferMachine.scala) | Try a failed factory after deposit, a second claim, a stopped issuer and a claim into the same scope. Only one owner owes physical disposal. |
| [ReadMachine](../modules/effect/src/main/scala/spoonbill/effect/scoped/ReadMachine.scala) and [PullMachine](../modules/effect/src/main/scala/spoonbill/effect/scoped/PullMachine.scala) | Cancellation answers a pending reader. An actual worker exit frees the physical read. EOF waits for retirement. A consumer step excludes a second pull. |
| [TaskMachine](../modules/effect/src/main/scala/spoonbill/effect/scoped/TaskMachine.scala) and [DeliveryMachine](../modules/effect/src/main/scala/spoonbill/effect/scoped/DeliveryMachine.scala) | Distinguish an early answer, self-cancellation and confirmed task exit. Follow a failure when the waiter withdraws first. |
| [StreamEngine](../modules/effect/src/main/scala/spoonbill/effect/scoped/StreamEngine.scala) and [StreamControl](../modules/effect/src/main/scala/spoonbill/effect/scoped/StreamControl.scala) | Check publication under the tree monitor and execution outside it. Check the pairing of every admission with actual exit. Inspect the only two-tree operation, moving an offer. |
| [PlanRuntime](../modules/effect/src/main/scala/spoonbill/effect/scoped/PlanRuntime.scala) and [StreamQueue](../modules/effect/src/main/scala/spoonbill/effect/scoped/StreamQueue.scala) | The item carries its producing resources. Merge retains round-robin order. Joining defers the right side. Queue cancellation wakes a blocked producer and distinguishes owner withdrawal from EOF. |
| [Cats Effect 3](../interop/ce3/src/main/scala/spoonbill/cats/Ce3StreamBackend.scala), [ZIO 1](../interop/zio/src/main/scala/spoonbill/zio/Zio1StreamBackend.scala), [ZIO 2](../interop/zio2/src/main/scala/spoonbill/zio/Zio2StreamBackend.scala) | A creator can time itself out. Parent cancellation still joins late creation. A worker can be interrupted independently while successive steps share local context. |

## Revision 7 ownership checks

The [readiness probes](../misc/stream-ownership-probes/readiness-0470c6e8/README.md)
include three historical experiments. The
[shared transfer](../misc/stream-ownership-probes/readiness-0470c6e8/copy-trial.diff),
[physical read](../misc/stream-ownership-probes/readiness-0470c6e8/physical-trial.diff)
and [owner check](../misc/stream-ownership-probes/readiness-0470c6e8/fence-trial.diff)
patches target the original head. Use the runner on this branch to
exercise the current implementation. Apply the patches only in their
historical checkout.

1. [Revoke a copy](stream-merge-cancellation-proposal.md#one-transfer-owns-both-ends)
   while its writer is blocked. Identify the owner that can signal both
   ends. Repeat with a delayed revocation after the claimed segment's EOF.
   Compare `finish()` on an empty source with `close()` on a late sink.
2. [Fail a wrapper](stream-merge-cancellation-proposal.md#physical-exit-and-effect-failure)
   after a read or step returns a pending Future. Check which event
   discharges the use and how a second failure is observed.
3. [Delay queue cleanup](stream-merge-cancellation-proposal.md#queue-admission)
   after owner stop. Try the same take with only the reader withdrawn.
   [Stop both together](../misc/stream-ownership-probes/queue-admission/README.md)
   between the two permission samples. Check that the take and the
   offer can share a single position in the history.
4. [Drain a hub](stream-merge-cancellation-proposal.md#hub-retirement)
   with one slow subscriber. Check who preserves its tail, then who
   discharges the producer link. Repeat while upstream is still live.
   A subscriber accepts a failure only at the matching read exit.
   If no subscriber accepts it, the hub reports once. Compare both detach orders in
   [HubMachineSpec](../modules/effect/src/test/scala/spoonbill/effect/scoped/HubMachineSpec.scala).
5. [Cancel a host waiter](stream-merge-cancellation-proposal.md#exchange-receipts)
   before and after the result is stored. Find the single recipient
   responsible for the failure in each history. End the exchange
   before storage and again after only the primary error was handled.
   The [receipt](../modules/effect/src/main/scala/spoonbill/effect/scoped/TransferReceipt.scala)
   shares the child completion boundary. Its stop right remains separate
   from the decision to end the exchange. A launcher that never entered
   must settle the unused reservation. Confirm cancellation of a
   receipt waiter leaves the transfer alive.
6. **Keep the old handles.** Inspect the move of `Handle` out of the
   issuer and the removal of the cursor node on `Notify`. Leave a spent
   token and an exhausted cursor reachable. Check a second claim fails
   and repeated EOF still works. See the retention probe below.

## Three traces through the existing implementation

1. **A page recovers from a bad upload.** Follow `Run.open` into a
   fresh traversal, fail its read, handle the error, and open another
   cursor. Check `StreamEngineSpec` for the recovered result and for zero
   remaining child links after 200 fully consumed cursors.
2. **An issuer cancels a row while the receiver is busy.** Follow
   `Run.claim`, `usingPlan` and `Reader.execute`. Stop must reach the
   receiver's worker inside the bracket. The source and enclosing session
   close after the step exits. In the separate concatenation case, the
   issuer must lose that power before the suffix begins.
3. **A callback fails after stop.** Follow the winning exit and the
   late failure through `Run.callback`, `Run.opened` and `Run.result`.
   [DeliverySpec](../modules/effect/src/test/scala/spoonbill/effect/scoped/DeliverySpec.scala)
   checks that a displaced cause survives and that forwarding it does
   not produce a second diagnostic.

## Local review

From the checkout root, inspect the changes from the reviewed baseline.

```sh
git diff 4d94b6b4...HEAD -- modules/effect interop
git diff 0470c6e8...HEAD -- modules/effect interop build.sbt
git diff bc752464...HEAD -- docs/stream-merge-cancellation-proposal.md
git diff --stat 2124fe2a...HEAD
git diff 2124fe2a...HEAD -- modules/effect interop/ce3 interop/zio interop/zio2
node scripts/check-core-purity.mjs
```

Compare the original failures with the current checkout. Inspect
the diagnostic output as described in the probe README even if all
the existing suites pass.

```sh
nix develop --no-write-lock-file --command bash misc/stream-ownership-probes/readiness-0470c6e8/run.sh native
nix develop --no-write-lock-file --command bash misc/stream-ownership-probes/queue-admission/run.sh
nix develop --no-write-lock-file --command bash misc/stream-ownership-probes/transfer/run.sh
```

Expect no writer rescue, no early close and no offer admitted after
owner stop. Child links should return to zero. The queue runner
intentionally produces 64 mismatches on the historical owner-first
variant and requires zero on this checkout. The [slow destination](../misc/stream-ownership-probes/transfer/README.md)
checks every copy and prints elapsed time and allocation estimates.
If you have the round 5 review directory, the [optional replay](../misc/stream-ownership-probes/transfer/README.md#optional-round-5-review-replay)
runs those probes against the committed head.

Run the focused suites in the pinned shell. At `78349d05` these ran
159 scoped tests, 290 CE3 tests and 286 on each ZIO version.

```sh
nix develop --no-write-lock-file --command sbt --batch --supershell=false \
  -Dsbt.server.autostart=false \
  'effect/testOnly spoonbill.effect.scoped.*' \
  'ce3/testOnly *Ce3StreamBackendSpec *StreamLifecycleSpec' \
  'zio/testOnly *Zio1StreamBackendSpec *StreamLifecycleSpec' \
  'zio2/testOnly *Zio2StreamBackendSpec *StreamLifecycleSpec'
```

The [current stress fixtures](../misc/stream-ownership-probes/revision-5/README.md)
exercise generated Future programs, descriptor retention and deep joins.
The [historical fixtures](../misc/stream-ownership-probes/README.md)
explain how the earlier decisions failed. Run the broader build with a
disposable PostgreSQL instance before integration.

```sh
nix develop --no-write-lock-file --command bash scripts/with-test-postgres.sh \
  sbt --batch --supershell=false -Dsbt.server.autostart=false \
  'set Global / concurrentRestrictions += Tags.limit(Tags.Test, 1)' \
  compile 'Test / compile' testFull publishedJarEntries
node scripts/check-split-packages.mjs target/out/jvm/scala-3.3.9/spoonbill-project/published-jar-entries.json
```

## Remaining limits

Review the [native stop diagnostic](../misc/stream-ownership-probes/revision-5/native/README.md)
before considering release. A stop after runtime acceptance can still
prevent the caller from seeing an error. Recheck both unmatched counters.

The [measurements](stream-ownership-experiments.md) compare specific
workloads. The public in-memory merge path remains faster. The
private hub now uses immutable routing state. High fanout throughput
and memory over a long production run remain unmeasured. This change does
not migrate the release's download route or promise that third-party
sources handle cancellation correctly. A noninterruptible source can
hold release indefinitely. A library cannot observe abandonment of a
plain Future without an explicit host stop.
