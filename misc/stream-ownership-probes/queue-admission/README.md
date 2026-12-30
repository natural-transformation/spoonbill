# Queue admission during a shared stop

The [revision 7 queue rule](../../../docs/stream-merge-cancellation-proposal.md#queue-admission)
needs a consistent decision when one root stops both the owner and reader.
This fixture replays the queue from the PR 163 review trial and a control
that checks the reader first. Both hold the queue lock throughout.

Run from the repository root with commit `0470c6e8` available locally.

```sh
nix develop --no-write-lock-file --command bash misc/stream-ownership-probes/queue-admission/run.sh
```

The [runner](run.sh) uses the [shared setup](../common.sh) to build the
pinned effect classpath in a fresh temporary directory. Set `PROBE_BASE`
to a previous pinned build to reuse its classpath. The runner patches a
temporary copy of `StreamQueue.scala` and compiles each version separately.
It then checks the checkout's actual queue and registration decisions on
the same histories.

| Permission order | Serial histories | One side stops | Both stop | Shared stop mismatches |
| --- | ---: | ---: | ---: | ---: |
| [Owner first](owner-first.diff) | 42,174 | 22,150 | 6,732 | 64 |
| [Reader first](reader-first.diff) | 42,174 | 24,264 | 6,898 | 0 |
| [Current queue](../../../modules/effect/src/main/scala/spoonbill/effect/scoped/StreamQueue.scala) | 42,174 | 24,264 | 6,898 | 0 |

All pass the serial and one-sided cases. The command checks these counts
and requires reproduction of the owner-first failure. Counts differ because
the variants skip different permission checks.

The smallest failure is `Attach, Pull, Offer`. Stop both sides after the
offer samples the owner. The offer succeeds and the waiting pull is canceled.
If the offer came first, the queue should have handed the value to the waiter.
If stop came first, the offer should have failed. A live owner at the second
check was also live at the earlier reader check, provided permission can only
be revoked and the registration stays fixed under the queue lock.

[QueueOrders](QueueOrders.scala) compares immediate Future answers with a
serial model for capacities 1 and 2 and histories up to seven operations.
It injects a stop after each permission sample of the last operation.
Cleanup is separate, so a pending answer can remain absent. The checks run
at the queue boundary, before cancellation can suppress a committed answer.
They do not exercise real threads, native effects or delivery to application
code, and the bounded search cannot prove linearizability.
