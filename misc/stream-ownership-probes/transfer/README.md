# Sustained transfers on one page

From the repository root, run the Future check with JDK 21.

```sh
nix develop --no-write-lock-file --command bash misc/stream-ownership-probes/transfer/run.sh
```

The [runner](run.sh) uses the [shared build setup](../common.sh) for
dependencies, then compiles the current checkout's effect sources and
[TransferCheck](TransferCheck.scala) into a fresh temporary directory.
Its path and `transfer.log` are available after the run. Set `PROBE_BASE`
to a previous prepared build to skip sbt. An optional positive argument
sets the number of measured copies per phase (default 128).

One page repeatedly offers and transfers 1 MiB in 64 chunks of 16 KiB.
Every write updates a CRC on the same single-thread scheduler. First
the scheduler runs without a requested delay, then it waits at least
1 ms per write to simulate a slow destination. Each phase starts with
eight warmups. Each copy checks ordered bytes, backpressure, EOF, one
finish, both closes and return to the original child count.

Elapsed time covers the measured batch. The median and 95th percentile
cover individual copies from setup through release. Allocation is the
change in the JDK's estimate across all JVM threads divided by the copy
count. It includes the fixture, scheduled work and JVM background
activity. The input arrays are allocated once before measurement.
This measures an in-memory workload on a shared machine. Scheduling,
warmup and GC can change the results.

## Optional round 5 review replay

The supplied review suite lives outside the PR. If you have it, point
`review.sh` at its directory. Run from a committed checkout. For example,
when the review files are in the main working tree, run

```sh
review="$(git worktree list --porcelain | sed -n '1s/^worktree //p')/docs/stream-proposal-review-probes-2026-12-29-round-5"
PROBE_SECONDS=8 nix develop --no-write-lock-file --command bash misc/stream-ownership-probes/transfer/review.sh "$review"
```

The [runner](review.sh) builds the committed head, then compiles the
supplied cases with [ReviewAdapter](ReviewAdapter.scala). It does not
apply the review patches. Leave `PROBE_BASE` unset unless its classpaths
already describe this exact build. The time limit controls sampling
in the timing probes. Counts vary with scheduling.

Check the printed observations too. Every opening should say `right`.
Foreign handles should be refused and still yield their first value at
home. Expect one fallback report with no lanes and zero retained hub
links. In `LiveMain`, deliberately blocked source and sink closes require
rescue. All other waits should resolve. Read the [experiment notes](../../../docs/stream-ownership-experiments.md#revision-7-implementation)
for the remaining controls, including the polling experiment on the
reviewed head. The ordinary suites and sustained copy check are
independent of these external files.
