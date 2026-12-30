# Round 6 review replay

The PR includes self-contained regression suites. See the [review guide](../../../docs/scoped-stream-core-review-guide.md#local-review)
for those commands. The following extra stress run needs the separately
supplied `pr-163-review-probes-2026-12-29-round-6` directory. Run it
from the repository root with the review files in the main working tree.

```sh
review="$(git worktree list --porcelain | sed -n '1s/^worktree //p')/docs/pr-163-review-probes-2026-12-29-round-6"
PROBE_SECONDS=3 SOCKETS=1 nix develop --no-write-lock-file --command bash misc/stream-ownership-probes/round-6/run.sh "$review"
```

[The runner](run.sh) uses the [common setup](../common.sh) to build the
committed head and compile the supplied probes against it. Leave
`PROBE_BASE` unset for a fresh build. The argument points to the parent
of `probes/`. When needed the runner adds `observeFailure` forwarding
to a temporary copy of the old hub wrapper. The separate runner in the
review directory uses the historical `4ef41177` and the review patches.

Look for zero stuck pages, remaining handles and stale reads. Registration
must precede undo and close. A canceled producer must contribute no
value to a full queue. Expect a single unclaimed source failure report
when the last subscriber has left. The two close failures in
`EvidenceMain` have the same outcome shape despite different finish
histories. Timing samples vary with the scheduler.

`SOCKETS=1` adds file transfers over loopback sockets with a 1.5 second
read timeout. This exercises the supplied test adapter, separate from
the library's HTTP servers. Its clients deliberately reset connections,
so a broken pipe or reset may reach the reporter. Check the exchange
totals and the resource and byte checks. See the [results and limits](../../../docs/stream-ownership-experiments.md#round-6-review).
