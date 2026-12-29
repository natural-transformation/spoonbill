# Reviewing the scoped stream core

Start with the [revision 5 proposal](stream-merge-cancellation-proposal.md).
The implementation lives in [spoonbill.effect.scoped](../modules/effect/src/main/scala/spoonbill/effect/scoped/).
It is private to Spoonbill. Existing application code still uses
[the current Stream](../modules/effect/src/main/scala/spoonbill/effect/Stream.scala).
This is the first implementation step for a major release. Public API
changes, migration of HTTP and browser transfers, and replacement of the
legacy routing bridge remain separate work.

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

## Three traces worth following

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
git diff --stat 2124fe2a...HEAD
git diff 2124fe2a...HEAD -- modules/effect interop/ce3 interop/zio interop/zio2
node scripts/check-core-purity.mjs
```

Run the focused suites in the pinned shell.

```sh
nix develop --no-write-lock-file --command sbt --batch --supershell=false \
  -Dsbt.server.autostart=false \
  'effect/testOnly spoonbill.effect.scoped.*' \
  'ce3/testOnly *Ce3StreamBackendSpec' \
  'zio/testOnly *Zio1StreamBackendSpec' \
  'zio2/testOnly *Zio2StreamBackendSpec'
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
workloads. The current public hot path remains faster. This change does
not migrate the release's download route or promise that third-party
sources handle cancellation correctly. A noninterruptible source can
hold release indefinitely. A library cannot observe abandonment of a
plain Future without an explicit host stop.
