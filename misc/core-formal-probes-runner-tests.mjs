import assert from 'node:assert/strict';
import test from 'node:test';
import {spawn, spawnSync} from 'node:child_process';
import {chmodSync, cpSync, existsSync, mkdirSync, mkdtempSync, readFileSync, readdirSync, rmSync, writeFileSync} from 'node:fs';
import {tmpdir} from 'node:os';
import {delimiter, dirname, join} from 'node:path';
import {fileURLToPath} from 'node:url';
import {plain, stoppedLine} from './core-formal-probes/sbt-session.mjs';

// The runner, with a stand-in for sbt. The stand-in answers as sbt does for
// the commands of the probes: it starts the first line of an answer with its
// prompt, and its complaint about a marker goes over six lines, of which the
// last five arrive late. The unchanged source passes, unless SBT_BASELINE says
// otherwise. For the changed source it does what SBT_DOUBLE says. With
// SBT_COLOUR it colours its log lines as sbt does when CI is set. With
// SBT_CHILD it starts a process of its own that does not end when it is asked
// to, as a compiler or a test that hangs.
const standIn = `#!${process.execPath}
const {appendFileSync, existsSync, readFileSync, writeFileSync} = require('node:fs');
writeFileSync('sbt.pid', String(process.pid));
if (process.env.SBT_CHILD) {
  const child = require('node:child_process').spawn(process.execPath,
    ['-e', 'process.on("SIGTERM", () => {}); setTimeout(() => {}, 120000)'], {stdio: 'ignore'});
  appendFileSync('children.pids', child.pid + '\\n');
}
const colours = {info: '', success: '\\u001b[32m', error: '\\u001b[31m'};
const coloured = line => line.replace(/^\\[(info|success|error)\\] (.*)$/, (whole, level, rest) =>
  '\\u001b[0m[\\u001b[0m' + colours[level] + level + '\\u001b[0m] \\u001b[0m\\u001b[0m' + rest + '\\u001b[0m');
const print = text => console.log(process.env.SBT_COLOUR ? text.split('\\n').map(coloured).join('\\n') : text);
const say = text => { process.stdout.write('\\u001b[?2004h>....'); print(text); };
const pass = () => say('[info] running spoonbill.core.formal.CheckCoreModels ../tables\\nfixture: 1 rows, 0 problems\\n' +
  'The Scala code agrees with the Lean models on 1 rows.\\n[success] elapsed time: 0 s');
const failed = error => '[error] ' + error + '\\n[error] \\tat spoonbill.core.formal.CheckCoreModels.main(CheckCoreModels.scala:1)\\n' +
  '[error] (core / Test / runMain) ' + error;
let silent = false;
require('node:readline').createInterface({input: process.stdin}).on('line', line => {
  if (silent) return;
  if (line.startsWith('core/Test/runMain')) {
    if (!line.endsWith(' ../tables')) return say('[error] the tables are not named from the copy: ' + line);
    const changed = readFileSync('modules/core/src/main/scala/spoonbill/core/Fixture.scala', 'utf8').includes('val one = 2');
    const mode = changed ? process.env.SBT_DOUBLE : (process.env.SBT_BASELINE ?? 'pass');
    if (mode === 'exit' || (mode === 'exit-once' && !existsSync('exited'))) {
      writeFileSync('exited', '');
      process.exit(42);
    } else if (mode === 'hang') {
      say('[info] compiling 1 Scala source to target/classes ...');
      silent = true;
    }
    else if (mode === 'mismatch' || mode === 'exit-once') say('fixture: 1 rows, 1 problems\\n[error] 1 differences');
    else if (mode === 'stopped') say('${stoppedLine}: java.lang.IllegalArgumentException: requirement failed\\n' +
      failed('java.lang.ExceptionInInitializerError'));
    else if (mode === 'initializer') say(failed('java.lang.ExceptionInInitializerError'));
    else if (mode === 'out-of-memory') say(failed('java.lang.OutOfMemoryError: Java heap space'));
    else if (mode === 'no-evidence') say('[error] (core / Test / runMain) failed');
    else if (mode === 'compile') say('[error] (core / Compile / compileIncremental) Compilation failed');
    else pass();
  } else if (line === 'core/testFull') {
    if (process.env.SBT_TESTS === 'silent') silent = true;
    else say('[info] Tests: succeeded 1, failed 0, canceled 0\\n[info] All tests passed.');
  } else if (line === 'exit') process.exit(0);
  else {
    say('[error] Not a valid command: ' + line);
    setTimeout(() => print('[error] ' + line + " isn't a query\\n[error] Not a valid project ID: " + line +
      '\\n[error] Not a valid key: ' + line + '\\n[error] ' + line + '\\n[error]                ^'), 20);
  }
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
  for (const file of ['probe-kit.mjs', 'sbt-session.mjs', 'scala-source.mjs', 'table-parts.mjs', 'table-survey.mjs', 'check-the-checks.sh',
    'origin-soundness.mjs']) {
    cpSync(join(probes, file), join(kit, file));
  }
  // The probe of the tables, with one table that it can judge and no records.
  writeFileSync(join(kit, 'unread-parts.json'), '[]');
  // The check of what a browser sends, with no excused label.
  writeFileSync(join(kit, 'origin-exceptions.json'), '[]');
  writeFileSync(join(home, 'target/core-formal/tables/sample.tsv'), 'check\tu1\tok\ncheck\tu2\trefused\n');
  // A folder of another tool, which can hold whole checkouts: no probe copies it.
  mkdirSync(join(home, '.claude/worktrees/other'), {recursive: true});
  writeFileSync(join(home, '.claude/worktrees/other/build.sbt'), '');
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
  // The verification script, which clears target/core-formal. Lean is not needed: the stand-in for lake
  // fails, so the script stops in its first step. With LAKE_WAIT it first says that it runs and waits for
  // that file, which holds the script in its first step. A stand-in for lean passes the look for it.
  mkdirSync(join(home, 'scripts'));
  mkdirSync(join(home, 'modules/core/formal'), {recursive: true});
  cpSync(fileURLToPath(new URL('../scripts/verify-core-formal.sh', import.meta.url)), join(home, 'scripts/verify-core-formal.sh'));
  writeFileSync(join(home, 'bin/lake'),
    '#!/bin/sh\nif [ -n "$LAKE_WAIT" ]; then touch "$LAKE_WAIT.started"; while [ ! -e "$LAKE_WAIT" ]; do sleep 0.05; done; fi\nexit 1\n');
  writeFileSync(join(home, 'bin/lean'), '#!/bin/sh\nexit 1\n');
  for (const tool of ['lake', 'lean']) chmodSync(join(home, 'bin', tool), 0o755);
  const command = [join(kit, 'one-change.mjs')];
  // The stand-in answers at once, but a busy machine can take seconds to start it. So an answer has a
  // minute, and only the case that waits for silence sets a short limit of its own.
  const environment = mode => ({
    ...process.env, PATH: `${join(home, 'bin')}${delimiter}${process.env.PATH}`, SBT_DOUBLE: mode, PROBE_ANSWER_SECONDS: '60',
    ...settings,
  });
  /** Whether a process still runs. */
  const runs = pid => {
    try { process.kill(pid, 0); return true; } catch { return false; }
  };
  return {
    copy: join(home, 'target/core-formal/copy-for-fixture'),
    lock: join(home, 'target/core-formal-locks/copy-for-fixture.lock'),
    locks: join(home, 'target/core-formal-locks'),
    kit,
    target: join(home, 'target/core-formal'),
    /** Runs the verification script of the fixture, which stops in its first step. */
    gate: () => spawnSync('bash', [join(home, 'scripts/verify-core-formal.sh')], {env: environment('pass'), encoding: 'utf8'}),
    /**
     * Starts the verification script and waits until it is in its first step, for up to a minute.
     * It stays there until `release` is called; `ended` gives its exit status.
     */
    startGate: async () => {
      const wait = join(home, 'lake-release');
      const gate = spawn('bash', [join(home, 'scripts/verify-core-formal.sh')], {env: {...environment('pass'), LAKE_WAIT: wait}, stdio: 'ignore'});
      const ended = new Promise(resolve => gate.on('exit', (status, signal) => resolve(status ?? signal)));
      for (let waited = 0; waited < 2400 && !existsSync(`${wait}.started`); waited++) await new Promise(resolve => setTimeout(resolve, 25));
      assert.ok(existsSync(`${wait}.started`), 'the script is in its first step');
      return {pid: gate.pid, ended, release: () => writeFileSync(wait, '')};
    },
    /** Runs a program of the probes' folder with node, or with bash for a shell script. */
    probe: (file, ...options) => spawnSync(file.endsWith('.sh') ? 'bash' : process.execPath, [join(kit, file), ...options],
      {env: environment('mismatch'), encoding: 'utf8'}),
    /** Waits until every process that a stand-in started has ended, for up to half a minute. */
    childrenEnded: async () => {
      const file = join(home, 'target/core-formal/copy-for-fixture/children.pids');
      const children = readFileSync(file, 'utf8').trim().split('\n').map(Number);
      for (let waited = 0; waited < 1200 && children.some(runs); waited++) await new Promise(resolve => setTimeout(resolve, 25));
      return children.length > 0 && !children.some(runs);
    },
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
    assert.match(result.stdout, /in target\/core-formal\/copy-for-fixture/);
    assert.equal(result.status, 0);
    assert.ok(made.untouched());
    assert.ok(!existsSync(made.copy), 'a sound run removes its copy');
  }));

test('a run that fails keeps its copy, without the folders that sbt does not need', () =>
  withFixture([], made => {
    assert.equal(made.run('pass').status, 1);
    assert.ok(existsSync(join(made.copy, 'modules/core/src/main/scala/spoonbill/core/Fixture.scala')));
    assert.ok(existsSync(join(made.copy, 'misc/core-formal-probes/probe-kit.mjs')));
    assert.ok(!existsSync(join(made.copy, '.claude')));
    assert.ok(!existsSync(join(made.copy, 'target')));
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

test('an sbt that stays silent is no catch, and each one is gone, with what it started, before the next starts', () =>
  withFixture([], async made => {
    const result = made.run('hang');
    assert.match(result.stdout, /: no answer \[no answer within 5 s\]/);
    // What sbt printed last shows where it stalled, without the lines about the runner's own markers.
    assert.match(result.stdout, /val one = 1 \}\n\[info\] compiling 1 Scala source to target\/classes \.\.\.\n/);
    assert.doesNotMatch(result.stdout, /endOfRun/);
    assert.equal(result.status, 1);
    // The first session, the one that was asked again, and the one for the last check of the unchanged source.
    assert.equal(readFileSync(join(made.copy, 'children.pids'), 'utf8').trim().split('\n').length, 3);
    assert.ok(await made.childrenEnded(), 'a process that a lost sbt started still runs');
  }, {PROBE_ANSWER_SECONDS: '5', SBT_CHILD: '1'}));

test('unit tests that give no answer do not hold up what follows', () =>
  withFixture([], made => {
    const result = made.run('pass');
    assert.match(result.stdout, /: SURVIVED \[the unit tests gave no answer\]/);
    // The last check of the unchanged source has a session of its own. It does not wait for the lost one.
    assert.doesNotMatch(result.stdout, /do not pass after the run/);
    assert.equal(result.status, 1);
  }, {PROBE_ANSWER_SECONDS: '5', SBT_TESTS: 'silent'}));

test('a session that is lost once is asked again, and its answer counts', () =>
  withFixture([], made => {
    const result = made.run('exit-once');
    assert.match(result.stdout, /: caught \[fixture\]/);
    assert.equal(result.status, 0);
  }));

test('a stop that the check reports itself is a catch', () =>
  withFixture([], made => {
    const result = made.run('stopped');
    assert.match(result.stdout, /: caught, stopped \[java\.lang\.IllegalArgumentException: requirement failed\]/);
    assert.equal(result.status, 0);
  }));

test('an error that sbt reports alone is no catch: it may be the machine\'s', async () => {
  for (const [mode, shown] of [
    ['out-of-memory', /java\.lang\.OutOfMemoryError: Java heap space/],
    ['initializer', /java\.lang\.ExceptionInInitializerError/],
    ['no-evidence', /\(core \/ Test \/ runMain\) failed/],
  ]) {
    await withFixture([], made => {
      const result = made.run(mode);
      assert.match(result.stdout, /: no evidence \[\]/);
      assert.doesNotMatch(result.stdout, /: caught/);
      // The end of what sbt printed is shown, since the outcome says nothing about the change.
      assert.match(result.stdout, shown);
      assert.equal(result.status, 1);
    });
  }
  await withFixture([], made => {
    const result = made.run('compile');
    assert.match(result.stdout, /: does not compile/);
    assert.match(result.stdout, /Compilation failed/);
    assert.equal(result.status, 1);
  });
});

test('the line that the runner reads as a stop is the one that the check prints', () => {
  const check = readFileSync(new URL('../modules/core/src/test/scala/spoonbill/core/formal/CheckCoreModels.scala', import.meta.url), 'utf8');
  assert.ok(check.includes(`val Stopped = "${stoppedLine}"`));
  assert.ok(check.includes('println(s"$Stopped: '));
});

test('the prompt and the colours of sbt are taken out of what the runner reads', () => {
  assert.equal(plain('\u001b[?2004h>....[info] running x\n\u001b[0m[\u001b[0m\u001b[32msuccess\u001b[0m] \u001b[0mdone\u001b[0m'),
    '[info] running x\n[success] done');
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
    const result = made.run('stopped');
    assert.match(result.stdout, /: caught, stopped \[java\.lang\.IllegalArgumentException: requirement failed\]/);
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

test('unchanged sources that give no answer are refused with the end of what sbt printed', () =>
  withFixture([], made => {
    const result = made.run('pass');
    assert.match(result.stderr, /must pass before any change is made: no answer within 5 s\.\n\[info\] compiling 1 Scala source/);
    assert.equal(result.status, 2);
  }, {PROBE_ANSWER_SECONDS: '5', SBT_BASELINE: 'hang'}));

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

test('a wait that is no number of seconds is refused before sbt starts', async () => {
  for (const given of ['soon', '', '0', '-5', '1e9', '5 minutes']) {
    await withFixture([], made => {
      const result = made.run('mismatch');
      assert.match(result.stderr, /PROBE_ANSWER_SECONDS must be a number of seconds/);
      assert.equal(result.status, 2);
      assert.ok(!existsSync(made.copy));
    }, {PROBE_ANSWER_SECONDS: given});
  }
  await withFixture([], made => assert.equal(made.run('mismatch').status, 0), {PROBE_ANSWER_SECONDS: '7.5'});
});

test('an interrupt ends sbt, with what it started, and leaves the checkout as it was', () =>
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
    let running = true;
    for (let waited = 0; waited < 1200 && running; waited++) {
      try { process.kill(sbt, 0); } catch { running = false; }
      if (running) await new Promise(resolve => setTimeout(resolve, 25));
    }
    assert.ok(!running, 'the stand-in for sbt still runs');
    assert.ok(await made.childrenEnded(), 'a process that sbt started still runs');
  }, {SBT_CHILD: '1'}));

/** Waits until the probe has made its change in the copy, for up to a minute: the bound only ends a test that is broken. */
async function changeInPlace(made) {
  const changed = join(made.copy, 'modules/core/src/main/scala/spoonbill/core/Fixture.scala');
  for (let waited = 0; waited < 2400 && !(existsSync(changed) && readFileSync(changed, 'utf8').includes('val one = 2')); waited++) {
    await new Promise(resolve => setTimeout(resolve, 25));
  }
  assert.ok(readFileSync(changed, 'utf8').includes('val one = 2'), 'the change is in place, in the copy');
}

test('the verification script refuses to clear target/core-formal while a probe runs, and deletes nothing', () =>
  withFixture([], async made => {
    writeFileSync(join(made.target, 'tables/kept'), '');
    const probe = made.start('hang');
    const ended = new Promise(resolve => probe.on('exit', (status, signal) => resolve(status ?? signal)));
    await changeInPlace(made);
    assert.equal(readFileSync(made.lock, 'utf8').trim(), String(probe.pid), 'the copy is marked with the probe\'s process');

    const refused = made.gate();
    assert.equal(refused.status, 1);
    assert.match(refused.stderr,
      new RegExp(`A probe uses target/core-formal/copy-for-fixture: process ${probe.pid} holds target/core-formal-locks/copy-for-fixture\\.lock\\.`));
    assert.match(refused.stderr, /Nothing was deleted\./);
    assert.doesNotMatch(refused.stdout, /== 1\/4/);
    assert.ok(existsSync(join(made.copy, 'modules/core/src/main/scala/spoonbill/core/Fixture.scala')), 'the copy is kept');
    assert.ok(existsSync(join(made.target, 'tables/kept')), 'the tables are kept');
    assert.ok(existsSync(made.lock), 'and so is the mark');
    // The marks are kept outside the directory that the script clears, so clearing it never meets one.
    assert.deepEqual(readdirSync(made.target).filter(name => name.endsWith('.lock')), []);

    probe.kill('SIGINT');
    assert.equal(await ended, 130);
    assert.ok(!existsSync(made.lock), 'an interrupt removes the mark');
    // With the probe gone, the script clears the directory and goes on to its first step.
    const cleared = made.gate();
    assert.match(cleared.stdout, /== 1\/4/);
    assert.doesNotMatch(cleared.stdout, /stale/);
    assert.ok(!existsSync(made.copy));
    assert.ok(!existsSync(join(made.target, 'tables/kept')));
  }));

test('a run removes the mark of its copy at its end, whatever its outcome', async () => {
  await withFixture([], made => {
    assert.equal(made.run('mismatch').status, 0);
    assert.ok(!existsSync(made.lock), 'a sound run');
  });
  await withFixture([], made => {
    assert.equal(made.run('pass').status, 1);
    assert.ok(existsSync(made.copy) && !existsSync(made.lock), 'a run that fails keeps its copy, not its mark');
  });
  await withFixture([], made => {
    assert.equal(made.run('mismatch').status, 2);
    assert.ok(!existsSync(made.lock), 'a run that is refused after its copy is made');
  }, {SBT_BASELINE: 'mismatch'});
});

test('a mark goes when its process crashes, and a mark that another process has taken stays', () =>
  withFixture([], made => {
    const kit = join(made.kit, 'probe-kit.mjs');
    const hold = (after, name = 'copy-for-fixture') => spawnSync(process.execPath, ['--input-type=module', '-e', `
      import {existsSync, readFileSync, writeFileSync} from 'node:fs';
      import {join} from 'node:path';
      import {holdDirectory} from ${JSON.stringify(kit)};
      const directory = holdDirectory(${JSON.stringify(name)});
      const lock = join(directory, '../../core-formal-locks', ${JSON.stringify(`${name}.lock`)});
      console.log(readFileSync(lock, 'utf8').trim() === String(process.pid) ? 'held' : 'not held');
      ${after}
    `], {encoding: 'utf8'});

    const crashed = hold("throw new Error('a crash');");
    assert.equal(crashed.stdout.trim(), 'held');
    assert.match(crashed.stderr, /a crash/);
    assert.notEqual(crashed.status, 0);
    assert.ok(!existsSync(made.lock), 'a crash removes the mark');

    const refused = hold('process.exit(2);');
    assert.equal(refused.stdout.trim(), 'held');
    assert.ok(!existsSync(made.lock), 'an exit removes the mark');

    // The folder of the marks is made if it is missing.
    rmSync(made.locks, {recursive: true, force: true});
    assert.equal(hold('', 'copy-for-other').stdout.trim(), 'held');
    assert.ok(!existsSync(join(made.locks, 'copy-for-other.lock')));
    // The script reads the name of a mark as a directory of target/core-formal: a name has no folders.
    for (const name of ['nested/copy', '../other', '']) {
      const refused = hold('', name);
      assert.match(refused.stderr, /A mark names a directory of target\/core-formal/);
      assert.notEqual(refused.status, 0);
    }

    const taken = hold('writeFileSync(lock, "1\\n");');
    assert.equal(taken.stdout.trim(), 'held');
    assert.equal(readFileSync(made.lock, 'utf8'), '1\n', 'the mark of another process stays');
  }));

test('a stale mark is reported and cleared, and the verification script goes on', async () => {
  // The id of a process that has ended, a process id of 0 and a mark without one: none of them runs.
  const ended = spawnSync(process.execPath, ['-e', '']).pid;
  for (const held of [`${ended}\n`, '0\n', 'not a number\n', '']) {
    await withFixture([], made => {
      mkdirSync(made.copy, {recursive: true});
      mkdirSync(made.locks, {recursive: true});
      writeFileSync(made.lock, held);
      const result = made.gate();
      assert.match(result.stdout,
        /A stale mark: target\/core-formal-locks\/copy-for-fixture\.lock names no running process \(.+\)\. It is removed\./);
      assert.match(result.stdout, /== 1\/4/);
      assert.ok(!existsSync(made.lock) && !existsSync(made.copy));
      assert.ok(existsSync(made.locks), 'the folder of the marks stays');
    });
  }
});

test('no probe starts while the verification script runs, nor a second run of the script', () =>
  withFixture([], async made => {
    const gate = await made.startGate();
    // A failed assertion must not leave the script waiting in its first step: the test run would never end.
    try {
      const mark = join(made.target, '../core-formal.lock');
      assert.equal(readFileSync(mark, 'utf8').trim(), String(gate.pid), 'the script marks target/core-formal');
      const refusal = new RegExp(`scripts/verify-core-formal\\.sh runs, as process ${gate.pid}, and clears target/core-formal\\.`);

      const probe = made.run('mismatch');
      assert.equal(probe.status, 2);
      assert.match(probe.stderr, refusal);
      assert.ok(!existsSync(made.copy) && !existsSync(made.lock), 'the probe made no copy and left no mark');

      writeFileSync(join(made.target, 'tables/sample.tsv'), 'check\tu1\tok\ncheck\tu2\trefused\n');
      const tables = made.probe('table-parts.mjs');
      assert.equal(tables.status, 2);
      assert.match(tables.stderr, refusal);
      assert.ok(!existsSync(join(made.locks, 'tables.lock')));

      writeFileSync(join(made.target, 'tables/browser-policy.tsv'), "origin\t'https://app.example\tok:Https~'app.example~null\n");
      const origins = made.probe('origin-soundness.mjs');
      assert.equal(origins.status, 2);
      assert.match(origins.stderr, refusal);
      assert.ok(!existsSync(join(made.locks, 'tables.lock')));
      // The probe of the tables below judges every table it finds: this one has a row of one value.
      rmSync(join(made.target, 'tables/browser-policy.tsv'));

      const checks = made.probe('check-the-checks.sh');
      assert.equal(checks.status, 2);
      assert.match(checks.stderr, refusal);
      assert.ok(!existsSync(join(made.target, 'probes')) && !existsSync(join(made.locks, 'probes.lock')));

      const second = made.gate();
      assert.equal(second.status, 1);
      assert.match(second.stderr, new RegExp(`This script runs already, as process ${gate.pid}, which holds target/core-formal\\.lock\\.`));
      assert.equal(readFileSync(mark, 'utf8').trim(), String(gate.pid), 'the first run keeps its mark');
      assert.ok(existsSync(join(made.target, 'tables/sample.tsv')), 'the second run deleted nothing');

      gate.release();
      assert.equal(await gate.ended, 1, 'the stand-in for lake fails');
      assert.ok(!existsSync(mark), 'the script removes its mark when it ends');
      assert.equal(made.run('mismatch').status, 0, 'with the script gone, a probe runs');
      writeFileSync(join(made.target, 'tables/sample.tsv'), 'check\tu1\tok\ncheck\tu2\trefused\n');
      const read = made.probe('table-parts.mjs');
      assert.equal(read.status, 0, read.stderr);
      assert.ok(!existsSync(join(made.locks, 'tables.lock')), 'the probe of the tables removes its mark');
      writeFileSync(join(made.target, 'tables/browser-policy.tsv'), "origin\t'https://app.example\tok:Https~'app.example~null\n");
      const sent = made.probe('origin-soundness.mjs');
      assert.equal(sent.status, 0, sent.stdout + sent.stderr);
      assert.match(sent.stdout, /1 origins that the model accepts; 1 are sent as written/);
      assert.ok(!existsSync(join(made.locks, 'tables.lock')), 'the check of what a browser sends removes its mark');
    } finally {
      gate.release();
      await gate.ended;
    }
  }));

test('a mark of the verification script whose process has ended holds up nothing', () =>
  withFixture([], made => {
    const mark = join(made.target, '../core-formal.lock');
    const ended = spawnSync(process.execPath, ['-e', '']).pid;
    writeFileSync(mark, `${ended}\n`);
    assert.equal(made.run('mismatch').status, 0);
    assert.equal(made.probe('table-parts.mjs').status, 0);
    const gate = made.gate();
    assert.match(gate.stdout, /== 1\/4/);
    assert.ok(!existsSync(mark), 'the script takes the mark over, and removes it when it ends');
  }));

test('the probe of the tables marks no directory that it is given', () =>
  withFixture([], made => {
    writeFileSync(join(made.target, '../core-formal.lock'), `${process.pid}\n`);
    const elsewhere = join(made.target, 'tables');
    const result = made.probe('table-parts.mjs', '--tables', elsewhere);
    assert.equal(result.status, 0, result.stderr);
    assert.ok(!existsSync(join(made.locks, 'tables.lock')));
  }));

test('a mark that goes while the verification script reads it is passed over', () =>
  withFixture([], made => {
    // A stand-in for head that removes the mark right after it read it: the probe of the mark ends then.
    writeFileSync(join(made.target, '../../bin/head'), `#!${process.execPath}
