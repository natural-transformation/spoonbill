# Reviewing PR #156 · DOM updates and stream termination

[Files changed](https://github.com/natural-transformation/spoonbill/pull/156/files) · [Checks](https://github.com/natural-transformation/spoonbill/pull/156/checks) · [Run focused tests](#run-focused-tests) · [Audit the measurements](#audit-the-measurements)

**Start with a click while the next render is waiting.** Can it reach a
handler from a screen the browser has never seen? Then check the opposite
case. Can a removed button still receive a click after its DOM address
has been reused? These questions cover the most consequential change in
[the handler commit](https://github.com/natural-transformation/spoonbill/commit/d5de5b5a55cd770564e88e71bbcc9b862890b233).

## Open the same changes locally

If you already have the PR branch checked out, start at its root.
Otherwise, use a separate worktree to leave your current edits alone.

```sh
git fetch origin refs/pull/156/head
git worktree add --detach ../spoonbill-pr-156 FETCH_HEAD
cd ../spoonbill-pr-156
```

Inspect the runtime diff first. The evidence files are easier to review
alongside the results table later.

```sh
git status --short --branch
git log --oneline 8d40c77d..HEAD
git diff 8d40c77d...HEAD -- modules/spoonbill/src/main interop/akka/src/main interop/pekko/src/main
git diff --stat 8d40c77d...HEAD -- modules/core '**/*Machine.scala'
```

The base is Spoonbill 16.0.0 at `8d40c77d`. The last command should print
nothing. Use `git show d5de5b5a` to see the handler code beside its tests.
The [ownership decision](adr/0001-pure-runtime-decisions.md) explains why
a diff confined to the runtime still needs a state review.

## Follow one click through publication

Read the three [ResumingViewSpec scenarios](../modules/spoonbill/src/test/scala/spoonbill/internal/ResumingViewSpec.scala#L203-L266)
first. They use separate views.

| Moment | Expected observation |
| --- | --- |
| Revision 1 has rendered but `allow` still holds publication | Clicking row 1 at revision 0 runs its two revision-0 handlers in order, then the revision-0 parent. |
| Revision 1 is published | Repeating a revision-0 click with the **next valid counter** records one discard. The counter matters because a duplicate counter could hide a broken revision check. |
| The client catches up | Clicking rows 5 and 1 at revision 1 runs each row’s own new handlers before the new parent. |
| In the replacement case, ordinary elements take the old addresses | `1_1_1` is a paragraph and runs nothing. `1_1_2` runs only the new button’s `stage 1` handler. |
| One sibling survives at each of two levels | The inner child runs both current handlers in order. The two replacement buttons run only `group 1` and `stage 1`, respectively. |

Trace those observations through four boundaries.

1. **Membership.** In [`applyRenderContext`](../modules/spoonbill/src/main/scala/spoonbill/internal/ComponentInstance.scala#L434-L475),
   a child can still belong to `nestedComponents` while waiting for cleanup.
   Only IDs in `markedComponentInstances` contribute to the new snapshot.
   Compare the case where every child disappears with the nested case.
   Check that the same rule applies inside the surviving group and at the root.
2. **Lifetime.** [`snapshotEventHandlers`](../modules/spoonbill/src/main/scala/spoonbill/internal/ComponentInstance.scala#L647-L688)
   reads snapshots containing live child references. The old
   [iterator](../modules/spoonbill/src/main/scala/spoonbill/internal/package.scala#L10-L19)
   checked each key against later siblings. One traversal now builds an
   immutable map for the revision. Check that the builder cannot escape
   and that handler vectors retain their order. For duplicate keys compare
   with the iterator, which prefers the later binding. Lazy `get` prefers
   the earlier one.
3. **Publication.** Follow [`onState`](../modules/spoonbill/src/main/scala/spoonbill/internal/ApplicationInstance.scala#L245-L267)
   into [`Frontend.enqueueOutput`](../modules/spoonbill/src/main/scala/spoonbill/internal/Frontend.scala#L757-L819).
   The existing `publishedEventHandlers` reference changes only on acceptance.
   Verify the revision and the map advance under the same monitor. Check
   [startup and recovery](../modules/spoonbill/src/main/scala/spoonbill/internal/ApplicationInstance.scala#L493-L548)
   too. Cleanup retires obsolete children after publication.
4. **Dispatch.** [`onEvent`](../modules/spoonbill/src/main/scala/spoonbill/internal/ApplicationInstance.scala#L364-L405)
   selects handlers under the [revision check](../modules/spoonbill/src/main/scala/spoonbill/internal/Frontend.scala#L115-L149)
   and runs user effects after releasing the monitor. Views without revisions
   still use lazy lookup. In these views a click on a removed child can
   already be dropped while authorization for the next render is pending.
   The immutable map fixes DOM handler selection only.
   Component message subscriptions and element lookups remain live.

## Review the other commits independently

- [**Stream termination**](https://github.com/natural-transformation/spoonbill/commit/d91f25aa47f2b15225e840398f122d14b920a117).
  Compare the [Akka](../interop/akka/src/main/scala/spoonbill/akka/util/SpoonbillStreamPublisher.scala#L87-L120)
  and [Pekko](../interop/pekko/src/main/scala/spoonbill/pekko/util/SpoonbillStreamPublisher.scala#L86-L119)
  loops. The recursive effect returns directly. Check liveness before and
  after pulling and trace terminal decisions back to [`StreamPublisherMachine`](../modules/spoonbill/src/main/scala/spoonbill/internal/StreamPublisherMachine.scala).
  After [20,000 individual requests](../interop/pekko/src/test/scala/spoonbill/pekko/util/SpoonbillStreamPublisherSpec.scala#L52-L82),
  cancellation must release the source once without a terminal signal.
  A failing next pull must deliver the original error once. This test
  does not cover unbounded demand on an always-ready source.
- [**JSON encoding**](https://github.com/natural-transformation/spoonbill/commit/033b66ee7a797932d8c92ad7be55812e07b242a7).
  Compare [`jsonEscape`](../modules/spoonbill/src/main/scala/spoonbill/internal/package.scala#L22-L49)
  with [the compatibility test](../modules/spoonbill/src/test/scala/spoonbill/internal/JsonEscapeSpec.scala).
  Check the exact wire text in both modes. Keep short escapes, leading
  zeroes, lowercase hex and a separate escape for each UTF-16 surrogate.
- [**Browser test launchers**](https://github.com/natural-transformation/spoonbill/commit/ef22717d95906ea6ea1cc76ebc57b428aa878057).
  Check that all three scripts preserve CI’s repository settings while
  appending their JVM limits. If a job fails, distinguish an HTTP 429
  fetching sbt from a browser assertion by opening the failed step’s log.

## Run focused tests

Run from the repository root with Nix.
Expect 26 runtime tests, 20 per adapter, nine client tests and no purity
violations on this revision. The purity guard checks forbidden APIs.
The tests that pause publication check ordering.

```sh
nix develop --no-write-lock-file --command sbt --batch --supershell=false \
  -Dsbt.server.autostart=false \
  'spoonbill/testOnly *ResumingViewSpec *PublishedViewAdmissionSpec *RenderLifecycleSpec *JsonEscapeSpec *StreamPublisherMachineSpec' \
  'akka/testOnly *SpoonbillStreamPublisherSpec *PublisherInvalidDemandSpec' \
  'pekko/testOnly *SpoonbillStreamPublisherSpec *PublisherInvalidDemandSpec'
nix develop --no-write-lock-file --command node scripts/check-core-purity.mjs
nix develop --no-write-lock-file --command node --test misc/event-latency/client/*.test.mjs
```

For browser-level confirmation, follow [guarded navigation](browser-tests.md#guarded-navigation)
and [renderer acceptance](renderer-acceptance.md). Watch for an old click
crossing a navigation or a reconnect invoking the wrong handler.

## Audit the measurements

Review the [fixture and runner](https://github.com/natural-transformation/spoonbill/commit/3db489eb1bd775f450e3f13973d2c311d0831621)
before the [results](render-performance-2026-12-27.md#results). Use the
[final 42 trials](../misc/event-latency/evidence/2026-12-27-render-publication.json)
for the corrected snapshot. Keep the [earlier trials and failures](../misc/event-latency/evidence/2026-12-27-render.json)
separate. To verify that later commits left the measured code unchanged,
exclude the extra regression test. The following diff should be empty.

```sh
git diff --stat 3db489eb..HEAD -- modules interop misc/event-latency/shared \
  misc/event-latency/client misc/event-latency/run.sh misc/event-latency/measure-render.sh \
  ':(exclude)modules/spoonbill/src/test/scala/spoonbill/internal/ResumingViewSpec.scala'
```

Recompute throughput ratios from the recorded data without starting servers.
The older `clicksPerSecond` field includes warmup. Use the median of
`measuredClicksPerSecond` for each build and workload.

```sh
nix develop --no-write-lock-file --command node <<'NODE'
const {trials} = require('./misc/event-latency/evidence/2026-12-27-render-publication.json')
const assert = require('node:assert/strict')
const groups = Object.groupBy(trials, t => [t.page, t.rows, t.users].join('/'))
assert.equal(Object.keys(groups).length, 7)
for (const [page, runs] of Object.entries(groups)) {
  assert.deepEqual(runs.map(t => t.build), ['before','after','after','before','before','after'])
  assert(runs.every(t => t.samples === 3000 && t.reconnects === 0))
  const median = build => runs.filter(t => t.build === build)
    .map(t => t.measuredClicksPerSecond).sort((a, b) => a - b)[1]
  console.log(page, (median('after') / median('before')).toFixed(2) + '×')
}
NODE
```

- [ ] Check the scope of the 2× claim. Three of seven workloads cleared it.
  The 512-component result was 4.81× with one client. Four clients with
  256 components each reached 1.57×.
- [ ] Decide whether the English controls need another measurement. The
  500-row page lost 3.4% throughput. The p99 rose from 0.79 to 0.97 ms
  at 50 rows and from 0.78 to 0.94 ms at 500 rows.
- [ ] Keep the [matched run](../misc/event-latency/README.md#render-comparison)
  separate from the default-stack disconnect test. Both benchmark JVMs
  used `-Xss8m` so the original build could finish. The client measured
  loopback WebSocket updates and did not apply patches to a browser DOM.
