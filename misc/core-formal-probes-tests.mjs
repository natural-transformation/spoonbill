import assert from 'node:assert/strict';
import test from 'node:test';
import {spawnSync} from 'node:child_process';
import {mkdtempSync, readFileSync, rmSync, symlinkSync} from 'node:fs';
import {tmpdir} from 'node:os';
import {join, relative} from 'node:path';
import {fileURLToPath} from 'node:url';
import {named, nameOf, scalaFiles, sources, stretches, structure} from './core-formal-probes/scala-source.mjs';
import {library, mappedModels, modelFiles} from './core-formal-probes/lean-source.mjs';
import {moves} from './core-formal-probes/boundary-sweep.mjs';
import {drops} from './core-formal-probes/condition-sweep.mjs';
import {brokenTheorems, declarations, structure as leanStructure} from './core-formal-probes/lean-source.mjs';
import {drops as modelDrops, moves as modelMoves} from './core-formal-probes/model-sweep.mjs';
import {outcomeOf, recordedOutcomes, soundOutcomes} from './core-formal-probes/lean-kit.mjs';

// How the probes read the sources and what changes they make of them. The
// runner of the probes has tests of its own: core-formal-probes-runner-tests.mjs.
const notes = changes => changes.map(change => change.note);

test('comments are no code, and a literal keeps its place', () => {
  const text = 'val a = 1 // b >= 2\n/* c /* nested */ <= 3 */ val d = "e && f" + \'g\'';
  assert.deepEqual(stretches(text).map(part => [part.kind, text.slice(part.from, part.to)]), [
    ['code', 'val a = 1 '], ['code', '\n'], ['code', ' val d = '], ['string', '"e && f"'], ['code', ' + '], ['string', "'g'"],
  ]);
  // The comments are blank, at their own length, and each literal is filled with quotes.
  assert.equal(structure(text), `val a = 1 ${' '.repeat(9)}\n${' '.repeat(25)} val d = ${'"'.repeat(8)} + """`);
});

test('a comparison is made strict or loose, and a number beside it moves by one', () => {
  assert.deepEqual(notes(moves('def ok = x >= 0 && y <= 256')), ['>= -> >', '0 -> -1', '0 -> 1', '<= -> <', '256 -> 255', '256 -> 257']);
  assert.deepEqual(notes(moves('def ok = 1L < x || x > y')), ['1L -> 0L', '1L -> 2L', '< -> <=', '> -> >=']);
  assert.deepEqual(notes(moves('// x >= 0\ncase x => y')), []);
});

test('a comparison of instants becomes one that includes its bound', () => {
  const [after] = moves('def late = deadline.isAfter(other.expiresAt) && ok');
  assert.equal(after.note, 'isAfter -> >=');
  assert.equal(after.mutated, 'def late = deadline.compareTo(other.expiresAt).>=(0) && ok');
  assert.equal(moves('def early = now.isBefore(limit)')[0].mutated, 'def early = now.compareTo(limit).<=(0)');
});

test('a named bound, a duration and the last value of a counter move', () => {
  assert.deepEqual(notes(moves('  val MaxLength: Int = 128\n')), ['128 -> 127', '128 -> 129']);
  assert.deepEqual(notes(moves('val lifetime = Duration.ofMinutes(5)')), ['5 -> 4', '5 -> 6']);
  assert.deepEqual(notes(moves('if (value == Long.MaxValue) refused')), ['Long.MaxValue -> (Long.MaxValue - 1L)']);
});

test('the numbers of the arithmetic move, and a parameter default and a serial version do not', () => {
  assert.deepEqual(notes(moves('val MaxLength: Int = 3 + 1 + Other.MaxLength')), ['3 -> 2', '3 -> 4', '1 -> 0', '1 -> 2']);
  assert.deepEqual(notes(moves('Right(value + 1)')), ['1 -> 0', '1 -> 2']);
  assert.deepEqual(notes(moves('def warnings(atPercent: Int = 80): Warnings')), []);
  assert.deepEqual(notes(moves('  retained: Int = 32768,\n  pending: Long = 30\n)')), []);
  assert.deepEqual(notes(moves('val digest = Sha256Digest.ofUtf8("SHA-256")')), []);
  // The version names the format of a serialized class; the number in its body still moves.
  assert.deepEqual(notes(moves('@SerialVersionUID(1L)\nfinal class Id(value: Int) { def next = value + 2 }')), ['2 -> 1', '2 -> 3']);
  assert.deepEqual(notes(moves('@SerialVersionUID( -7L ) final class Id')), []);
});