const fs = require('node:fs');
const file = process.argv[process.argv.length - 1];
let text;
try { text = fs.readFileSync(file, 'utf8'); } catch { console.error('head: ' + file + ': No such file or directory'); process.exit(1); }
process.stdout.write(text.split('\\n')[0] + '\\n');
if (file.endsWith('copy-for-fixture.lock')) fs.unlinkSync(file);
`);
    chmodSync(join(made.target, '../../bin/head'), 0o755);
    mkdirSync(made.locks, {recursive: true});
    writeFileSync(made.lock, `${spawnSync(process.execPath, ['-e', '']).pid}\n`);
    const result = made.gate();
    assert.match(result.stdout, /== 1\/4/, result.stderr);
    assert.doesNotMatch(`${result.stdout}${result.stderr}`, /copy-for-fixture/);
  }));

test('a refused check-the-checks.sh leaves an existing copy alone, and a mark that another run has taken', () =>
  withFixture([], made => {
    const probes = join(made.target, 'probes');
    const mark = join(made.locks, 'probes.lock');
    mkdirSync(probes);
    writeFileSync(join(probes, 'kept'), '');
    writeFileSync(join(made.target, '../core-formal.lock'), `${process.pid}\n`);
    const refused = made.probe('check-the-checks.sh');
    assert.equal(refused.status, 2);
    assert.match(refused.stderr, /scripts\/verify-core-formal\.sh runs/);
    assert.ok(existsSync(join(probes, 'kept')), 'the copy is kept');
    assert.ok(!existsSync(mark), 'the refused run removes its own mark');

    // A run whose mark another run takes before it ends: here a planted line in a copy of the program.
    rmSync(join(made.target, '../core-formal.lock'));
    const script = readFileSync(join(made.kit, 'check-the-checks.sh'), 'utf8');
    const planted = script.replace('rm -rf "$probes"\n\n# Puts', 'echo 1 >"$lock"; exit 3\n\n# Puts');
    assert.notEqual(planted, script, 'the line to plant in is there');
    writeFileSync(join(made.kit, 'taken.sh'), planted);
    const taken = made.probe('taken.sh');
    assert.equal(taken.status, 3, taken.stderr);
    assert.equal(readFileSync(mark, 'utf8'), '1\n', 'the mark of the other run stays');
    assert.ok(existsSync(join(probes, 'kept')), 'and so does the copy, which is that run\'s now');
  }));

test('a probe of the Scala sources says that the verification script runs, also when it finds no tables', () =>
  withFixture([], made => {
    rmSync(join(made.target, 'tables'), {recursive: true});
    writeFileSync(join(made.target, '../core-formal.lock'), `${process.pid}\n`);
    const result = made.run('mismatch');
    assert.equal(result.status, 2);
    assert.match(result.stderr, /scripts\/verify-core-formal\.sh runs, as process/);
    assert.doesNotMatch(result.stderr, /No tables/);
  }));
