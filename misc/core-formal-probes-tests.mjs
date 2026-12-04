import assert from 'node:assert/strict';
import test from 'node:test';
import {spawn, spawnSync} from 'node:child_process';
import {chmodSync, cpSync, existsSync, mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync} from 'node:fs';
import {tmpdir} from 'node:os';
import {delimiter, dirname, join} from 'node:path';
import {fileURLToPath} from 'node:url';
import {named, nameOf, scalaFiles, sources, stretches, structure} from './core-formal-probes/scala-source.mjs';
import {moves} from './core-formal-probes/boundary-sweep.mjs';
import {drops} from './core-formal-probes/condition-sweep.mjs';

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

test('the numbers of the arithmetic move, and the default value of a parameter does not', () => {
  assert.deepEqual(notes(moves('val MaxLength: Int = 3 + 1 + Other.MaxLength')), ['3 -> 2', '3 -> 4', '1 -> 0', '1 -> 2']);
  assert.deepEqual(notes(moves('Right(value + 1)')), ['1 -> 0', '1 -> 2']);
  assert.deepEqual(notes(moves('def warnings(atPercent: Int = 80): Warnings')), []);
  assert.deepEqual(notes(moves('  retained: Int = 32768,\n  pending: Long = 30\n)')), []);
  assert.deepEqual(notes(moves('val digest = Sha256Digest.ofUtf8("SHA-256")')), []);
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
  const generate = {'boundary-sweep': moves, 'condition-sweep': drops};
  for (const [probe, changesOf] of Object.entries(generate)) {
    const names = new Set(named(scalaFiles().flatMap(path => changesOf(readFileSync(path, 'utf8'), path))).map(one => one.name));
    for (const record of records.filter(one => one.probe === probe)) {
      assert.ok(names.has(nameOf(record)), `${probe}: ${record.file}: ${record.change}`);
      assert.ok(record.why.length > 20, `${record.file}: ${record.change} needs its reason`);
    }
  }
  assert.ok(records.every(record => record.probe in generate));
});

// The runner, with a stand-in for sbt. The stand-in answers as sbt does for
// the commands of the probes. The unchanged source passes, unless
// SBT_BASELINE says otherwise. For the changed source it does what SBT_DOUBLE
// says. With SBT_COLOUR it colours its log lines as sbt does when CI is set.
const standIn = `#!${process.execPath}
const {existsSync, readFileSync, writeFileSync} = require('node:fs');
writeFileSync('sbt.pid', String(process.pid));
const colours = {info: '', success: '\\u001b[32m', error: '\\u001b[31m'};
const coloured = line => line.replace(/^\\[(info|success|error)\\] (.*)$/, (whole, level, rest) =>
  '\\u001b[0m[\\u001b[0m' + colours[level] + level + '\\u001b[0m] \\u001b[0m\\u001b[0m' + rest + '\\u001b[0m');
const say = text => console.log(process.env.SBT_COLOUR ? text.split('\\n').map(coloured).join('\\n') : text);
const pass = () => say('fixture: 1 rows, 0 problems\\nThe Scala code agrees with the Lean models on 1 rows.\\n[success] elapsed time: 0 s');
let silent = false;
require('node:readline').createInterface({input: process.stdin}).on('line', line => {
  if (silent) return;
  if (line.startsWith('core/Test/runMain')) {
    const changed = readFileSync('modules/core/src/main/scala/spoonbill/core/Fixture.scala', 'utf8').includes('val one = 2');
    const mode = changed ? process.env.SBT_DOUBLE : (process.env.SBT_BASELINE ?? 'pass');
    if (mode === 'exit' || (mode === 'exit-once' && !existsSync('exited'))) {
      writeFileSync('exited', '');
      process.exit(42);
    } else if (mode === 'hang') silent = true;
    else if (mode === 'mismatch' || mode === 'exit-once') say('fixture: 1 rows, 1 problems\\n[error] 1 differences');
    else if (mode === 'throw') say('[error] java.lang.ExceptionInInitializerError');
    else if (mode === 'no-evidence') say('[error] (core / Test / runMain) failed');
    else if (mode === 'compile') say('[error] (core / Compile / compileIncremental) Compilation failed');
    else pass();
  } else if (line === 'core/testFull') say('[info] Tests: succeeded 1, failed 0, canceled 0\\n[info] All tests passed.');
  else if (line === 'exit') process.exit(0);
  else say('[error] Not a valid command: ' + line);
});
`;