test('the bounds of a repetition move, and an interpolation does not', () => {
  assert.deepEqual(notes(moves('value.matches("[a-z]{1,96}")')), ['{1,96} -> {0,96}', '{1,96} -> {1,95}', '{1,96} -> {1,97}', '{1,96} -> {2,96}']);
  assert.deepEqual(notes(moves('value.matches("[a-z]{43}")')), ['{43} -> {42}', '{43} -> {44}']);
  assert.deepEqual(notes(moves('s"${first}x${second}"')), []);
});

test('a character beside a comparison becomes its neighbour', () => {
  assert.deepEqual(notes(moves("c >= 'a' && c <= 'z' || c == '_'")), [">= -> >", "'a' -> '\\u0060'", "'a' -> '\\u0062'", '<= -> <', "'z' -> '\\u0079'", "'z' -> '\\u007b'"]);
});

test('each part of a chain is dropped: true for a part of and, false for a part of or', () => {
  assert.deepEqual(notes(drops('val ok = a != null && b.valid || c')), ['a != null -> true', 'a != null && b.valid -> false', 'b.valid -> true', 'c -> false']);
  assert.deepEqual(notes(drops('val ok = (a || b) && c')), ['(a || b) -> true', 'a -> false', 'b -> false', 'c -> true']);
});

test('a chain that goes over lines is read as one chain', () => {
  const text = 'val active = generation < last && generation == captured + 1 &&\n  session.contains(next) && pending.isEmpty\nval other = 1';
  assert.deepEqual(notes(drops(text)), ['generation < last -> true', 'generation == captured + 1 -> true', 'session.contains(next) -> true', 'pending.isEmpty -> true']);
});

test('a condition that stands alone becomes true and false', () => {
  assert.deepEqual(notes(drops('if (value == null) Left(Denied) else Right(value)')), ['value == null -> false', 'value == null -> true']);
  assert.deepEqual(notes(drops('case Some(value) if value != owner => Left(WrongOwner)')), ['value != owner -> false', 'value != owner -> true']);
  assert.deepEqual(notes(drops('Option.when(!scopeValid)("Invalid scope"),')), ['!scopeValid -> false', '!scopeValid -> true']);
  assert.deepEqual(notes(drops('def exhausted: Boolean = used >= limit')), ['used >= limit -> false', 'used >= limit -> true']);
});

test('each arm of a match that is a Boolean result becomes true and false, unless it is a plain answer', () => {
  const text = 'private def known(phase: Phase): Boolean = phase match {\n' +
    '  case null => false\n  case Closed(a, b) => a != null && b != null\n  case Open(owner) => owner.id != null\n' +
    '  case other => other != null\n}\nval next = 1';
  assert.deepEqual(notes(drops(text)), ['a != null -> true', 'b != null -> true',
    'owner.id != null -> false', 'owner.id != null -> true', 'other != null -> false', 'other != null -> true']);
  assert.deepEqual(notes(drops('override def equals(other: Any): Boolean = other match {\n' +
    '  case that: Digest => isEqual(value, that.value)\n  case _ => false\n}')),
    ['isEqual(value, that.value) -> false', 'isEqual(value, that.value) -> true']);
});

test('a requirement is dropped, never forced', () => {
  assert.deepEqual(notes(drops('require(errors.isEmpty, errors.mkString("; "))')), ['errors.isEmpty -> true']);
  assert.deepEqual(notes(drops('require(subject.nonEmpty && subject.length <= 256)')), ['subject.nonEmpty -> true', 'subject.length <= 256 -> true']);
});

