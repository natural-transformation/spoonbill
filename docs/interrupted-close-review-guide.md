# Reviewing interrupted coordinator close

This follow-up changes tests only. A successful or failed operation
before shutdown must never determine the result of an interrupted close.

## What to inspect

In [ZioCoordinatorGateSpec](../misc/zio-error-mapping-tests/ZioCoordinatorGateSpec.scala)
follow the same test on both ZIO versions.

1. Run an ordinary turn and let it succeed or fail. Then start the
   close owner and park another caller on the same close.
2. Interrupt the owner during a wait, a join or a failed operation
   whose finalizer joins the interrupted loader.
3. Verify that only one close body ran. The waiting caller, a later
   close and a later cleanup must receive the same cancellation object.

In [BrowserCoordinatorGate](../modules/spoonbill/src/main/scala/spoonbill/auth/BrowserCoordinatorGate.scala),
check that only the close owner records an outcome. Its finalizer
publishes a cancellation failure if interruption skipped recovery.

## Run locally

```sh
git diff origin/main...HEAD -- misc/zio-error-mapping-tests
nix develop --no-write-lock-file --command sbt --batch --supershell=false \
  -Dsbt.server.autostart=false \
  'zio/testOnly spoonbill.auth.ZioCoordinatorGateSpec' \
  'zio2/testOnly spoonbill.auth.ZioCoordinatorGateSpec'
```

Both suites passed all 16 cases each. In temporary copies, storing
an ordinary turn's result broke all six close cases on each version.
Sending success only to callers already waiting on close broke the
same six cases, even though later replay remained correct.