/** A repository with one source and one change of it, and the stand-in as its sbt. `settings` are more variables for the stand-in. */
function fixture(records = [], settings = {}) {
  const home = mkdtempSync(join(tmpdir(), 'spoonbill-probes-'));
  const kit = join(home, 'misc/core-formal-probes');
  const source = join(home, 'modules/core/src/main/scala/spoonbill/core/Fixture.scala');
  const original = 'object Fixture { val one = 1 }\n';
  for (const directory of [kit, dirname(source), join(home, 'target/core-formal/tables'), join(home, 'bin')]) {
    mkdirSync(directory, {recursive: true});
  }
  const probes = fileURLToPath(new URL('./core-formal-probes/', import.meta.url));
  for (const file of ['probe-kit.mjs', 'scala-source.mjs']) cpSync(join(probes, file), join(kit, file));
  writeFileSync(join(kit, 'unreachable.json'), JSON.stringify(records));
  writeFileSync(source, original);
  writeFileSync(join(kit, 'one-change.mjs'), `
    import {readFileSync} from 'node:fs';
    import {run} from './probe-kit.mjs';
    import {change, scalaFiles} from './scala-source.mjs';
    const [path] = scalaFiles();
    const text = readFileSync(path, 'utf8');
    await run([change(path, text, text.indexOf('1'), text.indexOf('1') + 1, '2')], 'change', 'fixture');
  `);
  writeFileSync(join(home, 'bin/sbt'), standIn);
  chmodSync(join(home, 'bin/sbt'), 0o755);
  const command = [join(kit, 'one-change.mjs')];
  // The stand-in answers at once, but a busy machine can take seconds to start it. So an answer has a
  // minute, and only the case that waits for silence sets a short limit of its own.
  const environment = mode => ({
    ...process.env, PATH: `${join(home, 'bin')}${delimiter}${process.env.PATH}`, SBT_DOUBLE: mode, PROBE_ANSWER_SECONDS: '60',
    ...settings,
  });
  return {
    copy: join(home, 'target/core-formal/copy-for-fixture'),
    /** Runs the probe to its end. */
    run: (mode, ...options) => spawnSync(process.execPath, [...command, ...options], {env: environment(mode), encoding: 'utf8'}),
    /** Starts the probe and returns the running process. */
    start: mode => spawn(process.execPath, command, {env: environment(mode), stdio: 'ignore'}),
    /** Whether the checkout has its source as it was. */
    untouched: () => readFileSync(source, 'utf8') === original,
    remove: () => rmSync(home, {recursive: true, force: true}),
  };
}

/** Runs one case in a fixture of its own and removes it afterwards. */
function withFixture(records, use, settings) {
  const made = fixture(records, settings);
  return Promise.resolve(use(made)).finally(made.remove);
}

const record = {probe: 'fixture', file: 'Fixture.scala', source: 'object Fixture { val one = 1 }', change: '1 -> 2', why: 'A reason of more than twenty characters.'};

test('the runner works in a copy: a table that differs is a catch, and the checkout keeps its source', () =>
  withFixture([], made => {
    const result = made.run('mismatch');
    assert.match(result.stdout, /1\/1 Fixture\.scala:1: 1 -> 2: caught \[fixture\]/);
    assert.equal(result.status, 0);
    assert.ok(made.untouched());
    assert.ok(existsSync(join(made.copy, 'modules/core/src/main/scala/spoonbill/core/Fixture.scala')));
  }));

