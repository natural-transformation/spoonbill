# Probes of the core's formal check

The formal check of the pure core has two halves. Lean proves the invariants
of the models, and decision tables compare the Scala code with the models row
by row. [Models, proofs and tables](../../modules/core/formal/README.md)

Each half can have holes. The tables are a test, so a change of the Scala code
may pass them. The theorems are a list, so a rule of a model may stand in no
theorem. These probes look for both. Each one makes a change that the check
ought to notice, runs the check, and says whether it did.

| Probe | What it changes | What must happen |
| --- | --- | --- |
| [boundary-sweep.mjs](boundary-sweep.mjs) | Every bound in the Scala sources of the core, moved by one step. | A table differs: a row stands at that bound. |
| [condition-sweep.mjs](condition-sweep.mjs) | Every condition in those sources, dropped. | A table differs: a row depends on that condition alone. |
| [scala-mutants.mjs](scala-mutants.mjs) | One planted defect of [scala-mutants.json](scala-mutants.json) at a time. | A table differs. |
| [model-sweep.mjs](model-sweep.mjs) | Every condition in the Lean models, dropped, and every bound in them, moved by one step, in a copy of the models. | A proof breaks: a theorem depends on that condition or that bound alone. |
| [lean-mutants.mjs](lean-mutants.mjs) | One planted defect of [lean-mutants.json](lean-mutants.json) at a time, in a copy of the models. | A proof breaks: the theorems pin the model. |
| [check-the-checks.sh](check-the-checks.sh) | One fault at a time in a copy of the proofs or the catalogue. | The verification script refuses it, in the step that is meant to. |

The three sweeps take their changes from the sources, not from a list. So a
new bound or a new condition, in the core or in a model, is swept without any
work here. The two lists hold what a sweep cannot read off the sources, such
as an answer that is exchanged for another.

## Running them

Print the tables first. The probes of the Scala sources read them from
`target/core-formal/tables`. The verification script clears
`target/core-formal`, so do not run it while a probe runs.

```sh
nix develop .#formal --no-write-lock-file --command bash scripts/verify-core-formal.sh
```

```sh
nix develop --no-write-lock-file --command node misc/core-formal-probes/scala-mutants.mjs
nix develop --no-write-lock-file --command node misc/core-formal-probes/boundary-sweep.mjs
nix develop --no-write-lock-file --command node misc/core-formal-probes/condition-sweep.mjs
nix develop --no-write-lock-file --command node misc/core-formal-probes/model-sweep.mjs
nix develop --no-write-lock-file --command node misc/core-formal-probes/lean-mutants.mjs
nix develop .#formal --no-write-lock-file --command bash misc/core-formal-probes/check-the-checks.sh
```

No probe writes to the sources of the checkout. The probes of the Scala
sources copy the repository to `target/core-formal/copy-for-<probe>`, make one
change at a time in that copy, and run sbt there. The others work on copies of
the models under `target/core-formal`. So a probe that is interrupted, or that
crashes, leaves no changed authorization check behind. A run that ends sound
removes its copy. Any other run leaves it, for whoever looks into it.

One sbt session serves all runs of a probe, so a run takes a few seconds. On
a laptop the planted defects take about two minutes, the bound sweep about
six and the condition sweep about twelve. A build of the models after one
change takes a second or two, and the model sweep about a quarter of an hour.

The five programs take the same options. `check-the-checks.sh` takes none.

| Option | Meaning |
| --- | --- |
| `--list` | Print the changes and run nothing. |
| `--shard 1/3` | Every third change, starting with the second. The parts are `0/3`, `1/3` and `2/3`. Each has a copy of its own, so they can run side by side; three sbt sessions at once are enough for a laptop. |
| `12 40 41` | Only the changes with these numbers. |

A number that names no change, a part that does not exist and a choice of
nothing are refused before anything starts, with exit status 2. A run of
nothing would pass and prove nothing.

## What a change of the Scala sources can come to

| Outcome | Meaning |
| --- | --- |
| `caught` | A table differs. |
| `caught, stopped` | The check says that it stopped before it had compared every row, because the changed code refused a fixed value that a table is built from: no digest can be built any more, for example. |
| `passes, as recorded` | [unreachable.json](unreachable.json) says why no input can tell this change from the code as it is. |
| `SURVIVED` | The tables miss the change and no record explains it. The unit tests of the core then run with the change in place, and the output says whether they see it. |
| `does not compile` | Which proves nothing. |
| `no answer` | sbt ended or stayed silent. The change is then asked once more in a new session, and this is the outcome when that one gives no answer either. It says nothing about the change. |
| `no evidence` | The check failed without a table that differs, a compile error or that line of the check. An error that sbt reports alone may be the machine's: memory that has run out, a file that is gone. |

