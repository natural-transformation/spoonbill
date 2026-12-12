# Probes of the core's formal check

The formal check of the pure core has two halves. Lean proves the invariants
of the models, and decision tables compare the Scala code with the models row
by row. [Models, proofs and tables](../../modules/core/formal/README.md)

Each half can have holes. The tables are a test, so a change of the Scala code
may pass them. The theorems are a list, so a rule of a model may stand in no
theorem. These probes look for both. Each one makes a change that the check
ought to notice, runs the check, and says whether it did. Two of them make no
change: one reads the tables and says what they never ask, and one asks a URL
engine whether a browser sends each origin that the tables accept.

| Probe | What it changes | What must happen |
| --- | --- | --- |
| [boundary-sweep.mjs](boundary-sweep.mjs) | Every bound in the Scala sources of the core, moved by one step. | A table differs: a row stands at that bound. |
| [condition-sweep.mjs](condition-sweep.mjs) | Every condition in those sources, dropped. | A table differs: a row depends on that condition alone. |
| [scala-mutants.mjs](scala-mutants.mjs) | One planted defect of [scala-mutants.json](scala-mutants.json) at a time. | A table differs. |
| [table-parts.mjs](table-parts.mjs) | Nothing. It reads the printed tables. | Every part of an input decides a row: two rows differ in it alone, and the model answers them differently. And every ASCII character decides a row in the first and in the last place of a text. |
| [origin-soundness.mjs](origin-soundness.mjs) | Nothing. It reads the printed policy table and asks the `URL` class of Node. | Every origin that the model accepts is the origin that the engine sends for it, except one that the engine refuses for a label of [origin-exceptions.json](origin-exceptions.json), each with its reason. |
| [model-sweep.mjs](model-sweep.mjs) | Every condition in the Lean models (the files directly in `SpoonbillCore/`, and those that the model map of the formal README links), dropped, and every bound in them, moved by one step, in a copy of the models. | A proof breaks: a theorem depends on that condition or that bound alone. |
| [lean-mutants.mjs](lean-mutants.mjs) | One planted defect of [lean-mutants.json](lean-mutants.json) at a time, in a copy of the models. | A proof breaks: the theorems pin the model. |
| [check-the-checks.sh](check-the-checks.sh) | One fault at a time in a copy of the proofs or the catalogue. | The verification script refuses it, in the step that is meant to. |

The three sweeps take their changes from the sources, not from a list. So a
new bound or a new condition, in the core or in a model, is swept without any
work here. The two lists hold what a sweep cannot read off the sources, such
as an answer that is exchanged for another. The probe of the tables takes its
parts from the tables, so a new field of a record is a new part.

## Running them

The formal shell supplies Node 24, Lean, sbt and the JDK for all the checks
below. No PostgreSQL instance is needed.

Print the tables first. The probe of the tables and the probes of the Scala
sources read them from `target/core-formal/tables`. The verification script
clears `target/core-formal`, so it refuses to start while a probe uses that
directory, and the probes refuse to start while the script runs.

Each probe marks the directory that it uses with a file of the same name in
`target/core-formal-locks`, such as
`target/core-formal-locks/copy-for-scala-mutants.lock`, which holds the
probe's process id. The marks are kept outside `target/core-formal`, so the
script, as it clears that directory, never meets a mark that a probe writes
at that moment. The probe of the tables and the check of what a browser
sends mark `tables`, unless they are given tables elsewhere. The script
marks `target/core-formal` with a file beside
it, `target/core-formal.lock`. A mark goes when its process ends.

- While the process of a probe's mark runs, the script names the probe's
  directory and its process, deletes nothing and fails.
- While the script's process runs, a probe says so and stops with exit status
  2. It has then written its mark and removed it again, and has made or read
  nothing else. A second run of the script fails too.
- A mark whose process has ended, left by a run that was killed or
  interrupted outright, is stale. The script reports a stale mark of a probe
  and removes it; a probe passes over a stale mark of the script.

