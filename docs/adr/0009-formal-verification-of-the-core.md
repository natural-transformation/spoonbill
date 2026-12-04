# ADR 0009 — Formal verification of the pure core

**Status** — Proposed.

## Context

The pure core decides authority: which session a slot holds, which owner a view
has, whether a grant admits an operation, how a ceremony and a replacement
end, and what a sensitive presentation disclosed. Both providers build on these
decisions. [Session and security ownership](0003-session-and-security-ownership.md) ·
[Browser authority and provider boundaries](0008-domain-context-map.md)

The rules are small, pure and total, so unit tests state them well case by
case. Several of them are claims about every history, though: a released fence
never validates again, a generation never wraps, a revoked grant never admits
an execution, a counter never repeats. No finite set of cases shows such a
claim. Before this decision they were written as comments and law tables, and
each test showed one history.

## Decision

Model every decision of `modules/core` in Lean 4 and prove its invariants for
every input. Keep the models, the proofs and the catalogue of invariants next
to the module. [Models, proofs and catalogue](../../modules/core/formal/README.md)

Tie the models to the Scala code with decision tables. Each model prints what
it decides for a finite set of inputs: every state shape, every refusal, the
boundaries of each counter, time around each deadline, and each way a
reference can be missing. A program in the core's test sources calls the Scala
code with the same inputs and compares every answer.
[Scala check](../../modules/core/src/test/scala/spoonbill/core/formal/CheckCoreModels.scala)

Run both in the CI job `core-formal`, from a Nix shell of its own, with one
script. The script also fails for a proof that rests on `sorry` or on the
compiler, and for a catalogue row that names no theorem or one that does not
exist.
[Verification script](../../scripts/verify-core-formal.sh)

Probe the table check itself, because it is a test and can have holes. The
probes move every bound of the Scala sources by one step, drop every
condition, plant listed defects in the sources and in the models, and plant
faults that the script must refuse. Each change is made in a copy of the
repository, never in the checkout. They run in a workflow of their own, when
the core, its check or the probes change.
[Probes](../../misc/core-formal-probes/README.md)

### Why Lean

| Option | Result |
| --- | --- |
| Lean 4 | Chosen. A theorem holds for all inputs, a small kernel checks it, the models are executable, and the pinned nixpkgs provides the toolchain. |
| TLA+ with TLC | Checks a bounded model, not all inputs. Weak for the string rules of the view key. Its models do not run, so nothing compares them with the Scala code. |
| Dafny | Also proves for all inputs, and its models run. It adds a .NET toolchain, and a proof that the solver finds can break with the solver's version. |
| Stainless | Verifies Scala, but not `UUID`, `Instant` and the null checks that the core's sources use. It would verify a rewritten model too, and nixpkgs has no package for it. |

## What this establishes

A theorem is about a model. The table check is what carries it to the Scala
code, and that check is a test: it is finite. So the claim is in two parts.
The invariants hold for the models, for every input, by proof. The Scala code
answers as the models do on every row of the tables.