Only a table that differs, or a stop that the check reports itself, counts as
a catch. A probe fails for a change that `SURVIVED`, that does not compile, or
that gave no answer or no evidence. It also fails for a record whose change
is caught after all, and for a record that names no change, so the list
cannot go stale. The unchanged sources must pass before the first change and
after the last one. Where an outcome says nothing about the change, the probe
shows the end of what sbt printed.

## What a change of a model can come to

| Outcome | Meaning |
| --- | --- |
| `breaks a proof` | An error of the build is inside a theorem. |
| `passes, as recorded` | The library builds, and [unreachable.json](unreachable.json) says why no theorem can depend on what the change took away: another condition of the model decides the same thing. |
| `does not build, as recorded` | The errors are outside every theorem, and a record says why this change cannot be made alone. |
| `SURVIVED` | The library builds and no record explains it: no theorem depends on what changed. |
| `fails without a broken proof` | Every error is inside a definition, a structure or an instance. The change does not build, which proves nothing. |
| `no answer` | The build did not end in ten minutes. |

A probe of the models fails for every outcome below the third, for a record
whose change breaks a proof after all, and for a record that names no change.
An error belongs to the declaration that starts above it, whatever its kind:
an error inside a structure is no broken proof, also when a theorem stands
above that structure.

## The runner of the Scala probes

The runner reads what sbt prints. sbt colours its log lines when the
environment variable `CI` is set, and it starts the first line after a
command with its prompt. The runner takes both out first. To see a probe as
GitHub runs it, set `CI=true`.

sbt runs in a process group of its own. An interrupt, and a session that is
given up, end the whole group at once, and a new session starts only when the
old one is gone. So a compiler or a test that sbt started does not stay
behind.

sbt has five minutes for each answer. `PROBE_ANSWER_SECONDS` sets another
limit; a value that is no number of seconds is refused.

## When a change survives

For a change of the Scala sources there are two cases, and the difference
matters.

1. **An input can reach it.** Then a row is missing. Add it to the table of
   that model in `modules/core/formal/SpoonbillCore/Tables`, and run the
   verification script and the probe again.
2. **No input can reach it.** Another condition decides the same thing first,
   or a library does. Name that condition in a new record of
   `unreachable.json`. A record holds the probe, the file, the line of source
   as it is, the change, and the reason. Two equal changes of equal lines are
   told apart by `occurrence`, counted from 1.

For a change of a model the two cases are these.

1. **The model has a rule that no theorem states.** Then an invariant is
   missing, or a theorem names a definition without saying what it holds. Add
   the theorem, cite it in the catalogue, and run the probe again.
2. **The condition decides nothing alone.** Another condition of the same
   model decides the same thing. Name it in a record, and name the theorem
   that shows it where there is one.

A record is a claim, so check it. For a rule that leans on a library, ask the
library: the records of the logout redirect rest on what `java.net.URI`
answers for every short text that starts with one slash.

A check inside a constructor that Scala marks private is a third case for the
Scala sources. A factory checks first, so no factory row reaches it. The
tables call such a constructor the way Java code can, through the case-class
mirror or by reflection: see the `construct` rows.

## What the sweeps do not cover

- Which answer a branch gives. A row that takes the branch compares the
  answer, and a theorem may state it, but no sweep exchanges answers. The two
  lists of planted defects do that for some.
- Each value of a record that is compared as a whole, such as a binding or a
  scope. Rows that change one value alone are chosen by hand.
- An equality that becomes an order, and the characters of a fixed text. The
  model sweep moves a comparison that is an order, and a number beside a
  comparison.
- The tables. A table is printed by a Lean function that calls a model, and
  no probe changes those functions.

## In CI

The workflow `Core formal probes` runs all six when the core, its formal
check or these probes change, and on request. One job runs the probes of the
Scala sources, another the probes of the models and of the script.
[Workflow](../../.github/workflows/core-formal-probes.yml)

The scanners, the generators and the runner have unit tests of their own.
The tests of the runner give it a stand-in for sbt: one that ends, one that
stays silent, one that fails without a reason, one that reports an error of
the machine, one that colours its lines, one that starts a process of its
own, and an interrupt in the middle of a change.
[Tests of the scanners and generators](../core-formal-probes-tests.mjs) ·
[Tests of the runner](../core-formal-probes-runner-tests.mjs)
