# Reviewing late Monix replies

When a `promiseF` registration failed before its callback arrived,
Monix settled the wait. The first application reply could then throw
`CallbackCalledMultipleTimesException` on a different caller's thread.
An `AsyncTable.put` or `remove` could report failure after its update
had already taken effect.

## What to inspect

1. In [MonixTaskEffect](../interop/monix/src/main/scala/spoonbill/monix/MonixTaskEffect.scala),
   follow the callback given to `promiseF`. Monix still owns the winning
   outcome. `tryApply` lets the sender finish if registration already
   failed. The registration mask, early-reply behavior and separate
   `promise` method are unchanged. The [contract](../modules/effect/src/main/scala/spoonbill/effect/Effect.scala)
   still asks applications to send at most one answer.
2. Read [MonixPromiseFSpec](../interop/monix/src/test/scala/spoonbill/monix/MonixPromiseFSpec.scala).
   A publisher pauses between committing the table update and notifying
   the fill owner. The factory fails first. Both a late value from
   `put` and a late error from `remove` must leave the original failure
   with its owner and the committed table state intact.
3. [RegistrationContract](../modules/effect/src/test/scala/spoonbill/effect/RegistrationContract.scala)
   checks the first late reply on five cancelable adapters. The
   [Future tests](../modules/effect/src/test/scala/spoonbill/effect/FutureInstanceSpec.scala)
   cover the strict adapter. [AsyncTableLifecycleSpec](../modules/effect/src/test/scala/spoonbill/effect/AsyncTableLifecycleSpec.scala)
   also checks that a throwing Future hook cannot interrupt publication
   to readers. The table implementation is unchanged.

## Run locally

```sh
git diff origin/main...HEAD -- modules interop
nix develop --no-write-lock-file --command sbt --batch --supershell=false \
  -Dsbt.server.autostart=false \
  'effect/testOnly *FutureInstanceSpec *AsyncTable*' \
  'monix/testOnly *PromiseFSpec' 'ce2/testOnly *PromiseFSpec' \
  'ce3/testOnly *PromiseFSpec' 'zio/testOnly *PromiseFSpec *ZioTableFillSpec' \
  'zio2/testOnly *PromiseFSpec *ZioTableFillSpec'
```

## Round 11 experiments

The original Monix adapter failed all three late-reply regressions.
Replacing protected table bookkeeping with the instrumented Future
made both new table checks time out. The focused run passed 90 cases
and three single-processor Monix repeats passed another 24.
The supplied randomized table fixture counted 78 violations in
20,799 programs on the reviewed code and zero in 22,670 with the
proposed adapter correction. These are separate timed samples.
