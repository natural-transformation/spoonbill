# Reviewing blocking work in Cats Effect 2 and Monix

The adapters used to submit one Future while constructing the task.
Discarding that task could still run the operation. Two executions then
observed the same result or the same failure.

## What to check

1. In [Cats Effect 2](../interop/ce2/src/main/scala/spoonbill/cats/package.scala)
   and [Monix](../interop/monix/src/main/scala/spoonbill/monix/MonixTaskEffect.scala),
   follow the construction of the Future. Each execution must submit a
   fresh call on the supplied execution context. The caller still owns
   the choice of executor.
2. The [IO test](../interop/ce2/src/test/scala/spoonbill/cats/BlockingSpec.scala)
   and [Task test](../interop/monix/src/test/scala/spoonbill/monix/BlockingSpec.scala)
   use an inline executor to expose submission before execution without
   sleeping. The executor marks its own thread only during the call.
   The test checks that marker inside the blocking body. The body count
   must be zero at construction and the two
   results must be 1 then 2. A failed first run must allow a fresh attempt.
3. This affects repeatable effects. A Scala Future remains eager. Canceling
   a caller does not guarantee that already submitted JVM work will stop.
   [`JdbcTransactionExecutor.transact`](../modules/security-jdbc/src/main/scala/spoonbill/security/jdbc/JdbcTransactionExecutor.scala)
   returns this effect directly. Running it twice can commit twice.
   The [operation protocol](../modules/spoonbill/src/main/scala/spoonbill/security/transaction/OperationTransactions.scala)
   uses an internal `transactOnce` guard and rejects a second execution.
   A scheduling refusal can now occur during execution. Handling a lost
   JDBC lane after an executor failure is separate from task construction.

Both cases failed on each unmodified adapter at `a9800015`. All four
passed after the change, followed by the full Cats Effect 2 and Monix
suites.

In the second review, moving the work onto the global pool still passed
both tests on each adapter. The added assertion caught both variants.
It also caught the two original eager implementations through the
construction count. All four checks passed on the intended adapters.

```sh
git diff origin/main...HEAD -- interop/ce2 interop/monix
nix develop --no-write-lock-file --command sbt --batch --supershell=false \
  -Dsbt.server.autostart=false 'ce2/testOnly spoonbill.cats.BlockingSpec' \
  'monix/testOnly spoonbill.monix.BlockingSpec'
```
