# Future checks and pool ownership

A pool with one slot exposed two failures. A check could throw after work
started and return a busy connection to another caller. It could also
interrupt registration or return, leaving the next caller waiting forever.

## Reproduce the failures

[AsyncResourcePoolHookSpec](../modules/effect/src/test/scala/spoonbill/effect/AsyncResourcePoolHookSpec.scala)
counts the continuation checks in one successful `use`, then starts with a
fresh pool and fails each check in turn. A promise holds the first user's
work open. If the result fails early, the next caller can try to use the
same connection before the promise completes. The factory, clock and
second caller all return ready Futures. A pending second result after the
work finishes means the pool has lost capacity. No sleeps determine the
outcome.

| Version | Checks per first use | Overlap at check | Second caller pending at checks |
| --- | ---: | --- | --- |
| Original `2124fe2a` | 16 | 7 | 4, 10, 11, 12, 13 |
| Only the `delayAsync` fix, `f52ad975` | 11 | None | 3, 7, 8, 9, 10 |
| Pool bookkeeping protected too | 3 | None | None |

These are check positions in this fixture on JDK 21 and Scala 3.3.9.
The first two runs failed the regression. To compare older revisions,
copy the linked spec into each checkout and run the same focused test.

```sh
sbt 'effect / Test / testOnly spoonbill.effect.AsyncResourcePoolHookSpec -- -z "each continuation check"'
```

## What the pool owns

The [built-in Future](effect-future-instances.md) checks `delayAsync` once
before entry. The pool checks application work, then protects the steps
that register an allocation, give a loan to its owner or take it back.
A rejected user callback returns the same healthy connection. Explicit
discard closes it once and needs no timestamp.

If registering the close listener throws or the caller's idle clock fails,
the pool cannot safely put the resource back. It closes the resource and
returns the original failure. If that close fails too, the close error is
suppressed on the first failure. The pool gives the slot to a waiting
borrower for a fresh allocation and retains the old close operation for
`cleanup()`. An independent close notification ends the retry obligation.
The tests hold the close attempt open and exercise both orders of failure
and notification. These checks cover pool ownership with synthetic
connections. They do not measure transport throughput.

## Additional controls

Hold the idle clock open, observe independent closure, then fail the clock.
An initial compensation path attempted to close the old handle again.
The final path checks the allocation identity before attempting a close.
Only its old loan marker needs removal. The waiting caller keeps its
replacement and the pool owns one slot.

In the PR, follow `scopedBorrow`, `startCreation` and `BorrowImpl` in
[AsyncResourcePool.scala](../modules/effect/src/main/scala/spoonbill/effect/AsyncResourcePool.scala).
Check each point where a reservation can change hands. For an independent
close racing a failed close attempt, only one transition may give capacity
to a waiter. A failed attempt can enter the existing retirement registry
for retry only if closure has yet to be confirmed.

Run the ownership and cancellation tests locally from the checkout root.

```sh
nix develop --no-write-lock-file --command sbt --batch --supershell=false \
  -Dsbt.server.autostart=false \
  'effect/testOnly *AsyncResourcePool* *PoolRetirement* *FutureInstanceSpec' \
  'spoonbill/testOnly *SerialLaneSpec' 'ce3/testOnly *AsyncResourcePool*'
```
