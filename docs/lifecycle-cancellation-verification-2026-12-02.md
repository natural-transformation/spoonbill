# Lifecycle cancellation verification

The Phase 5 candidate passes all 79 Cats Effect integration tests on both the
normal 3.3.12 dependency and an explicit 3.5.7 override. The focused runtime
lifetime and generic snapshot suites pass all 14 cases.

## Baseline and candidate

The baseline used the same lifecycle, snapshot and Cats Effect sources as
`19d6b770` in [Phase 3](https://github.com/natural-transformation/spoonbill/pull/68).
The Git blobs of all four extracted lifecycle files, `ViewSnapshotSession`
and `IO3Effect` matched before the tests ran against the candidate changes.

| Check | Baseline | Candidate |
| --- | --- | --- |
| `GuardedOpenCancellationSpec`, CE 3.5.7 | 2 cancelled-open/resume cases time out; expiry case passes | 3 pass |
| New `ProjectedSnapshotCancellationSpec`, normal CE 3.3.12 | All 3 fail: stranded initialization, stale revision after a committed save, first scheduler cancellation point | 3 pass |
| Guarded-open and projected-snapshot cancellation, CE 3.3.12 | Original guarded-open cases already passed | 6 pass |
| Guarded-open and projected-snapshot cancellation, CE 3.5.7 | As above | 6 pass |
| `SessionLifetimeSpec` and `ViewSnapshotSessionSpec` | Existing tests passed before the changes | 14 pass |
| Full `ce3/test`, normal 3.3.12 | Not repeated for this baseline | 79 pass |
| Full `ce3/test`, explicit 3.5.7 | Not run for this baseline | 79 pass |

The new snapshot tests use real Cats Effect fiber cancellation. A store completes
an atomic revision comparison/save before withholding its result. Cancellation is
registered on a stepped executor before that result is delivered, making the
save/acknowledgement window deterministic. The initialization test also checks
that concurrent refused executions cannot release the active attempt's claim.
A separate stepped-runtime test cancels at each scheduling point, with three
prefix shifts, for both initial seeding and restoration.

## Resulting contracts

- `IO3Effect.promiseF` keeps effectful registration masked and makes the subsequent
  callback wait cancelable on CE 3.5.7, matching the existing `promise` contract.
  The guarded lifecycle continues to close late guards through its existing
  registration and cleanup protocol.
- `ViewSnapshotSession.projected` installs finalization before claiming a unique
  initialization attempt. Only that attempt can publish or release its claim.
  A committed save and its local revision acknowledgement settle under one
  cancellation mask, so the same session can commit again.
- Guarded teardown reports
  `event=guarded_cleanup_stalled stage=DrainWrites threshold_ms=10000 attachment_fenced=true`
  once after ten seconds. It never times out the write, closes the guard early,
  or frees the attachment. Its timer is canceled when draining settles. Tests
  manually trigger repeated and late timer callbacks, verify one warning, and
  prove unchanged guard/extension/storage cleanup order for successful and failed
  admitted writes. A pending guard close after a completed drain emits no warning.

## Reproduction

Run in the repository's Nix environment. The 3.5.7 override is command-local;
`build.sbt` continues to pin 3.3.12.

```bash
env -u JAVA_HOME SBT_NATIVE_CLIENT=false nix develop --no-write-lock-file --command \
  sbt --batch --supershell=false -Dsbt.server.autostart=false \
  'spoonbill/testOnly spoonbill.server.internal.services.SessionLifetimeSpec spoonbill.snapshot.ViewSnapshotSessionSpec' \
  'ce3/test'

env -u JAVA_HOME SBT_NATIVE_CLIENT=false nix develop --no-write-lock-file --command \
  sbt --batch --supershell=false -Dsbt.server.autostart=false \
  'set ce3 / dependencyOverrides += "org.typelevel" %% "cats-effect" % "3.5.7"' \
  'ce3/test'
```

For the baseline reproductions, run `GuardedOpenCancellationSpec` with the same
3.5.7 override, or copy only the new `ProjectedSnapshotCancellationSpec.scala`
to the baseline and run that suite with the normal dependency.
