# Reviewing ZIO transition recovery

This PR applies directly to `main` at `2124fe2a`. Start with the
[round 10 review](#round-10) if you have seen the
[initial fix](https://github.com/natural-transformation/spoonbill/commit/7a672aad59d8d4aff8eaef0385e3f61e8d8091e7).
The freeze predates the
[callback registration change](https://github.com/natural-transformation/spoonbill/pull/167).
Each change works independently.

## Round 10

1. Read the [recovery contract](../modules/effect/src/main/scala/spoonbill/effect/Effect.scala)
   and the primary error selection in [ZIO 1](../interop/zio/src/main/scala/spoonbill/zio/ZioFailure.scala)
   and [ZIO 2](../interop/zio2/src/main/scala/spoonbill/zio/ZioFailure.scala).
   Registration, failure recovery and releasing a resource have separate
   owners. The [private streams](https://github.com/natural-transformation/spoonbill/pull/163)
   use the same two helper files so the PRs can land in either order.
2. In [BrowserCoordinatorGate](../modules/spoonbill/src/main/scala/spoonbill/auth/BrowserCoordinatorGate.scala),
   follow a read, write, cleanup or close from admission to `finished`.
   The admitted operation runs inside the existing cancellation mask.
   The finalizer inside that mask alone releases the turn. An operation
   that restores interruption can exit without invoking recovery.
   The original fiber keeps its native exit.
3. Only a granted close can record a result in `HeldClose`. The
   coordinator remains closing until the finalizer commits the result,
   releases the turn and takes the waiting callbacks. Without an
   observed result, it records one cancellation failure. Later calls
   replay the same result. Callbacks run outside the gate monitor.
4. [ZioCoordinatorGateSpec](../misc/zio-error-mapping-tests/ZioCoordinatorGateSpec.scala)
   stops a loader and the owner from one supervisor. Verify the next
   writer, the next reader with the same key, and the behavior of
   repeated close and cleanup. The existing
   [gate tests](../modules/spoonbill/src/test/scala/spoonbill/auth/BrowserCoordinatorGateSpec.scala)
   also exercise queued close calls and synchronous construction failure.

## Follow a failed click

1. Start in [ComponentInstance](../modules/spoonbill/src/main/scala/spoonbill/internal/ComponentInstance.scala).
   `transitionAsync` enqueues one turn and returns. The handler may
   finish before that turn joins a child it forked. ZIO interrupts the
   child when its parent exits. On both versions the join can interrupt
   the turn. On ZIO 1 even parsing a price inside `map` could stop it.
2. Find `applyPendingEffect`. One worker consumes the queue in order.
   The component owns reporting a failed turn and processing its
   successor. If `recover` misses the failure, the worker exits and
   subsequent turns sit in the queue. Forced turns have their own
   completion callback.
3. Compare [ZIO 1](../interop/zio/src/main/scala/spoonbill/zio/ZioEffect.scala)
   and [ZIO 2](../interop/zio2/src/main/scala/spoonbill/zio/Zio2Effect.scala).
   The adapter owns translation of the native cause. Both recovery
   methods use a single catch. A failure of the handler escapes that
   catch. There is no new queue state, restart policy or detached worker.
4. Read [ZioTransitionSpec](../misc/zio-error-mapping-tests/ZioTransitionSpec.scala).
   After either failure the same component must report once and
   complete a forced increment through the render loop. The test
   waits for publication and checks the resulting state. The new
   ZIO 1 dependency on Spoonbill in [build.sbt](../build.sbt) has test
   scope only. ZIO 2 already has access to the page implementation.

## Which outcome belongs to whom

| Native outcome | Spoonbill recovery |
| --- | --- |
| Typed failure | Offer the first error through the configured `unliftError`. |
| Defect without a typed failure | Offer the original throwable, including an exception in `map` or `flatMap`. |
| Self-interruption or a join of an interrupted fiber | If no interrupter in the cause matches a pending stop of this caller and no real error is present, offer `CancellationException`. |
| Cause naming an interrupter of the running caller | Propagate the native cause, including any finalizer defect. This takes precedence over recovery. |
| Empty cause or handler misses the selected error | Propagate the entire native cause. |

On ZIO 2 a handler matching only a later finalizer defect used to
recover even if the body failed with a different typed error. Now
only the primary error is offered. Inspect `sandbox` in
[ZioRecoverySpec](../misc/zio-error-mapping-tests/ZioRecoverySpec.scala)
to see both causes after a miss. `run` and `runAsync` expose a single
throwable. Both select the typed failure before the first defect and
use native `squashWith` only as a fallback. This changes ZIO 1 callers
that previously matched `FiberFailure`. `toFuture` keeps its native
conversion and cancellation behavior.

[AsyncTable](../modules/effect/src/main/scala/spoonbill/effect/AsyncTable.scala)
still owns publication of the factory result. The public hub still
stores one cancellation object for all subscribers. Its
[ZIO 2 regression](../interop/zio2/src/test/scala/spoonbill/zio/StreamOperatorCancellationZioSpec.scala)
checks the new message, object identity and single upstream read.

## Local review

Run these commands from the PR checkout. The tests need no external
review files or browser.

```sh
git diff 2124fe2a...HEAD -- interop misc/zio-error-mapping-tests build.sbt modules
git diff 638e6f57...HEAD
nix develop --no-write-lock-file --command sbt --batch --supershell=false \
  -Dsbt.server.autostart=false \
  'spoonbill/testOnly spoonbill.auth.BrowserCoordinatorGate*' \
  'zio/testOnly spoonbill.zio.ZioRecoverySpec spoonbill.zio.ZioTransitionSpec spoonbill.zio.ZioErrorMappingSpec spoonbill.auth.ZioCoordinatorGateSpec' \
  'zio2/testOnly spoonbill.zio.ZioRecoverySpec spoonbill.zio.ZioTransitionSpec spoonbill.zio.ZioErrorMappingSpec spoonbill.auth.ZioCoordinatorGateSpec spoonbill.zio.StreamOperatorCancellationZioSpec'
nix develop --no-write-lock-file --command bash scripts/with-test-postgres.sh \
  sbt --batch --supershell=false -Dsbt.server.autostart=false \
  'set Global / concurrentRestrictions += Tags.limit(Tags.Test, 1)' \
  compile 'Test / compile' testFull
```

## Experiments on December 30

### Round 10 controls

The original guard propagated any interrupted cause if this caller
had a pending stop. In five ZIO 1 trials a protected `foreachPar`
failed while its caller was stopped. Interrupting a sibling bypassed
the handler and the next request timed out. Matching interrupter IDs
fixed all five. Both adapters now preserve the application exception
when the parallel task fails inside `map`.

An ID identifies a supervisor, not an individual stop request.
When the same supervisor interrupted the loader and the owner,
checking IDs alone left the next request queued in all ten trials
across ZIO 1 and 2. A repeated close also timed out in all ten.
A direct interruptible wait could bypass recovery as well. A trial
with guaranteed release passed all 60 ordinary follow-ups. The
committed solution extends release to every turn and settles close
waiters. The recovery tests also passed 660 cases over 15 repetitions
on each adapter at one and four processors.

On the [final implementation](https://github.com/natural-transformation/spoonbill/commit/594f72d55110f5256ceef8ca95ca8700befedffb)
the 60 ordinary follow-ups and 60 repeated closes completed. Replacing
only the gate with the version in `638e6f57` left one reader active
and timed out replaying close on both versions. All 76 ordinary,
guarded, route and loader rows in the page fixtures completed without
a stalled page. The full PostgreSQL run passed 4,118 ScalaTest cases
and 42 ZIO tests. Six storage cases were canceled for unsupported
fixture capabilities. Purity and package checks passed.

### Round 9 controls

* With the two new suites and the existing mapping suite, `main`
  failed eight of 14 cases on ZIO 1 and six on ZIO 2. On each version
  the initial review patch passed 12 of 14. It treated an empty
  cause as cancellation. With an interrupted wait and a dying finalizer
  inside a mask, ZIO 1 could return success and ZIO 2 lost the defect.
  Checking for actual interruption before dispatch fixed both cases.
* Both new suites passed 20 times on each backend at one and four JVM
  processors, 880 cases in total. The full PostgreSQL run passed 4,088
  ScalaTest cases and 42 ZIO tests. Six storage conformance cases were
  canceled for fixture capabilities. Purity and package checks passed.
* The supplied round 9 probes exercised guarded and ordinary pages,
  routes and shared table fills. On `main` all ten handler-owned loader
  trials on each version lost the next click. With the fix all 20
  processed it. In 140 table trials across the two adapters the first,
  waiting and later readers all received a result from a single fill.
* The standalone browser trial compared `main` with these adapters.
  In Chromium and WebKit three subsequent clicks advanced the count by
  three in all eight combinations of browser, version and failure.
  Six combinations froze on `main`. On Chromium a failing Back route
  triggered a reload after 0.3 seconds on both versions, down from
  20.2 seconds on ZIO 1. The route continued to throw on reload, so
  the fixture showed no counter then. This measures the reload response
  only.

## Limits

This addresses failures of an effect that reaches recovery. An
exception thrown while constructing an argument can still escape
before the call. A Cats Effect 3 transition that explicitly calls
`IO.canceled` can still end the worker. The separate restart trial
allowed the next click, but a detached successor would escape the
original worker's join and shutdown ownership. A cross-runtime fix
needs to retain that ownership and settle each forced turn once.