Each side writes its own mark before it reads the other's. So of a probe and
the script that start at the same moment, at least one sees the other.

```sh
nix develop .#formal --no-write-lock-file --command bash scripts/verify-core-formal.sh
```

```sh
nix develop .#formal --no-write-lock-file --command node misc/core-formal-probes/table-parts.mjs
nix develop .#formal --no-write-lock-file --command node misc/core-formal-probes/origin-soundness.mjs
nix develop .#formal --no-write-lock-file --command node misc/core-formal-probes/scala-mutants.mjs
nix develop .#formal --no-write-lock-file --command node misc/core-formal-probes/boundary-sweep.mjs
nix develop .#formal --no-write-lock-file --command node misc/core-formal-probes/condition-sweep.mjs
nix develop .#formal --no-write-lock-file --command node misc/core-formal-probes/model-sweep.mjs
nix develop .#formal --no-write-lock-file --command node misc/core-formal-probes/lean-mutants.mjs
nix develop .#formal --no-write-lock-file --command bash misc/core-formal-probes/check-the-checks.sh
```

No probe writes to the sources of the checkout. The probes of the Scala
sources copy the repository to `target/core-formal/copy-for-<probe>`, make one
change at a time in that copy, and run sbt there. The probes of the models
and of the script work on copies of the models under `target/core-formal`,
and the probe of the tables only reads. So a probe that is interrupted, or
that crashes, leaves no changed authorization check behind. A run that ends
sound removes its copy. Any other run leaves it, for whoever looks into it.

One sbt session serves all runs of a probe, so a run takes a few seconds. On
a laptop the planted defects take about two minutes, the bound sweep about
six and the condition sweep about twelve. A build of the models after one
change takes a second or two, and the model sweep about a quarter of an hour.
The probe of the tables starts nothing and takes a few seconds.

The five programs that make changes take the same options.
`check-the-checks.sh` takes none. `table-parts.mjs` takes `--list`, which
prints every part with its state, and `--tables <directory>` for tables that
were printed elsewhere.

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
| `passes, though recorded as not building` or `does not build, though recorded as passing` | The record expects the other of the two. A change that did not build and builds now is no recorded pass: by then no theorem depends on what it takes away. |

A record of a model change names its `outcome`: `passes` or `does not build`.
A probe of the models fails for every outcome below the third, for a record
whose change breaks a proof after all, and for a record that names no change.
An error belongs to the declaration that its line is in, whatever its kind:
an error inside a structure is no broken proof, also when a theorem stands
above that structure. An error in a command between two declarations, such
as `attribute` or `end`, belongs to neither, and a comment holds no
declaration. Lean puts some errors at the documentation comment above a
declaration's head; such an error, like one at a blank line, is read at the
next line that holds code.

## What a part of an input can come to

The probe of the tables splits each cell of an input into its parts: the ids
of a binding, the fields of a record. A part is named by its place. In
`operation-authorization reserve 1/2/3` it is the third value of the second
value of the first argument of `reserve`: the session of the grant's binding.
A word in front of a record is a step of the place: `1/5/R/1` is the owner of
a grant that is reserved.

| Outcome | Meaning |
| --- | --- |
| `decides` | Two rows differ in the part alone, both hold a present value there, and the model answers them differently. No code can pass both rows and ignore the part. |
| `never decides, as recorded` | Rows differ in the part alone and the answer stays. [unread-parts.json](unread-parts.json) says why the model does not read the part in that operation. |
| `one value, as recorded` | No two rows differ in the part alone, and a record says why the table has nothing to ask. |
| `decides together, as recorded` | A record names the part with others. A record of the core holds one value in all of them, so none can differ alone. Two rows differ in all of them, and the model answers them differently. |
| `never decides together, as recorded` | The same, but the answer stays, and the record says why the model reads none of them. |
| `NEVER DECIDES` | Rows differ in the part alone, the answer stays, and no record explains it. |
| `ONE VALUE` | No two rows differ in the part alone: the table never asks about a second value. |