The JDK and the Scala library are taken as given, and the tables test each
assumption on samples. No model has two writers: a provider still has to read,
decide and write atomically. Every time is the caller's, and no model assumes
that it moves forward. A slot keeps the ceremony id of its reservation alone,
so which reservation is presented at activation is the provider's part.
[What is not verified](../../modules/core/formal/README.md#what-is-not-verified)

A row of the catalogue is prose, and only review shows that it says what its
theorems say. A row is written from the hypotheses of its theorems, and it is
tested by trying to build a counterexample against the model.

The probes show what the checks catch. A bound of a Scala source that is
moved, a condition that is dropped and a listed defect must each fail the
table check, unless a record names the other condition that decides the same
thing first. A defect in a model must break a proof, which shows that the
theorems pin the model down. [Evidence](#evidence)

## Consequences

A change to a decision of the core now has three parts: the Scala code, its
model, and the proofs. Lean names every theorem that the change breaks. The
table check fails until the model and the code agree again. A new invariant
gets a theorem and a row in the catalogue.

The costs are a second language in the repository, and a CI job that downloads
the Lean toolchain (a closure of about 2.8 GB). The proofs themselves check in
under a minute. The job is separate, so the other jobs do not carry the
download. It is not a required check until the branch protection of `main`
lists it.

The probes take about twenty minutes on a laptop, so their workflow runs only
when its paths change. A new bound or a new condition in the core then needs a
row in a table, or a record with its reason, before that workflow passes.

A defect that the table check does not see is a hole in the tables. The first
run of planted defects found three. A subject of 257 characters was accepted in
one place and still refused by a later comparison, so no row showed it. A port
of zero and a redirect with a doubled slash were read only by the rows that
test the URI parser, not by a row that asks the rule. The tables now hold a row
for each: the subjects at the bound on both sides, every origin and every
redirect on its own.

A review of the branch then showed that this was not enough. The gate passed
with six defects in place: three in models, two in the Scala sources, and a
catalogue row without a theorem. The planted defects came from the same view
as the tables, so they could not show what that view lacked. What the review
found, by kind, and what changed:

- A row of the catalogue said more than its theorems. Six rows are narrower
  now. One of them marks a limit of the slot, which keeps the ceremony id of a
  reservation and nothing else of it.
- A reachability theorem did not start from the factory, so a wrong factory in
  the model broke no proof. It starts there now.
- The check wrote two different answers alike: a success and an empty refusal,
  and an id or a text with less than it holds. Every answer is exact now.
- A table never changed some value alone, or gave several values one number.
  Each of those values now differs alone in some row.
- The gate compared the number of citations with the number of rows. It checks
  each row.

Bounds were the next weak spot: reading one table showed two without a row. A
sweep now moves every bound of the Scala sources by one step, one at a time:
each ordered comparison, each number or character beside one, each named
bound, each repetition in a pattern, the last value of a counter, and every
other whole number of the arithmetic. It takes its moves from the sources, not
from a list. It found eleven more bounds without a row, and the tables hold
them now. Six moves remain that no input can tell from the code as it is. Three guard the length prefix of a view key, which
later checks decide anyway. One guards a generation that the ceremony's own
generation fixes. Two guard a space in a redirect, which `java.net.URI`
refuses.

A second sweep drops every condition, one at a time. Each part of a chain of
`&&` becomes true, each part of a chain of `||` becomes false, and a condition
that stands alone becomes both. Of 440 drops the tables missed 26.

- Two were plain gaps: a loopback origin with a scheme that is neither `http`
  nor `https`, and a subject that is empty on the predecessor and the successor
  while the ceremony has no challenge.
- Eight were the checks of four constructors that Scala marks private. No
  factory can trip them, because each factory checks first. The tables now
  call those constructors as Java code can. Four of the eight had no unit test
  either.
- Sixteen guard something that another condition already decides, so no input
  tells the drop apart. Five are in the redirect rule, where `java.net.URI`
  already refuses the text or finds no scheme and no authority after one
  slash. Seven are in the replacement rules, where the comparison with the
  ceremony or the reservation's own bounds decides. Two are in the view key,
  where the rebuilt key is compared with the text. One is in the origin rule
  and one in the ceremony, each repeated by another condition of the same
  rule.

What no sweep covers is which answer a branch gives, and each value of a
record that is compared as a whole. The rows cover those as they were chosen.

A second review showed both limits at work. It made four changes to the
Scala sources and the gate passed. It also found three faults in the runner
of the probes. What it found, by kind, and what changed:

- Rows that shared their settings. Every configuration that `create`
  accepted had the same cookie names, lifetime, origin and redirect, so a
  factory that stored another lifetime passed. Three accepted configurations
  now have settings in which every value differs from its default, and a row
  compares all nine.
- An answer that was compared with less than it holds. A refused name was
  read as no name, so another refusal passed. The model has the refusal now,
  and the check compares it.
- A claim of coverage that was wider than the rows. Four records were said to
  have rows that call their constructor and had none. Each has them now.
- Rows of equality that never differed in one place alone. Two digests now
  differ in each of the 32 bytes in turn.
- One more row of the catalogue without its qualifier. Every row was then
  read against the hypotheses of its theorems, by trying to build a
  counterexample in the model. Seventeen more rows are narrower or more exact
  now, one section states the range it assumes, and nine rows cite a theorem
  that they lacked.
- A runner that counted a lost sbt session as a catch, that left its change
  in the sources when it was interrupted, and that passed when a number
  named no change. It works in a copy of the repository now. Only a table
  that differs, or an exception that sbt reports, counts as a catch. A lost
  session is asked once more, and a choice of nothing is refused.

The first run of the probes on GitHub then stopped at once. sbt colours its
log lines where the variable `CI` is set, and the runner read plain text, so
it did not see that the unchanged sources passed. It takes the colour codes
out now, a test gives it coloured lines, and a failed first check says why.
The runner had only run on a laptop until then.

### When to revisit

- A verifier accepts the core's Scala sources as they are. Then it can prove
  the invariants on the code, and the models and the tables can go.
- The table check stops catching planted defects, or a defect of the core
  reaches a provider although its invariant has a theorem. Then the tables no
  longer carry the theorems to the code.
- The core's decisions move into another module or language.

A redesign has to keep four things: the catalogue of invariants in plain
words; proofs for every input of the history properties; a mechanical check
that ties the proofs to the code that ships; and planted defects, with a sweep
of every bound and every condition, that show the check works.

## Evidence

On the branch that introduced the check. The probes repeat every line from
the fourth on.

| Check | Result |
| --- | --- |
| Theorems | 275 written in the sources. With the ones Lean derives, 1,305 theorems rest on the standard axioms at most. |
| Invariants in the catalogue | 88, which cite 230 of the theorems. |
| Rows on which the Scala code answers as the models do | 259,683 of 259,683, in 13 tables. |
| Planted defects in the Scala sources, one at a time | 80. All fail the check, and none by stopping it. The first run, of 63, caught 60. Two reviews then made six changes to the sources that passed: a defect for each is in this list now. |
| Planted defects in the Lean models, one at a time | 32. Each breaks at least one proof. A review planted three that broke none. Two of them are in this list now. The third changes rows of a table, so the comparison fails. |
| Bounds of the Scala sources, each moved by one step | 207 moves. 193 change a row. 8 stop the check before it compares a row. 6 cannot be told apart by any input. |
| Conditions of the Scala sources, each dropped | 440 drops. 417 change a row. 7 stop the check before it compares a row. 16 cannot be told apart by any input. |
| Faults planted in the gate itself | 5: a `sorry`, a `sorry` with warnings allowed, a `native_decide`, a catalogue row that names a theorem that does not exist, and a row that names none. Each is refused. |
