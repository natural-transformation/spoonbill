# Review guide for handlers that run on `parasitic`

## What a user sees

A click handler adds rows one at a time, using Scala's
`ExecutionContext.parasitic` to schedule its own next step. On an unbatched
page with synchronous rendering, the count initially advances normally.
It then stops updating until the handler has finished. The user can see
the final count and still lose the next click.

This happened on the original main (`7d42ed50`) and on PR #158. That PR
gave each stream consumption its own dispatcher. Here the application
itself is feeding state changes from a thread-wide batch.

## Follow one render

1. [Frontend](../modules/spoonbill/src/main/scala/spoonbill/internal/Frontend.scala)
   calls `revalidateActive` before computing and publishing the diff.
2. [SensitiveRuntime](../modules/spoonbill/src/main/scala/spoonbill/internal/SensitiveRuntime.scala)
   takes a snapshot under the entries monitor, then runs the checks outside
   it. A revoked permit still goes through `clear`. Every check is constructed
   before the runtime decides how to join them.
3. If there are no checks, the private
   [`Effect.sequenceUnit`](../modules/effect/src/main/scala/spoonbill/effect/Effect.scala)
   uses the instance's `unit` and final `map`. This avoids a call to
   `sequence(Nil)` on all effects, including composed Future instances.
   The final map keeps continuation hooks observable.
4. With active permits, only the built-in Future family can use this
   shortcut and only when **every** check has already succeeded. Pending
   and failed checks go through the original `sequence` and `map`. Custom
   instances own every nonempty list without inspection. A wrapper that
   delegates `sequence` can still defer a render in that case. No result or
   permission is cached.

Scala 2.13.18 schedules the last step of `Future.sequence` on
`parasitic`. Inside a running batch the next handler step could get ahead
of the older render callback repeatedly. The stalled render already had
its [snapshot](../modules/spoonbill/src/main/scala/spoonbill/internal/ApplicationInstance.scala)
when revalidation began. Once it published, the next queued render read
the final state. The remaining empty patches still advanced the view
revision, so the server could reject the user's click as stale.
The fix leaves revision checks, permit validation and batching unchanged.
An ordinary transition can still finish before an asynchronous render.
Use `transitionForce` when the caller must wait for publication.

## Experiments and rejected changes

- In a standalone Chromium run, adding 40 rows with 100 ms of work each
  on `7d42ed50` showed 18 updates with a longest gap of 2,537 ms. With only
  the stream completion change, it showed 18 with a gap of 2,519 ms.
  Both ignored the click sent 250 ms after 300 quick additions.
- A trial that completed **all** ready lists in public `Effect.sequence`
  fixed that page, but removed a scheduling boundary for unrelated
  callers. In an existing parasitic batch, a recursive chain of
  `effect.flatMap(effect.sequence(List(Future.unit)))(_ => next())`
  completed 10,000 calls on `f5d71ba3`. The trial overflowed after 634
  calls with JDK 21 and a 1 MiB stack. The exact depth is machine dependent.
  This is a diagnostic of the scheduling change. Arbitrary recursion
  on ready Futures has no general stack-safety guarantee.
- Returning unit only for an empty list restored all 40 updates with a
  gap of 120 ms and a working follow-up click. It still left a ready
  **nonempty** list waiting. The active-presentation test covers this case.

### Built-in Future comparison with PR #158

Two standalone servers ran side by side with JDK 21 and Chromium.
The same handler ran on both. Each row is a single run.

| Workload | #158 (`eaec6b88`) | Ready render checks |
| --- | ---: | ---: |
| 40 rows, 100 ms of work each | 18 updates, 2,508 ms longest gap | 40 updates, 119 ms longest gap |
| 300 quick rows, then click after 250 ms | 19 changes including the click | 301 changes including the click |
| Recursive public sequence diagnostic | 10,000 calls | 10,000 calls |

The click on the baseline happened to arrive in time in this run.
It failed in the earlier probe. Checking every intermediate DOM count
catches the failure even if the click succeeds. The publication and
active-presentation tests both failed against the #158 classes and
passed with the change. The sequence diagnostic ran separately on the JVM.

### Composed Future comparison after review

The previous build (`556ddec0`) still sequenced an empty list for a
wrapper that delegates to the built-in instance. A standalone Chromium
probe compared the two render implementations with the same #160
operators and the same wrapper. With 40 rows at 100 ms each, the old
page showed 18 changes with a 2,466 ms pause. The new one showed 40 with
a longest pause of 117 ms. With 1,000 quick transitions, the old page
showed the final count in 486 ms and ignored a click 250 ms later.
The new page took 1,315 ms to deliver all increments and reached 1,001
after the click. These timings are from one run.

Ready checks can remove an incidental scheduling break. In a separate
diagnostic, a handler recursively chaining `transitionForce` with an
inline callback exhausted the stack after roughly 1,000 steps even when
started inside a parasitic batch. It also failed outside a batch. Using
`ExecutionContext.parasitic` for the handler's own successive callbacks
completed all 5,000 steps. The render fix does not bound application
recursion.

## Run locally

```sh
nix develop --no-write-lock-file --command sbt --batch --supershell=false \
  -Dsbt.server.autostart=false 'effect/testOnly *FutureInstanceSpec' \
  'spoonbill/testOnly *QueuedTransitionsSpec *SensitiveRuntimeConcurrencySpec'
nix develop --no-write-lock-file --command bash scripts/test-renderer-acceptance.sh
```

[FutureInstanceSpec](../modules/effect/src/test/scala/spoonbill/effect/FutureInstanceSpec.scala)
checks custom sequencing, instrumentation, a pending check after a ready
one, and failures in either order with ready or pending peers.
[SensitiveRuntimeConcurrencySpec](../modules/spoonbill/src/test/scala/spoonbill/internal/SensitiveRuntimeConcurrencySpec.scala)
holds a second check open, revokes it, then fails the required clear.
The caller must wait for that clear and receive its error.

[QueuedTransitionsSpec](../modules/spoonbill/src/test/scala/spoonbill/internal/QueuedTransitionsSpec.scala)
checks synchronous publication order with a controlled worker.
The [browser case](renderer-acceptance.md#queued-transitions) runs the
handler through a real service and records DOM changes in Chromium and
WebKit. It requires the counts 1 through 300 and then 301 after a new
click, on the same document and socket. DOM changes do not imply a
separate screen repaint for each number.