test('the test of exists, forall and filter answers the same for everything', () => {
  assert.deepEqual(notes(drops('limits.forall(_ > 0)')), ['_ > 0 -> _ => false', '_ > 0 -> _ => true']);
  assert.deepEqual(notes(drops('value.forall(allowed)')), ['allowed -> _ => false', 'allowed -> _ => true']);
  assert.deepEqual(notes(drops("!value.exists(c => c == '\\\\' || c <= ' ')")), ["c == '\\\\' -> false", "c <= ' ' -> false"]);
  assert.deepEqual(notes(drops('host.exists(value => before(now, value.expiresAt))')), ['before(now, value.expiresAt) -> false', 'before(now, value.expiresAt) -> true']);
});

test('a default value, a comment and a literal hold no condition', () => {
  assert.deepEqual(notes(drops('  secureCookies: Boolean = true,\n')), []);
  assert.deepEqual(notes(drops('// a && b\nval text = "c || d"')), []);
});

test('a change is known by its line of source and its place among equal changes', () => {
  const text = 'require(a.length <= 256)\nrequire(a.length <= 256)\n';
  const all = named(moves(text, `${sources}/auth/Records.scala`));
  assert.deepEqual(all.map(one => one.name.split('\n')), [
    ['auth/Records.scala', 'require(a.length <= 256)', '<= -> <', '1'],
    ['auth/Records.scala', 'require(a.length <= 256)', '256 -> 255', '1'],
    ['auth/Records.scala', 'require(a.length <= 256)', '256 -> 257', '1'],
    ['auth/Records.scala', 'require(a.length <= 256)', '<= -> <', '2'],
    ['auth/Records.scala', 'require(a.length <= 256)', '256 -> 255', '2'],
    ['auth/Records.scala', 'require(a.length <= 256)', '256 -> 257', '2'],
  ]);
  const record = {probe: 'boundary-sweep', file: 'auth/Records.scala', source: 'require(a.length <= 256)', change: '<= -> <', occurrence: 2};
  assert.equal(nameOf(record), all[3].name);
  assert.equal(nameOf({...record, occurrence: undefined}), all[0].name);
});

test('every record of unreachable.json names a change of the sources as they are', () => {
  const records = JSON.parse(readFileSync(new URL('./core-formal-probes/unreachable.json', import.meta.url), 'utf8'));
  const both = (path, text) => [...modelDrops(text, path), ...modelMoves(text, path)];
  const generate = {
    'boundary-sweep': () => named(scalaFiles().flatMap(path => moves(readFileSync(path, 'utf8'), path))),
    'condition-sweep': () => named(scalaFiles().flatMap(path => drops(readFileSync(path, 'utf8'), path))),
    'model-sweep': () => named(modelFiles().flatMap(path => both(path, readFileSync(path, 'utf8'))), library),
  };
  for (const [probe, changes] of Object.entries(generate)) {
    const names = new Set(changes().map(one => one.name));
    for (const record of records.filter(one => one.probe === probe)) {
      assert.ok(names.has(nameOf(record)), `${probe}: ${record.file}: ${record.change}`);
      assert.ok(record.why.length > 20, `${record.file}: ${record.change} needs its reason`);
      // A change of a model can pass or fail to build. Its record says which, so the other one is seen.
      assert.equal(recordedOutcomes.includes(record.outcome), probe === 'model-sweep',
        `${record.file}: ${record.change}: only a record of a model change names its outcome, and it must`);
    }
  }
  assert.ok(records.every(record => record.probe in generate));
});

// A model may sit in the directory of another model. The model map of the README names it, so the sweep reads it.
test('the model sweep reads the files directly in the library and every file that the model map links', () => {
  const files = modelFiles().map(path => relative(library, path));
  assert.ok(files.includes('Prelude.lean'));
  assert.ok(files.includes('BrowserPolicy/Configuration.lean'));
  assert.ok(!files.some(file => file.startsWith('Tables/') || file.endsWith('Invariants.lean')));
  const readme = [
    '# Formal', '', '| [Above](SpoonbillCore/Above.lean) | not | the map |', '', '## Models', '',
    '| Model | Scala source | Decision table |', '| --- | --- | --- |',
    '| [One](SpoonbillCore/One.lean) | `One` | `one` |', '| [Two/Part](SpoonbillCore/Two/Part.lean) | `Two` | `two` |', '',
    '| [Below](SpoonbillCore/Below.lean) | not | the map |',
  ].join('\n');
  assert.deepEqual(mappedModels(readme), ['SpoonbillCore/One.lean', 'SpoonbillCore/Two/Part.lean']);
  assert.throws(() => modelFiles(readme), /links a file that does not exist/);
  assert.throws(() => mappedModels('# Formal\n'), /no heading/);
  // A row written another way, or a table under a later heading, is refused, not passed over.
  assert.throws(() => mappedModels(readme.replace('(SpoonbillCore/One.lean)', '(./SpoonbillCore/One.lean)')), /links no Lean file/);
  assert.throws(() => mappedModels(['## Models', '', 'No table.', '', '## Invariants', '', '| Id | Invariant |', '| --- | --- |', '| A1 | x |'].join('\n')),
    /no model map/);
});

