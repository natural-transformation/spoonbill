# Reviewing ZIO transition recovery

The [implementation and tests](https://github.com/natural-transformation/spoonbill/commit/7a672aad59d8d4aff8eaef0385e3f61e8d8091e7)
apply directly to `main` at `2124fe2a`. The freeze predates the
[callback registration change](https://github.com/natural-transformation/spoonbill/pull/167).
Each change works independently.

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
| Self-interruption or a join of an interrupted fiber | If the caller has no interrupter and there is no other error, offer `CancellationException`. |
| Interruption of the running caller | Propagate the native cause, including any finalizer defect. A pending stop alone does not turn a separate failure in a masked region into interruption. |
| Empty cause or handler misses the selected error | Propagate the entire native cause. |

On ZIO 2 a handler matching only a later finalizer defect used to
recover even if the body failed with a different typed error. Now
only the primary error is offered. Inspect `sandbox` in
[ZioRecoverySpec](../misc/zio-error-mapping-tests/ZioRecoverySpec.scala)
to see both causes after a miss. `run` and `runAsync` expose a single
throwable. ZIO 1 now uses the same `squashWith` conversion as ZIO 2.
This changes callers that previously matched `FiberFailure`.

[AsyncTable](../modules/effect/src/main/scala/spoonbill/effect/AsyncTable.scala)
still owns publication of the factory result. The public hub still
stores one cancellation object for all subscribers. Its
[ZIO 2 regression](../interop/zio2/src/test/scala/spoonbill/zio/StreamOperatorCancellationZioSpec.scala)
checks the new message, object identity and single upstream read.

## Local review

Run these commands from the PR checkout. The tests need no external
review files or browser.

```sh
git diff 2124fe2a...HEAD -- interop misc/zio-error-mapping-tests build.sbt modules/http
nix develop --no-write-lock-file --command sbt --batch --supershell=false \
  -Dsbt.server.autostart=false \
  'zio/testOnly spoonbill.zio.ZioRecoverySpec spoonbill.zio.ZioTransitionSpec spoonbill.zio.ZioErrorMappingSpec' \
  'zio2/testOnly spoonbill.zio.ZioRecoverySpec spoonbill.zio.ZioTransitionSpec spoonbill.zio.ZioErrorMappingSpec spoonbill.zio.StreamOperatorCancellationZioSpec'
nix develop --no-write-lock-file --command bash scripts/with-test-postgres.sh \
  sbt --batch --supershell=false -Dsbt.server.autostart=false \
  'set Global / concurrentRestrictions += Tags.limit(Tags.Test, 1)' \
  compile 'Test / compile' testFull
```

## Experiments on December 30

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
