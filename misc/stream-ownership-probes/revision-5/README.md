# Scoped Future stress check

From the repository root, add this single source to the effect test project
for one sbt session. It exercises the interpreter in the current checkout.
The archived models and trial interpreters are unnecessary.

```sh
nix develop --no-write-lock-file --command sbt --batch \
  'set effect / Test / unmanagedSources += file("misc/stream-ownership-probes/revision-5/ScopedPrograms.scala")' \
  'effect/Test/runMain spoonbill.effect.scoped.ScopedPrograms 10000 0'
```

The two arguments are the program count and the first seed, defaulting to
10,000 and 0. A failure exits nonzero and prints the seed. To focus on one
case, use count 1 and that seed. Scheduling can change the outcome of a
race even when the generated plan is identical.

The generator adapts [round 3](../round-3/Programs.scala) for Future.
It compares observed values with an independent vector calculation for
append, interleaving, transforms and nested scopes. Early termination
permits a prefix. It also checks read and step lifetimes, session close
order, one close per acquisition and no live children at root completion.

Each injected failure has a fresh exception. A handler, the outer result
or the reporter can observe it once. The retained cleanup failure from
`awaitReleased()` accounts only for that same exception. The check allows
one second for a pending report after completion and five seconds for each
awaited result. The sample counts describe test coverage.

See the [native diagnostic](native/README.md) for explicit stops on Cats
Effect 3, ZIO 1 and ZIO 2.

## Physical files, deep joins and cost

Run the following on a Unix JDK. The file check keeps the retired cursors
reachable, reads one line from each of 500 two-line file traversals and
allows two descriptors of process noise. The join check consumes a million
inputs in each direction. The final rows compare elapsed time for equal
in-memory values, including scheduling, after three warmups. Each is a
median of five samples. Run with an otherwise idle machine.

```sh
nix develop --no-write-lock-file --command sbt --batch \
  'set effect / Test / unmanagedSources += file("misc/stream-ownership-probes/revision-5/CoreCheck.scala")' \
  'effect/Test/runMain spoonbill.effect.scoped.CoreCheck'
```
