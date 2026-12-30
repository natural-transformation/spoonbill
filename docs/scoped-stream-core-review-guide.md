# Reviewing the scoped stream core

## Decision for [PR #163](https://github.com/natural-transformation/spoonbill/pull/163)

Start with the [round 10 implementation and diagnostic](https://github.com/natural-transformation/spoonbill/compare/af118e3d416c00f91242826fb82c70538bbcff9f...76cbc58f7cb9f44ab507b4b27c15934c9adbf002)
and [integration results](stream-ownership-experiments.md#round-10-review).
The [revision 7 proposal](stream-merge-cancellation-proposal.md#what-changed-in-revision-7)
now describes the private implementation. Its [acceptance cases](stream-merge-cancellation-proposal.md#revision-7-acceptance-cases)
also list the transport tests required before public migration.

The original PR head `0470c6e8` was the first implementation of
[revision 5](https://github.com/natural-transformation/spoonbill/blob/0470c6e8b715ed629e59c3ae945dd318d733d43a/docs/stream-merge-cancellation-proposal.md).
The [follow-up evidence](stream-ownership-experiments.md#pr-163-follow-up)
includes failures the original tests missed.
The [scoped package](../modules/effect/src/main/scala/spoonbill/effect/scoped/)
remains private. The ZIO 1 `promise` correction also affects public
callers of that effect. The shared `delayAsync` correction affects existing
applications that install a Future continuation hook. Two commits
(`f52ad975` and `e130aa3b`) are shared with the pool fix. Review the
public [pool](https://github.com/natural-transformation/spoonbill/pull/165) and [hub](https://github.com/natural-transformation/spoonbill/pull/164)
changes separately. Review the pool first. The hook correction alone
prevents overlapping loans but leaves five fault-injection cases
without a usable loan. The pool PR addresses those cases.

## Round 10

1. [Native failure observation](https://github.com/natural-transformation/spoonbill/commit/6bdf0763db732380b2a36ff6a7ff252992ac3657).
   Compare the creator, worker exit and rollback in
   [ZIO 1](../interop/zio/src/main/scala/spoonbill/zio/Zio1StreamBackend.scala)
   and [ZIO 2](../interop/zio2/src/main/scala/spoonbill/zio/Zio2StreamBackend.scala).
   Follow the same exception object through all three. Both PRs include
   the same `ZioFailure` helper files as [#168](https://github.com/natural-transformation/spoonbill/pull/168).
   The backend still owns the distinction between failure and native
   interruption. Wrappers must implement `observeFailure`, as checked
   by [StreamApiSpec](../modules/effect/src/test/scala/spoonbill/effect/scoped/StreamApiSpec.scala).
2. [Opening decisions](https://github.com/natural-transformation/spoonbill/commit/4fd3682adef8f987515e3c26c6948f0d28245a1e).
   In [TransferContract](../modules/effect/src/test/scala/spoonbill/effect/scoped/TransferSpec.scala),
   let creation fail with A and handoff return B. The caller gets A
   and the reporter gets B once. If handoff fails before creation starts,
   B alone goes to the caller. Compare the pure decisions in
   [OpeningMachine](../modules/effect/src/main/scala/spoonbill/effect/scoped/OpeningMachine.scala)
   with `Factory.open` in [StreamEngine](../modules/effect/src/main/scala/spoonbill/effect/scoped/StreamEngine.scala).
   Only the exact secondary error already reported may give way to the
   opening result. A delayed answer must never expose a stopped handle.
3. [OpeningSpec](../modules/effect/src/test/scala/spoonbill/effect/scoped/OpeningSpec.scala)
   and [StreamEngineSpec](../modules/effect/src/test/scala/spoonbill/effect/scoped/StreamEngineSpec.scala)
   cover a factory returning while its creator still runs. Check that the
   stop hook runs promptly, that no reads occur and that a late handle
   closes exactly once after the hook. An early success without a deposit
   fails the opening.
4. Run the [native diagnostic](../misc/stream-ownership-probes/revision-5/native/README.md)
   with and without `TYPED_ONLY=1`. The expanded generator includes throws
   inside `map` alone and with a parallel sibling. Check the unmatched
   counts separately from duplicate deliveries and replay.
5. [ZIO 1 worker exit](https://github.com/natural-transformation/spoonbill/commit/76cbc58f7cb9f44ab507b4b27c15934c9adbf002).
   Follow `watch` when the worker closes before registration, then
   when it closes later. The same observer must handle a returned task
   result or a defect of the worker itself. The caller can still
   interrupt a pending worker. See the [stress failure and rerun](stream-ownership-experiments.md#zio-1-worker-exit).

```sh
git diff af118e3d...HEAD -- modules interop misc/stream-ownership-probes
nix develop --no-write-lock-file --command sbt --batch --supershell=false \
  'zio/testOnly *StreamBackendSpec' 'zio2/testOnly *StreamBackendSpec' 'ce3/testOnly *StreamBackendSpec'
nix develop --no-write-lock-file --command bash misc/stream-ownership-probes/readiness-0470c6e8/run.sh native
SHOW=1 nix develop --no-write-lock-file --command bash misc/stream-ownership-probes/revision-5/native/run.sh 3000 0
```

## Round 9

1. [Page check](https://github.com/natural-transformation/spoonbill/commit/67ec4dfa66c0ca6dac0173631673a1faf1a73f7c).
   Follow the [local commands](#remaining-limits). Compare a bare
   resource with an unread cursor, EOF alone and ten values. Check that
   the counter verifies order and count before applying the budget.
2. [Creator observation](https://github.com/natural-transformation/spoonbill/commit/423a01a800b629b8f68c8eba7e34340aa520af7c).
   The separate [ZIO page fix](https://github.com/natural-transformation/spoonbill/pull/168)
   lets application code recover from an interrupted join. The stream
   backend needs to distinguish cancellation from failure before that
   translation. In [StreamEngine](../modules/effect/src/main/scala/spoonbill/effect/scoped/StreamEngine.scala)
   check that the reservation records the first real failure across
   creation and handoff.
3. In the [ZIO 1](../interop/zio/src/test/scala/spoonbill/zio/Zio1StreamBackendSpec.scala)
   and [ZIO 2](../interop/zio2/src/test/scala/spoonbill/zio/Zio2StreamBackendSpec.scala)
   tests, compare `ZIO.interrupt` with failing or dying with a
   `CancellationException`. Only native interruption should produce
   `StreamCanceled`. Check the ZIO 1 runtime reporter too. In
   [NativeStreamContract](../modules/effect/src/test/scala/spoonbill/effect/scoped/NativeStreamContract.scala)
   let a creator fail after stop. Its original failure must be reported
   once, with no child left.
4. The [native diagnostic](../misc/stream-ownership-probes/revision-5/native/README.md)
   now counts optional cleanup replay separately. Check that the
   caller and reporter still count as two recipients if they both
   receive the same error.

## Round 8

1. [Reporter test](https://github.com/natural-transformation/spoonbill/commit/782bc7c1f0f680582c1c4fd269e5f16251484d75).
   In [StreamEngineSpec](../modules/effect/src/test/scala/spoonbill/effect/scoped/StreamEngineSpec.scala)
   the reporter waits for a second thread to inspect the same page. This
   requires the page monitor to be free. Check that the body error
   reaches the caller and the reporter sees only the failed close.
2. [CE3 handoff](https://github.com/natural-transformation/spoonbill/commit/d1a50f73e3356b908558926d04c724458e6e34ab).
   In [Ce3StreamBackend](../interop/ce3/src/main/scala/spoonbill/cats/Ce3StreamBackend.scala),
   let creation fail before the parent joins. The child carries its
   error as a value and the parent raises it once. The creator keeps
   its own timeouts. Parent cancellation still waits for a late handle.
   A failed commit still rolls back the acquired handle.
   [Ce3StreamBackendSpec](../interop/ce3/src/test/scala/spoonbill/cats/Ce3StreamBackendSpec.scala)
   forces the early exit and checks a second failure during rollback.
3. [PR #167](https://github.com/natural-transformation/spoonbill/pull/167)
   covers the public `promiseF` contract separately. This core still
   uses synchronous registration. Check the [remaining limits](#remaining-limits)
   before considering migration.

## Round 7

1. [ZIO 1 wakeup](https://github.com/natural-transformation/spoonbill/commit/43247075323a1f273bd3bee87ad0402fca8496ec).
   In [ZioEffect](../interop/zio/src/main/scala/spoonbill/zio/ZioEffect.scala),
   follow an answer before the ready check, between the check and listener
   registration and after suspension. The same promise retains the first
   answer in every case. Only the waiting fiber runs the error conversion.
   [ZioPromiseSpec](../interop/zio/src/test/scala/spoonbill/zio/ZioPromiseSpec.scala)
   checks queue counts without relying on elapsed time.
2. [Root cleanup](https://github.com/natural-transformation/spoonbill/commit/196763b29c41a9d651c684a4e3c12341d4dd05c0).
   Start with the [exit table](stream-merge-cancellation-proposal.md#errors-and-cleanup).
   In `ScopeMachine.Outcome`, check that `callerFailure` and `hiddenCleanup`
   cannot claim the same cause. Follow a child while the parent is live,
   then while it drains. At the root inspect `Run.dispatch` in
   [StreamEngine](../modules/effect/src/main/scala/spoonbill/effect/scoped/StreamEngine.scala).
   A receipt already owns its transfer's complete outcome. Ordinary
   withdrawal affects only the caller's share. The reporter runs outside
   the monitor even when it throws.
3. [StreamEngineSpec](../modules/effect/src/test/scala/spoonbill/effect/scoped/StreamEngineSpec.scala)
   checks two failing closes and a body failure after stop. The
   [native tests](../modules/effect/src/test/scala/spoonbill/effect/scoped/NativeStreamContract.scala)
   withdraw a host after body failure and count only the outward result
   and reporter in the 216 terminal cases per runtime. Calling
   `awaitReleased()` twice must leave those counts unchanged.

The [hub measurements](https://github.com/natural-transformation/spoonbill/pull/166)
and the public `promiseF` change have separate reviews. The scoped core
uses the synchronous registration API, `promise`.

## Round 6

Review each correction independently on GitHub or with `git show` on
the PR branch. The fanout cost change is a separate review.

1. [Job admission](https://github.com/natural-transformation/spoonbill/commit/bd6e2bb8b0b13175d49d21679b6f2c7685f7e161).
   In [StreamEngine](../modules/effect/src/main/scala/spoonbill/effect/scoped/StreamEngine.scala),
   pause the caller immediately after `Run.admitJob` unlocks. Can a stop
   return the exact ticket even if the caller never resumes? Follow
   `TaskMachine.Finished` through the job's captured exit action. The
   reader still needs a separate right to withdraw until handoff.
   [StreamEngineSpec](../modules/effect/src/test/scala/spoonbill/effect/scoped/StreamEngineSpec.scala)
   checks a held launch and concurrent admissions.
2. [ZIO 1 registration](https://github.com/natural-transformation/spoonbill/commit/fb93ed89a05672d8f55562cd3aefbca4d757dbbc).
   Inspect [ZioEffect.promise](../interop/zio/src/main/scala/spoonbill/zio/ZioEffect.scala).
   The registration must finish on its fiber before the handle can
   close. The wait must remain interruptible. Check the original error,
   an early answer, a late defect and a throwing reporter in
   [ZioPromiseSpec](../interop/zio/src/test/scala/spoonbill/zio/ZioPromiseSpec.scala).
   The [native contract](../modules/effect/src/test/scala/spoonbill/effect/scoped/NativeStreamContract.scala)
   holds a registration open on each native runtime.
3. [Receipt inspection](https://github.com/natural-transformation/spoonbill/commit/44c099c575c689a8d35eb9391cc01b7e7ca34136).
   [HostReceiptSpec](../modules/effect/src/test/scala/spoonbill/effect/HostReceiptSpec.scala)
   runs outside the interpreter package. Inspect both errors, acknowledge
   only the primary and check that ending the exchange reports the other.
   A sink must separately record a committed output.
4. [Hub withdrawal](https://github.com/natural-transformation/spoonbill/commit/62d7dc16d633c8a903ba7ff6bf27682a30d43df2).
   In [HubSpec](../modules/effect/src/test/scala/spoonbill/effect/scoped/HubSpec.scala),
   let the owner leave before a slow subscriber takes its tail. Then
   drain the tail with the owner still present. Another thread must
   be able to enter the subscriber during producer retirement.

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
git diff bbbed5c7...HEAD -- modules/effect interop/ce3
git diff b3f82853...HEAD -- modules/effect interop/zio
git diff 4ef41177...HEAD -- modules/effect interop/zio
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

The [round 6 runner](../misc/stream-ownership-probes/round-6/README.md)
can also replay the supplied races, hook checks and optional socket
trials. The [round 7 runner](../misc/stream-ownership-probes/round-7/run.sh)
uses the separate review fixtures to observe root errors without asking
for release and to measure wakeups under load. From a linked worktree
with the supplied reviews in the main checkout, run

```sh
review="$(git worktree list --porcelain | sed -n '1s/^worktree //p')/docs/pr-163-and-166-review-probes-2026-12-29-round-7"
nix develop --no-write-lock-file --command bash misc/stream-ownership-probes/round-7/run.sh "$review"
```

The focused suites below are self-contained.

```sh
nix develop --no-write-lock-file --command sbt --batch --supershell=false \
  -Dsbt.server.autostart=false \
  'effect/testOnly spoonbill.effect.scoped.* spoonbill.effect.HostReceiptSpec' \
  'ce3/testOnly *Ce3StreamBackendSpec *StreamLifecycleSpec' \
  'zio/testOnly *Zio1StreamBackendSpec *StreamLifecycleSpec *ZioPromiseSpec' \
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

**Small sources under load.** The round 8 review measured one page
opening a source, consuming ten ready values with `foreach` and closing
it. These are the reviewer's median milliseconds with four JVM processors.
Each competing fiber worked for 50 µs before yielding.

| Workload | CE3 | ZIO 1 | ZIO 2 |
| --- | ---: | ---: | ---: |
| Scoped, idle | 0.14 | 0.15 | 0.10 |
| Scoped, 200 competing fibers | 122 | 28 | 31 |
| Published stream, both loads | 0.002 | 0.002 | 0.002 |

The published stream performs less lifecycle work. The
[repeat measurements](stream-ownership-experiments.md#small-sources-under-load)
show how much timing can vary. The controlled executor counted 19
sequential rounds on each native runtime and two on Future.

I propose at most nine native rounds before migrating this workload.
**Opening and closing a single resource already takes ten rounds
without a read.** Opening a cursor and returning without pulling takes
15. Even an empty `foreach` that reads only EOF takes 19. Reaching nine
requires reducing setup and teardown costs. Keep Future at two.
At 100 values allow up to four additional native rounds for cooperative
yields. These are proposed targets for the pinned fixture. They make
no guarantee about wall time or real applications.

Run the [page check](../misc/stream-ownership-probes/round-8/page.sh)
from the repository root. The [round counter](../misc/stream-ownership-probes/round-8/Turns.scala)
and [load generator](../misc/stream-ownership-probes/round-8/BusyPage.scala)
are included. The default checks delivery order, value counts and the
current `foreach` budgets.
The migration check currently fails on all three native runtimes.
Set `BUSY=1` for the separate timing experiment.

```sh
nix develop --no-write-lock-file --command bash misc/stream-ownership-probes/round-8/page.sh
MIGRATION=1 nix develop --no-write-lock-file --command bash misc/stream-ownership-probes/round-8/page.sh
```

Review the [native stop diagnostic](../misc/stream-ownership-probes/revision-5/native/README.md)
before considering release. A stop after runtime acceptance can still
prevent the caller from seeing an error. Recheck both unmatched counters.

The [measurements](stream-ownership-experiments.md) compare specific
workloads. The public in-memory merge path remains faster. The
[fanout measurement](stream-ownership-experiments.md#high-fanout)
also shows why a stalled subscriber needs attention before migration.
The published download route still uses the existing API. Third-party
sources must protect their own registration and physical work. A noninterruptible source can
hold release indefinitely. A library cannot observe abandonment of a
plain Future without an explicit host stop.
