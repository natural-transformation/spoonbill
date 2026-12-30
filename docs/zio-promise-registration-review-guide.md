# Reviewing ZIO callback registration

This PR builds on [PR #163](https://github.com/natural-transformation/spoonbill/pull/163)
at `bbbed5c7`. It can be reviewed independently of the hub optimization.
It changes the public ZIO 1 and 2 implementations of
[`Effect.promiseF`](../modules/effect/src/main/scala/spoonbill/effect/Effect.scala).
The synchronous `promise` API has its own [registration rules](scoped-stream-core-review-guide.md#round-7).

## What can go wrong

The first `AsyncTable.getFill` caller for an absent key installs the
waiting entry and runs the factory during registration. The old ZIO
adapters forked the registration. The caller could leave, interrupt the
child and leave the key waiting with nobody to publish its result.
An early answer could also let the caller finish while the child was
still working. Which result won if the child then failed depended on
scheduling.

### Who owns each decision

| Responsibility | Owner | Rule |
| --- | --- | --- |
| Registration | Calling fiber | Run the function and its returned effect with external interruption masked. Only successful completion permits a reply. |
| Answer | One fresh promise per execution | The first callback stores the original `Either`. Ignore duplicates. An early answer cannot make a failed registration succeed. |
| Wait | Calling fiber | Restore its incoming interruption status. An interrupted wait can leave without receiving a reply. |
| Key | [AsyncTable](../modules/effect/src/main/scala/spoonbill/effect/AsyncTable.scala) | Existing entry and publication rules still govern readers, explicit puts and removal. The adapter has no key state. |
| Navigation | [ComponentInstance](../modules/spoonbill/src/main/scala/spoonbill/internal/ComponentInstance.scala) | Read and route before registration. A still-live owner must admit a write. The lease protects the write and notification. The render owns confirmation. |

**Compatibility.** An external interruption can now wait for registration
to finish. A caller that replies and then fails registration gets that
failure. Changes to fiber-local values during registration now stay with
the caller. Keep the work bounded. In particular, bound a slow factory
at its source. A deadline around the whole call cannot terminate
uninterruptible registration. Explicit self-interruption, defects and
factories that never finish can still prevent publication. The table's
policy for an entry created by an earlier `get` is unchanged.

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
git diff bbbed5c7...HEAD -- modules interop misc/zio-error-mapping-tests
nix develop --no-write-lock-file --command sbt --batch --supershell=false \
  -Dsbt.server.autostart=false \
  'ce3/testOnly *PromiseFSpec' \
  'zio/testOnly *PromiseFSpec *ZioPromiseSpec *ZioErrorMappingSpec' \
  'zio2/testOnly *PromiseFSpec *ZioErrorMappingSpec' \
  'spoonbill/testOnly *NavigationConfirmationSpec'
```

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

The [full PostgreSQL-backed build](scoped-stream-core-review-guide.md#local-review)
passed 5,127 ScalaTest cases and 42 ZIO tests, including the ZIO HTTP
module. Six cases were canceled because the storage fixtures lack
the corresponding capabilities. Core purity and package checks passed.
This branch targets PR #163. The [Scala workflow](../.github/workflows/scala.yml)
runs on pull requests targeting `main`. Recheck CI when changing the base.