// The probe of the Lean models reads which declaration an error of the build is in.
const leanSource = [
  'theorem write_elsewhere (heap : Heap) :',     // 1
  '    heap = heap := by',                        // 2
  '  rfl',                                        // 3
  '',                                             // 4
  '/-- What a caller holds. -/',                  // 5
  'structure World where',                        // 6
  '  heap : Heap',                                // 7
  '  known : List Ref',                           // 8
  '',                                             // 9
  '@[simp] theorem before_some (time : Time) :',  // 10
  '    before time = true := rfl',                // 11
  '',                                             // 12
  'private theorem helper\'2 : True := trivial', // 13
  'def decide_it (value : Nat) : Bool :=',        // 14
  '  value = 0',                                  // 15
  'instance (value : Nat) : Decidable (value = 0) := by', // 16
  '  infer_instance',                             // 17
  '@[simp]',                                      // 18
  'protected lemma Deadlines.later : True :=',    // 19
  '  trivial',                                    // 20
].join('\n');
const leanError = line => `error: SpoonbillCore/Sample.lean:${line}:4: unsolved goals`;

test('an error of the build belongs to the declaration above it, whatever its kind', () => {
  const broken = lines => brokenTheorems(lines.map(leanError).join('\n'), () => leanSource);
  assert.deepEqual(broken([3]), ['write_elsewhere']);
  // A structure below a theorem: its error is no broken proof.
  assert.deepEqual(broken([7]), []);
  assert.deepEqual(broken([8]), []);
  // A theorem with an attribute in front, on its line or on the line above.
  assert.deepEqual(broken([11]), ['before_some']);
  assert.deepEqual(broken([20]), ['Deadlines.later']);
  assert.deepEqual(broken([13]), ["helper'2"]);
  // A definition and an instance, each below a theorem.
  assert.deepEqual(broken([15]), []);
  assert.deepEqual(broken([17]), []);
  assert.deepEqual(broken([3, 7, 11, 11, 15]), ['write_elsewhere', 'before_some']);
});

test('a Lean source is read without its comments, and by its declarations', () => {
  const text = '/- a ∧ b /- nested -/ -/\ndef one : Nat := 1 -- x ∧ y\n\n@[simp] theorem two : True := trivial\n' +
    'private def three (text : String) : Prop :=\n  text = "a ∧ b"\nnamespace Next\n';
  const code = leanStructure(text);
  assert.ok(!code.includes('∧'));
  assert.equal(code.length, text.length);
  assert.deepEqual(declarations(code).map(one => [one.kind, one.name, text.slice(one.from, one.to).trim().split('\n').length]),
    [['def', 'one', 1], ['theorem', 'two', 1], ['def', 'three', 2]]);
});

test('each part of a chain in a definition of a model is dropped, and a theorem is left as it is', () => {
  const text = 'def Valid (r : R) : Prop :=\n  0 ≤ r.n ∧ r.n ≤ 9 ∧\n    (r.a = none ∨ r.b)\n\n' +
    'theorem keeps (r : R) : r.Valid ∧ True := sorry\n';
  assert.deepEqual(notes(modelDrops(text)),
    ['0 ≤ r.n -> True', 'r.n ≤ 9 -> True', '(r.a = none ∨ r.b) -> True', 'r.a = none -> False', 'r.b -> False']);
});

