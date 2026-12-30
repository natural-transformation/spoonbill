# Reviewing the remote ownership test clock

The [first build of #163](https://github.com/natural-transformation/spoonbill/actions/runs/52784650351/job/163382135721)
counted two pending releases in the overflow case. The test expects one
because only the overflowing view should retire. When the test clock
advanced before the healthy view accepted its claim, that claim also
expired and the second release was correct.

## What to inspect

1. In GitHub's **Files changed**, open [RemoteOwnershipSpec](../modules/spoonbill/src/test/scala/spoonbill/state/ownership/RemoteOwnershipSpec.scala)
   and find `An unconfirmed component`. Both acquisition tasks run before
   the fixture waits for either view. Each `Scope.view` waits for the
   claim callback to enter the application.
2. In [RemoteOwnership](../modules/spoonbill/src/main/scala/spoonbill/state/ownership/RemoteOwnership.scala),
   follow `enter` and `take`. Delivery is asynchronous. A claim in `Ready`
   still has a 40 ms acquisition deadline in this fixture. Only `take`
   moves it to `Live` and removes it from the acquisition queue.
3. Check that the fixture has both views before it sets `f.now = 49`.
   The pending count, the exact release command, the late reply and the
   final check on the same healthy view remain in place. Production code
   and timeouts are unchanged.

## Local checks

From the PR checkout, run the entire suite and then just the four cases
that share this fixture.

```sh
git diff origin/main...HEAD -- modules
nix develop --no-write-lock-file --command sbt --batch --supershell=false \
  -Dsbt.server.autostart=false \
  'spoonbill/testOnly spoonbill.state.ownership.RemoteOwnershipSpec' \
  'spoonbill/testOnly spoonbill.state.ownership.RemoteOwnershipSpec -- -z "An unconfirmed component"'
```

## Timing experiments

In temporary copies, the fixture's `deliverOn` worker controlled when
the second claim reached its caller. The unmodified delivery path then
ran on a single processor with the new wait in place.

| Experiment | Result |
| --- | --- |
| Hold the second delivery across the clock change | All 4 overflow runs failed with two pending releases |
| Deliver both claims before advancing the clock | All 4 overflow runs passed |
| Repeat delete, receipt, overflow and lost read 100 times each with the repair | All 400 passed |

The full `RemoteOwnershipSpec` suite passed all 102 cases.
