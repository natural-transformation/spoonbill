# Probes of the core's formal check

The formal check of the pure core has two halves. Lean proves the invariants
of the models, and decision tables compare the Scala code with the models row
by row. [Models, proofs and tables](../../modules/core/formal/README.md)

The second half is a test, so it can have holes. These probes look for them.
Each one makes a change that the check ought to notice, runs the check, and
says whether it did.

| Probe | What it changes | What must happen |
| --- | --- | --- |
| [boundary-sweep.mjs](boundary-sweep.mjs) | Every bound in the Scala sources of the core, moved by one step. | A table differs: a row stands at that bound. |
| [condition-sweep.mjs](condition-sweep.mjs) | Every condition in those sources, dropped. | A table differs: a row depends on that condition alone. |
| [scala-mutants.mjs](scala-mutants.mjs) | One planted defect of [scala-mutants.json](scala-mutants.json) at a time. | A table differs. |
| [lean-mutants.mjs](lean-mutants.mjs) | One planted defect of [lean-mutants.json](lean-mutants.json) at a time, in a copy of the models. | A proof breaks: the theorems pin the model. |
| [check-the-checks.sh](check-the-checks.sh) | One fault at a time in a copy of the proofs or the catalogue. | The verification script refuses it at the expected step. |

The two sweeps take their changes from the sources, not from a list. So a new
bound or a new condition in the core is swept without any work here.

## Running them

Print the tables first. The probes of the Scala sources read them from
`target/core-formal/tables`.

```sh
nix develop .#formal --no-write-lock-file --command bash scripts/verify-core-formal.sh
```

```sh
nix develop --no-write-lock-file --command node misc/core-formal-probes/scala-mutants.mjs
nix develop --no-write-lock-file --command node misc/core-formal-probes/boundary-sweep.mjs
nix develop --no-write-lock-file --command node misc/core-formal-probes/condition-sweep.mjs
nix develop --no-write-lock-file --command node misc/core-formal-probes/lean-mutants.mjs
nix develop .#formal --no-write-lock-file --command bash misc/core-formal-probes/check-the-checks.sh
```

No probe writes to the sources of the checkout. The first three copy the
repository to `target/core-formal/copy-for-<probe>`, make one change at a time
in that copy, and run sbt there. The other two work on copies of the models
under `target`. So a probe that is interrupted, or that crashes, leaves no
changed authorization check behind: an interrupt ends its sbt, and the
checkout is as it was.

One sbt session serves all runs of a probe, so a run takes a few seconds. On
a laptop the planted defects take about two minutes, the bound sweep about
six and the condition sweep about twelve.

| Option | Meaning |
| --- | --- |
| `--list` | Print the changes and run nothing. |
| `--shard 1/3` | Every third change, starting with the second. The parts are `0/3`, `1/3` and `2/3`. Each has a copy of its own, so they can run side by side; three sbt sessions at once are enough for a laptop. |
| `12 40 41` | Only the changes with these numbers. |

A number that names no change, a part that does not exist and a choice of
nothing are refused before sbt starts, with exit status 2. A run of nothing
would pass and prove nothing.

## What a change can come to

| Outcome | Meaning |
| --- | --- |
| `caught` | A table differs. |
| `caught, stopped` | The check stops before it compares a row, with an exception that sbt reports: for example no digest can be built any more. |
| `passes, as recorded` | [unreachable.json](unreachable.json) says why no input can tell this change from the code as it is. |
| `SURVIVED` | The tables miss the change and no record explains it. The unit tests of the core then run with the change in place, and the output says whether they see it. |
| `does not compile` | Which proves nothing. |
| `no answer` | sbt ended or stayed silent. The change is then asked once more in a new session, and this is the outcome when that one gives no answer either. It says nothing about the change. |
| `no evidence` | The check failed without a table that differs, a compile error or an exception. |

Only a table that differs, or an exception from the changed code, counts as a
catch. A probe fails for a change that `SURVIVED`, that does not compile, or
that gave no answer or no evidence. It also fails for a record whose change
is caught after all, and for a record that names no change, so the list
cannot go stale. The unchanged sources must pass before the first change and
after the last one. If they do not, the probe says why and shows the end of
what sbt printed.

The runner reads what sbt prints. sbt colours its log lines when the
environment variable `CI` is set, so the runner takes the colour codes out
first. To see a probe as GitHub runs it, set `CI=true`.

sbt has five minutes for each answer. `PROBE_ANSWER_SECONDS` sets another
limit.

## When a change survives

There are two cases, and the difference matters.

1. **An input can reach it.** Then a row is missing. Add it to the table of
   that model in `modules/core/formal/SpoonbillCore/Tables`, and run the
   verification script and the probe again.
2. **No input can reach it.** Another condition decides the same thing first,
   or a library does. Name that condition in a new record of
   `unreachable.json`. A record holds the probe, the file, the line of source
   as it is, the change, and the reason. Two equal changes of equal lines are
   told apart by `occurrence`, counted from 1.

A record is a claim, so check it. For a rule that leans on a library, ask the
library: the records of the logout redirect rest on what `java.net.URI`
answers for every short text that starts with one slash.

A check inside a constructor that Scala marks private is a third case. A
factory checks first, so no factory row reaches it. The tables call such a
constructor the way Java code can, through the case-class mirror or by
reflection: see the `construct` rows.

## What the sweeps do not cover

- Which answer a branch gives. A row that takes the branch compares the
  answer, but no sweep swaps answers.
- Each value of a record that is compared as a whole, such as a binding or a
  scope. Rows that change one value alone are chosen by hand.
- The models. A sweep changes the Scala sources only. A wrong model is the
  business of `lean-mutants.mjs` and of review.

## In CI

The workflow `Core formal probes` runs all five when the core, its formal
check or these probes change, and on request.
[Workflow](../../.github/workflows/core-formal-probes.yml)

The scanners, the two generators and the runner have unit tests of their own.
The tests of the runner give it a stand-in for sbt: one that ends, one that
stays silent, one that fails without a reason, one that colours its lines,
and an interrupt in the middle of a change.
[Tests](../core-formal-probes-tests.mjs)