test('a quantifier keeps its comma and its body, and a condition that stands alone becomes both', () => {
  assert.deepEqual(notes(modelDrops('def IsToken (text : Str) : Prop :=\n  text.length = 43 ∧ ∀ unit ∈ text, TokenChar unit\n')),
    ['text.length = 43 -> True', '∀ unit ∈ text, TokenChar unit -> True']);
  assert.deepEqual(notes(modelDrops('def used (a : A) : Bool :=\n  if (∃ c, a.c = some c ∧ c.p ≠ .x) then true else false\n')),
    ['(∃ c, a.c = some c ∧ c.p ≠ .x) -> False', '(∃ c, a.c = some c ∧ c.p ≠ .x) -> True', 'a.c = some c -> True', 'c.p ≠ .x -> True']);
  assert.deepEqual(notes(modelDrops('def make (n : Int) : Option Int :=\n  if 1 ≤ n then some n else none\n' +
    'def before (a b : Int) : Bool := decide (a < b)\ndef pick (h : Nat) : Nat :=\n  if h : 0 < h then h else 0\n')),
    ['1 ≤ n -> False', '1 ≤ n -> True', 'a < b -> False', 'a < b -> True']);
});

test('a bound of a model moves by one step: a comparison, a number beside one, and a named bound', () => {
  assert.deepEqual(notes(modelMoves('def Valid (t : Str) : Prop :=\n  0 < t.length ∧ t.length ≤ 80 ∧ t.head = 47\n')),
    ['0 -> 1', '< -> ≤', '≤ -> <', '80 -> 79', '80 -> 81', '47 -> 46', '47 -> 48']);
  assert.deepEqual(notes(modelMoves('def maxLength : Nat := 3 + 1 + 60\n')), ['3 -> 2', '3 -> 4', '1 -> 0', '1 -> 2', '60 -> 59', '60 -> 61']);
  assert.deepEqual(notes(modelMoves('theorem bound : 1 ≤ 2 := by decide\ndef text : Str := [47, 48]\n')), []);
});

test('the errors of a build are read through the colours of a terminal', () => {
  const coloured = `\u001b[31merror\u001b[0m: SpoonbillCore/Sample.lean:3:4: unsolved goals`;
  assert.deepEqual(brokenTheorems(coloured, () => leanSource), ['write_elsewhere']);
  assert.deepEqual(brokenTheorems(`\u001b[1m${leanError(11)}\u001b[0m`, () => leanSource), ['before_some']);
});

test('an error in a command, or below a comment that names a theorem, belongs to no theorem', () => {
  const source = [
    'theorem foo : True := trivial',        // 1
    'attribute [simp] nonexistent',          // 2
    '/- theorem inside_comment : True :=',   // 3
    '  trivial -/',                          // 4
    'end MissingNamespace',                  // 5
    '@[simp]',                               // 6
    'theorem bar : True := trivial',         // 7
    '#eval nonexistent',                     // 8
    'set_option maxHeartbeats 100 in',       // 9
    'def plain : Nat := nonexistent',        // 10
  ].join('\n');
  const broken = line => brokenTheorems(leanError(line), () => source);
  assert.deepEqual(broken(1), ['foo']);
  // The command below a theorem is not a part of it.
  assert.deepEqual(broken(2), []);
  // A theorem in a comment is no theorem.
  assert.deepEqual(broken(5), []);
  // Attributes on a line of their own belong to the declaration below them.
  assert.deepEqual(broken(6), ['bar']);
  assert.deepEqual(broken(7), ['bar']);
  assert.deepEqual(broken(8), []);
  assert.deepEqual(broken(9), []);
  assert.deepEqual(broken(10), []);
  // A line that the file does not have.
  assert.deepEqual(broken(99), []);
});