A missing value beside a present one is no second value: `null`, an empty
`Option` and an `Option` that holds `null` do not count. A part is judged
over all the forms of a record that hold it: the expiry of a grant decides
when it decides for a grant in one of its states.

A part that is a text has a second outcome, named `<part>#characters`.

| Outcome | Meaning |
| --- | --- |
| `decides` | Every ASCII character decides a row in the first place of the text and in the last: two rows differ in that one character alone, and the model answers them differently. A text of one character does not count, since its first place is its last. |
| `some characters never decide, as recorded` | A record says why the rule on this text is no set of characters. |
| `SOME CHARACTERS NEVER DECIDE` | The output names the characters. |

The probe fails for every outcome in capitals, for a record whose part has
another state than the record says, and for a record that names no part.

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

For a part of a table that does not decide there are three cases.

1. **The table never asks.** Every row holds the same value there, or the
   value changes only together with another. Add a row beside an existing
   one that differs in this part alone, in a state where the model reads it.
   A list of changes, such as `grantChanges` in the table of the grant,
   gives every record of a table such a neighbour for each of its values.
2. **The model does not read the part in that operation.** Add the rows all
   the same, so that the answer is seen to stay, and name what the operation
   reads in a record of `unread-parts.json`.
3. **The part cannot differ alone.** A record of the core holds one value in
   two places, and refuses a record where they differ. Add a row that changes
   both, and name the parts in one record with the state `decides together`.

A record is a claim, so check it. For a rule that leans on a library, ask the
library: `origin-soundness.mjs` asks the URL engine of Node about every origin
that the rule on origins accepts.

A check inside a constructor that Scala marks private is a third case for the
Scala sources. A factory checks first, so no factory row reaches it. The
tables call such a constructor the way Java code can, through the case-class
mirror or by reflection: see the `construct` rows.

## What the sweeps do not cover

- Which answer a branch gives. A row that takes the branch compares the
  answer, and a theorem may state it, but no sweep exchanges answers. The two
  lists of planted defects do that for some.
- A value that a decision reads from the wrong place: a constant, or the
  field of another record. The sweeps drop and move; they do not exchange. The
  probe of the tables covers it from the other side: every part of an input
  has a second value in a row where it decides alone.
- A part that the model does not read in an operation. The rows show that
  the answer stays for the values that they hold, and the record names what
  the operation reads. That the model reads it in no other state is read in
  the model.
- A character in the middle of a text. Every ASCII character is asked in the
  first place and in the last.
- An equality that becomes an order, and the characters of a fixed text. The
  model sweep moves a comparison that is an order, and a number beside a
  comparison.
- The tables. A table is printed by a Lean function that calls a model, and
  no probe changes those functions. The probe of the tables checks what they
  ask, not what they answer.

## In CI

The workflow `Core formal probes` runs all seven when the core, its formal
check or these probes change, and on request. One job prints the tables and
runs the probes that read them: the probe of the tables and the probes of
the Scala sources. Another runs the probes of the models and of the script.
[Workflow](../../.github/workflows/core-formal-probes.yml)

The scanners, the generators and the runner have unit tests of their own.
The tests of the runner give it a stand-in for sbt: one that ends, one that
stays silent, one that fails without a reason, one that reports an error of
the machine, one that colours its lines, one that starts a process of its
own, and an interrupt in the middle of a change.
The probe of the tables is tested on small tables: a part that decides, one
whose answer stays, one that no row changes alone, and a text with a
character left out.
[Tests of the scanners and generators](../core-formal-probes-tests.mjs) ·
[Tests of the runner](../core-formal-probes-runner-tests.mjs) ·
[Tests of the probe of the tables](../core-formal-probes-table-tests.mjs)
