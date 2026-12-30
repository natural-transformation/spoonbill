# Reviewing Future hooks in the browser coordinator

A continuation hook could fail after a turn was granted and before
the coordinator released it. The next sign-in check on the same
coordinator could then wait indefinitely.

## What to inspect

1. In [BrowserCoordinatorGate](../modules/spoonbill/src/main/scala/spoonbill/auth/BrowserCoordinatorGate.scala),
   follow a queued turn from admission to `finished`. Only the
   application operation goes through the instrumented `F.delayAsync`.
   A failed check must leave the operation unstarted and release its
   turn. Close and cleanup callers must see the same close result.
2. In [Effect](../modules/effect/src/main/scala/spoonbill/effect/Effect.scala),
   check the visibility of `bookkeeping`. It stays internal to
   Spoonbill. Only the built-in instrumented Future substitutes an
   instance without continuation checks. The gate keeps the same
   admission model, monitor, queue and cancellation mask.
3. In [BrowserCoordinatorGateSpec](../modules/spoonbill/src/test/scala/spoonbill/auth/BrowserCoordinatorGateSpec.scala),
   arm the hook while a read holds the gate. The read must return 7,
   the next writer must receive the original refusal and the final
   writer must return 9. Also check replay of a refused close.
4. Hold a successful close open while a second close and a cleanup
   join it. Both must wait, both must finish, and later callers must
   receive the same success without running another operation.

The gate owns its turns. Page cleanup separately owns the release
of each view. See the [instrumentation limits](effect-future-instances.md#browser-coordinator)
for the effect of a throwing hook on that cleanup.

## Local checks

```sh
git diff origin/main...HEAD -- modules
nix develop --no-write-lock-file --command sbt --batch --supershell=false \
  -Dsbt.server.autostart=false \
  'spoonbill/testOnly spoonbill.auth.BrowserCoordinatorGate*' \
  'ce3/testOnly spoonbill.auth.BrowserCoordinatorGateIOSpec' \
  'zio/testOnly spoonbill.auth.ZioCoordinatorGateSpec' \
  'zio2/testOnly spoonbill.auth.ZioCoordinatorGateSpec'
```

## Round 11 experiments

All five new cases failed against the reviewed six-PR tree and passed
with this change. The supplied hook sweep counted both turns even
though it disabled the fault before the follow-up. Counting the first
turn alone, three of eight hook positions stalled the next caller.
The result was the same for reads and writes, immediate and delayed.
After the fix the single hook position can reject the operation and
the next caller still completes in all four cases.

## Successful close regression

The original tests let two defects through. In temporary copies of
the combined branches, notifying just one waiter caused the new test
to time out. Running a joining close's operation again raised the
execution count from one to three. Each change failed only this test.
All 17 cases in `BrowserCoordinatorGateSpec` passed on the intact gate.