test('a change that the tables miss fails the run, unless a record explains it', async () => {
  await withFixture([], made => {
    const result = made.run('pass');
    assert.match(result.stdout, /: SURVIVED \[the unit tests pass too\]/);
    assert.equal(result.status, 1);
  });
  await withFixture([record], made => {
    const result = made.run('pass');
    assert.match(result.stdout, /: passes, as recorded \[A reason/);
    assert.equal(result.status, 0);
  });
});

test('a record whose change is caught, and a record that names no change, fail the run', async () => {
  await withFixture([record], made => {
    const result = made.run('mismatch');
    assert.match(result.stdout, /: caught, though recorded as unreachable/);
    assert.equal(result.status, 1);
  });
  await withFixture([{...record, source: 'no such line'}], made => {
    const result = made.run('mismatch');
    assert.match(result.stdout, /A record of unreachable\.json names no change: Fixture\.scala: 1 -> 2/);
    assert.equal(result.status, 1);
  });
});

test('an sbt that ends is no catch', () =>
  withFixture([], made => {
    const result = made.run('exit');
    assert.match(result.stdout, /: no answer \[sbt ended\]/);
    assert.doesNotMatch(result.stdout, /: caught/);
    assert.equal(result.status, 1);
  }));

test('an sbt that stays silent is no catch', () =>
  withFixture([], made => {
    const result = made.run('hang');
    assert.match(result.stdout, /: no answer \[no answer within 5 s\]/);
    assert.equal(result.status, 1);
  }, {PROBE_ANSWER_SECONDS: '5'}));

test('a session that is lost once is asked again, and its answer counts', () =>
  withFixture([], made => {
    const result = made.run('exit-once');
    assert.match(result.stdout, /: caught \[fixture\]/);
    assert.equal(result.status, 0);
  }));

test('an exception from the changed code is a catch, a failure without evidence is none', async () => {
  await withFixture([], made => {
    const result = made.run('throw');
    assert.match(result.stdout, /: caught, stopped \[java\.lang\.ExceptionInInitializerError\]/);
    assert.equal(result.status, 0);
  });
  await withFixture([], made => {
    const result = made.run('no-evidence');
    assert.match(result.stdout, /: no evidence/);
    assert.equal(result.status, 1);
  });
  await withFixture([], made => {
    const result = made.run('compile');
    assert.match(result.stdout, /: does not compile/);
    assert.equal(result.status, 1);
  });
});

test('the runner reads the coloured log lines that sbt prints when CI is set', async () => {
  const colour = {SBT_COLOUR: '1'};
  await withFixture([], made => {
    const result = made.run('mismatch');
    assert.match(result.stdout, /baseline: passes/);
    assert.match(result.stdout, /: caught \[fixture\]/);
    assert.equal(result.status, 0);
  }, colour);
  await withFixture([], made => {
    const result = made.run('throw');
    assert.match(result.stdout, /: caught, stopped \[java\.lang\.ExceptionInInitializerError\]/);
    assert.equal(result.status, 0);
  }, colour);
  await withFixture([], made => {
    const result = made.run('pass');
    assert.match(result.stdout, /: SURVIVED \[the unit tests pass too\]/);
    assert.equal(result.status, 1);
  }, colour);
  await withFixture([], made => {
    const result = made.run('compile');
    assert.match(result.stdout, /: does not compile/);
    assert.equal(result.status, 1);
  }, colour);
});

test('unchanged sources that do not pass are refused with the reason and the end of what sbt printed', async () => {
  await withFixture([], made => {
    const result = made.run('mismatch');
    assert.match(result.stderr, /must pass before any change is made: sbt gave no reason\.\n.*\(core \/ Test \/ runMain\) failed/s);
    assert.equal(result.status, 2);
  }, {SBT_BASELINE: 'no-evidence'});
  await withFixture([], made => {
    const result = made.run('mismatch');
    assert.match(result.stderr, /must pass before any change is made: tables differ: fixture\./);
    assert.equal(result.status, 2);
  }, {SBT_BASELINE: 'mismatch'});
});

test('a choice of nothing is refused before sbt starts', () =>
  withFixture([], made => {
    for (const [options, message] of [
      [['999'], /There is no change 999: they are numbered 1 to 1\./],
      [['0'], /There is no change 0/],
      [['--shard', '1/2'], /This selects no change of 1\./],
      [['--shard', '2/2'], /--shard needs a part/],
      [['--shard'], /--shard needs a part/],
      [['--shard', '0/1', '1'], /Give numbers or a shard, not both\./],
      [['--everything'], /Unknown option: --everything/],
    ]) {
      const result = made.run('mismatch', ...options);
      assert.match(result.stderr, message);
      assert.equal(result.status, 2);
      assert.ok(!existsSync(made.copy), 'no copy and no sbt before the choice is known');
    }
    assert.equal(made.run('mismatch', '1').status, 0);
    assert.equal(made.run('mismatch', '--shard', '0/1').status, 0);
  }));

test('an interrupt ends sbt and leaves the checkout as it was', () =>
  withFixture([], async made => {
    const probe = made.start('hang');
    const ended = new Promise(resolve => probe.on('exit', (status, signal) => resolve(status ?? signal)));
    const changed = join(made.copy, 'modules/core/src/main/scala/spoonbill/core/Fixture.scala');
    // Up to a minute: the bound only ends a test that is broken.
    for (let waited = 0; waited < 2400 && !(existsSync(changed) && readFileSync(changed, 'utf8').includes('val one = 2')); waited++) {
      await new Promise(resolve => setTimeout(resolve, 25));
    }
    assert.ok(readFileSync(changed, 'utf8').includes('val one = 2'), 'the change is in place, in the copy');
    assert.ok(made.untouched(), 'and not in the checkout');
    probe.kill('SIGINT');
    assert.equal(await ended, 130);
    assert.ok(made.untouched());
    const sbt = Number(readFileSync(join(made.copy, 'sbt.pid'), 'utf8'));
    for (let waited = 0; waited < 1200; waited++) {
      try { process.kill(sbt, 0); } catch { return; }
      await new Promise(resolve => setTimeout(resolve, 25));
    }
    assert.fail('the stand-in for sbt still runs');
  }));
