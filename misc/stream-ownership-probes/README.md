# Stream ownership experiments

These are the December 28–30 review fixtures, including failed designs.
The [experiment notes](../../docs/stream-ownership-experiments.md) explain
the observations. The trial interpreters are partial. They run outside the
library build and use frozen models so later revisions cannot change the
questions being tested.

## Current implementation

The [hub credit comparison](../../docs/scoped-hub-credit-review-guide.md)
measures a publication followed by subscriber requests with every lane
active and with one stalled. The [runner](hub-credit/run.sh) uses the
same workloads before and after the routing change.

The [round 7 runner](round-7/run.sh) uses the supplied `CloseErrors`
and `BusyPromise` fixtures on the committed checkout. Run it from
the root as described in the [guide](../../docs/scoped-stream-core-review-guide.md#local-review).
Check for one caller on normal exit and one report per distinct hidden
close failure, including when two closes fail. The [experiment notes](../../docs/stream-ownership-experiments.md#round-7-review)
give the negative controls and busy executor timings. Wall time varies
with load. The adapter test checks the actual queue entries.

The [page check](round-8/page.sh) includes all its fixtures. From the
repository root run `nix develop --no-write-lock-file --command bash misc/stream-ownership-probes/round-8/page.sh`.
It counts executor rounds for a resource, an unread cursor, an empty
stream and complete traversals. See the [budgets and optional runs](../../docs/scoped-stream-core-review-guide.md#remaining-limits).

The [round 6 replay](round-6/README.md) runs the supplied admission,
callback registration, hub and optional socket trials against the
committed checkout. See the [correctness results](../../docs/stream-ownership-experiments.md#round-6-review)
for the failures, negative controls and remaining limits.

The [queue admission experiment](queue-admission/README.md) compares
permission orders under independent and shared stops. The [revision 7
proposal](../../docs/stream-merge-cancellation-proposal.md#what-changed-in-revision-7)
describes the current ownership rules. The [transfer check](transfer/README.md)
measures repeated copies on a long-lived page with a fast and a delayed
destination.

The [readiness probes](readiness-0470c6e8/README.md) reproduce the
transfer, Future, queue and hub cases that prompted
[revision 6](https://github.com/natural-transformation/spoonbill/blob/bc752464d5ba760c4153a6bb2fd944df332a533d/docs/stream-merge-cancellation-proposal.md#what-changed-in-revision-6).
The guide distinguishes the original failures from current results.
Apply the diagnostic patches only to the baseline named there.

See [revision 5](revision-5/README.md) for generated Future programs, file
descriptors, deep joins and comparative elapsed time. The
[native diagnostic](revision-5/native/README.md) exercises the three native
adapters in this checkout. Only the historical checks below need the
baseline commit.

## Run the archived models and trials

From the repository root, use Bash, Git, Python 3 and the JDK 21 development
shell. Each command creates and prints a fresh temporary directory. It
archives production commit `2124fe2a` there and runs sbt once to obtain the
Scala 3.3.9 test classpaths. Keep the directory for logs or reuse its
`base` subdirectory as a read-only build via `PROBE_BASE`. A round 2 build
covers all three runners. The compiler jars are located from the sbt
classpath, with `PROBE_COMPILER_CP` as an override for other cache layouts.

```sh
nix develop --no-write-lock-file
cd misc/stream-ownership-probes
bash round-2/run.sh model api follow-up
bash revision-4/run.sh walk plant cost
bash round-3/run.sh model follow-up
```

Pass one or more steps in the same invocation to share compilation. Each
round's default is `model`. The middle runner defaults to `walk`.

| Runner | Other steps |
| --- | --- |
| `round-2` | `trial` runs Future cases and random plans. `native` compares six backends and includes fs2 and ZIO Streams controls. `cost` measures calling-thread CPU and allocation. `plant` tries 49 and 54 defects. |
| `round-3` | `checks` compares Future, ZIO 2, Cats Effect 3 and ZIO 1. `programs` generates plans. `cost` measures process CPU and elapsed time. `plant` tries 98 and 103 defects. |

The browser check uses a loopback server and Playwright's download handling.
Run from the repository root. It counts requests for seven media types
with and without a size. It does not test retries or Spoonbill's server.

```sh
nix develop .#browser --no-write-lock-file --command node misc/stream-ownership-probes/round-2/requests.cjs chromium
nix develop .#browser --no-write-lock-file --command node misc/stream-ownership-probes/round-2/requests.cjs webkit
```

## Read the results

* `model` runs ScalaTest and a bounded state walk on both variants.
  `written` combines the unchanged files in `shared/` with the round's
  `model/`. `changed` applies that round's `1-model.diff` to a copy.
  Round 2 starts with revision 3 and counts ordinary reads as work in
  the changed trial. Its `api` step includes three intentional compile
  failures among seven examples. The changed trial emits an exhaustivity
  warning for `Stream.Using`, handled via a `Model.session` guard.
* `revision-4` replays the old walk with revision 4 scope decisions and
  the original event vocabulary. Its `plant` runs the 16 supplemental faults
  against revision 4. Its `cost` uses the round 2 API with read accounting
  enabled. The three diffs reconstruct the historical scope sources.
  Look at the run labels above the rows for iterator, affected IDs, affected
  IDs, iterator and finally the discarded key-set scan. Each runs in a
  separate JVM. All rows use the same “with my changes” shim.
* Round 3 starts with revision 4. Its changed trial adds separate traversal
  and offer scopes, tracks the origins of consumer values and isolates
  acquisition in a worker. `inline` runs work in the consumer's fiber.
  `masked` protects creation in place. Search for `CHOICE` for assumptions.
* `follow-up` repeats gated probes on each changed trial three times.
  Round 2 covers session closure, exits, pending reads, publication and
  self-cancellation. Round 3 covers aliased claims, retained links after
  EOF, duplicate reports and independent interruption. Its additional
  `nobody` walk assumes no child caller after parent stop.
* Inspect diagnostic output even when a command exits successfully.
  Round 3's random oracle compares exception identity, skips error counts
  for the interruption branch and can miss a loss when a root cleanup
  error exists. Set `SHOW=1` for traces and `PROBE_SECONDS` for the random
  run duration per case (default 6). Counts and timings vary.
* `plant` recompiles each change in isolation and lists surviving defects.
  A compilation failure or aborted suite fails the runner. Set
  `PROBE_LIMIT=1` for a quick check of the first change in each catalog.

The adapted runners share setup and mutation execution, run backend
comparisons serially and leave temporary output for inspection. The Scala
checks count open descriptors via the Unix JDK management bean and use
a missing file in the fresh working directory.