// Lean puts some errors at the documentation comment above a declaration's head, not inside the declaration.
test('an error at a documentation comment, or at a blank line, belongs to the declaration below it', () => {
  const source = [
    'theorem first : 1 = 1 := rfl',                                        // 1
    '',                                                                    // 2
    '/-- A theorem by rfl that does not hold. -/',                         // 3
    'theorem second : (fun (n : Nat) => n + 0) = (fun n => 0 + n) := rfl', // 4
    'theorem third : 2 = 2 := rfl',                                        // 5
    '/-- A partial definition whose type may be empty. -/',                // 6
    'partial def empty (n : Nat) : Fin n := empty n',                      // 7
    '',                                                                    // 8
    '/-- A comment above attributes on a line of their own. -/',           // 9
    '@[simp]',                                                             // 10
    'theorem fourth : 3 = 3 := rfl',                                       // 11
    '',                                                                    // 12
    'theorem fifth : 4 = 4 := rfl',                                        // 13
    '/-- A comment of two lines,',                                         // 14
    '    as the proofs of the library write most of theirs. -/',           // 15
    'theorem sixth : 5 = 5 := rfl',                                        // 16
    '/-- A comment at the end of the file. -/',                            // 17
  ].join('\n');
  const broken = (...lines) => brokenTheorems(lines.map(leanError).join('\n'), () => source);
  // The theorem by rfl is named once, and the theorem above its comment is not named.
  assert.deepEqual(broken(3, 4), ['second']);
  // The comment of a definition right below a theorem: the definition failed, no proof broke.
  assert.deepEqual(broken(6), []);
  assert.deepEqual(broken(9), ['fourth']);
  assert.deepEqual(broken(12), ['fifth']);
  // Lean reports at the first line of a comment; a line inside it reads the same.
  assert.deepEqual(broken(14), ['sixth']);
  assert.deepEqual(broken(15), ['sixth']);
  assert.deepEqual(broken(17), []);
  assert.deepEqual(broken(99), []);
  // Lean counts lines from 1, so no declaration holds a line 0.
  assert.deepEqual(broken(0), []);
});

test('a record of a model change says whether the change builds, and the other outcome fails the run', () => {
  const builds = {answered: true, passed: true};
  const fails = {answered: true, passed: false};
  const passes = {outcome: 'passes'};
  const noBuild = {outcome: 'does not build'};
  assert.equal(outcomeOf(builds, [], passes), 'passes, as recorded');
  assert.equal(outcomeOf(fails, [], noBuild), 'does not build, as recorded');
  // A change that was recorded as not building and now builds: no theorem depends on what it took away.
  assert.equal(outcomeOf(builds, [], noBuild), 'passes, though recorded as not building');
  assert.equal(outcomeOf(fails, [], passes), 'does not build, though recorded as passing');
  assert.equal(outcomeOf(fails, ['some_theorem'], passes), 'breaks a proof, though recorded');
  assert.equal(outcomeOf(fails, ['some_theorem'], noBuild), 'breaks a proof, though recorded');
  assert.equal(outcomeOf(fails, ['some_theorem'], undefined), 'breaks a proof');
  assert.equal(outcomeOf(builds, [], undefined), 'SURVIVED');
  assert.equal(outcomeOf(fails, [], undefined), 'fails without a broken proof');
  assert.equal(outcomeOf({answered: false, passed: false}, [], passes), 'no answer');
  assert.deepEqual([...soundOutcomes].sort(), ['breaks a proof', 'does not build, as recorded', 'passes, as recorded']);
});

/**
 * Runs a program of the checkout with node, through a link to the checkout: as a run does from a checkout
 * under /tmp on macOS, where /tmp is a link. A program that compared its path with process.argv[1] took
 * itself for an import there, ran nothing and passed.
 */
function throughLink(program, ...options) {
  const folder = mkdtempSync(join(tmpdir(), 'spoonbill-link-'));
  try {
    const link = join(folder, 'checkout');
    symlinkSync(fileURLToPath(new URL('..', import.meta.url)), link);
    return spawnSync(process.execPath, [join(link, program), ...options], {encoding: 'utf8'});
  } finally {
    rmSync(folder, {recursive: true, force: true});
  }
}

test('a probe started through a link runs, and refuses what it refuses when it is started directly', () => {
  for (const [program, options, refusal] of [
    ['boundary-sweep.mjs', ['99999'], /There is no move 99999/],
    ['condition-sweep.mjs', ['99999'], /There is no drop 99999/],
    ['model-sweep.mjs', ['99999'], /There is no change 99999/],
    ['table-parts.mjs', ['--tables', '/no/such/directory'], /No tables in \/no\/such\/directory\./],
    ['origin-soundness.mjs', ['--tables', '/no/such/directory'], /No policy table in \/no\/such\/directory\./],
  ]) {
    const result = throughLink(`misc/core-formal-probes/${program}`, ...options);
    assert.match(result.stderr, refusal, program);
    assert.equal(result.status, 2, program);
  }
});
