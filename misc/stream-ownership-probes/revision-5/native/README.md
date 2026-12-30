# Native stop and failure diagnostic

Run from the repository root with the pinned JDK and sbt. The two
optional arguments are the number of cases **per adapter** (default
1,000) and the first seed (default 0).

```sh
nix develop --no-write-lock-file --command bash misc/stream-ownership-probes/revision-5/native/run.sh 1000 0
```

Set `SHOW=1` for one line per unmatched or duplicate failure. For example,
to revisit a case starting at seed 1196, run

```sh
SHOW=1 nix develop --no-write-lock-file --command bash misc/stream-ownership-probes/revision-5/native/run.sh 1 1196
```

The runner takes the generator, synthetic handles and vector oracle from
[round 3](../../round-3/Programs.scala). It creates one temporary test
source and adds the diagnostic and one launcher per module for this sbt
session. Cats Effect 3, ZIO 2 and ZIO 1 each use the current interpreter
and their own native adapter. No archived interpreter is loaded.

By default the seed selects how simulated handle operations return
their errors. Every third seed keeps the original typed failure. The
others throw the same object inside `map`, alone or with a running
sibling. On ZIO the latter uses `zipPar`, so the cause can contain both
the defect and interruption of the sibling. CE3 cancels a waiting child
when the failing step exits. `TYPED_ONLY=1` keeps the historical
generator behavior. Errors outside the simulated answer, including a
factory failure after handoff, keep their original path in both modes.

Each program allows injected failures and races an explicit
`requestStop()` against `open` or `use`, sometimes with an offered input.
A stop may arrive after ordinary completion. The probe checks the
delivered prefix, exact output on success, release counts and the
generator's read and dependency checks. A failed assertion or a
five-second wait timeout fails the run. The counters below are diagnostics
and do not on their own fail the run.

## Reading the counters

Each injected exception is a fresh object. A receipt means the same
object reached the traversal result or the runtime reporter. Each
reporter call counts separately. The probe checks again at least
50 ms after completion before assigning these counts. Round 9 moved
optional `awaitReleased` observations into their own counter. Earlier
versions counted a retained cleanup error as a receipt even when the
reporter had already handled it.

| Counter | Meaning |
| --- | --- |
| `injected` | Exceptions raised by the generator, including work racing cancellation. |
| `mapThrows`, `parallelThrows` | Subsets of the injected errors selected for a throw in `map` alone or with a sibling. Interruption may win before the throw runs. |
| `unmatchedWithoutFailedExit` | No receipt and no `TaskExit.Failed` carrying that same exception. Interruption can win before the backend observes a failure. |
| `unmatchedWithFailedExit` | A worker reported this failure to the interpreter but the probe found no matching receipt. Inspect delivery across cancellation and scope boundaries. |
| `duplicates` | More than one receipt of the same injected exception. Inspect the result and report counts separately. |
| `replayed` | The injected exception also appeared in the optional cleanup observation. This gives no evidence about delivery. |
| `delayed` | No receipt at the first check, but at least one at the second. |
| `untrackedReports` | Reporter calls with an exception other than the objects injected by this program. |

A seed helps reproduce the input, but it does not fix callback order.
The generator records a throw *before* native cancellation and error
conversion finish. Some synthetic asynchronous callbacks can continue
after their waiter leaves. A wrapped exception can also lose the original
identity. A finite observation window cannot prove an error disappeared.
The reporter here is the stream runtime's callback, not all backend logs.

This is the explicit-stop subset of the review workload. It does not
exercise native interruption of the caller or error handlers, which have
separate regression tests. It uses synthetic resources and small plans.
The costs of instrumentation and scheduling make it unsuitable for
throughput comparisons.
