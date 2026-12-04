// How the probes run: a copy of the repository to make changes in, one sbt
// session that runs the model check many times, and the loop that makes one
// change at a time and says whether the check saw it.
import {cpSync, existsSync, mkdirSync, readdirSync, readFileSync, rmSync, writeFileSync} from 'node:fs';
import {spawn} from 'node:child_process';
import {dirname, join, relative} from 'node:path';
import {fileURLToPath} from 'node:url';
import {named, nameOf, root, sources} from './scala-source.mjs';

const here = dirname(fileURLToPath(import.meta.url));
const tables = join(root, 'target/core-formal/tables');

/** What sbt does not need of the repository: version control, build output and the folders of editors. */
const leftOut = new Set(['.git', 'target', '.lake', 'node_modules', '.bloop', '.metals', '.bsp', '.idea', '.vscode']);

/**
 * A copy of the repository for one run of a probe, under target/core-formal.
 * Every change is made there. So the checkout keeps its sources whatever
 * happens to the run: an interrupt, a crash, a power cut. A change to an
 * authorization check must never stay behind in a working tree.
 */
function workingCopy(name) {
  const copy = join(root, 'target/core-formal', name);
  rmSync(copy, {recursive: true, force: true});
  mkdirSync(copy, {recursive: true});
  const wanted = source => !leftOut.has(source.split(/[\\/]/).pop());
  // Entry by entry: the copy is inside the repository, and a directory cannot be copied into itself.
  for (const entry of readdirSync(root)) {
    if (wanted(entry)) cpSync(join(root, entry), join(copy, entry), {recursive: true, filter: wanted});
  }
  return copy;
}

/**
 * sbt colours its log lines when the environment variable CI is set, as it is
 * on GitHub. `[success]` then arrives as `[`, a colour code, `success`, a colour
 * code and `]`, and no pattern for the plain text finds it. So the codes are
 * taken out of everything that the probes read.
 */
const plain = text => text.replace(/\u001b\[[0-9;?]*[ -/]*[@-~]/g, '');

/** The last lines of what sbt printed: what a reader needs when a check fails without a reason. */
const lastLines = text => text.trimEnd().split('\n').slice(-20).join('\n');

/** Why a check did not pass, in a line. */
const reason = result => !result.answered ? result.silent
  : result.differing.length > 0 ? `tables differ: ${result.differing.join(', ')}`
  : !result.compiles ? 'the sources do not compile'
  : result.stopped ?? 'sbt gave no reason';

/**
 * One sbt session for many runs of the model check. A new sbt for every run
 * loads the whole build again, which takes most of a machine for twenty
 * seconds. A session compiles only what changed.
 *
 * sbt reads its commands from a pipe. After each run it is given a command
 * that does not exist, and its complaint about that name marks the end of the
 * run's output.
 */
function openSession(directory, answerWithinMs) {
  let sbt;
  let output = '';
  let waiting = null;
  let runs = 0;
  const start = () => {
    const environment = {...process.env, SBT_NATIVE_CLIENT: 'false'};
    delete environment.JAVA_HOME;
    output = '';
    sbt = spawn('sbt', ['--supershell=false', '-Dsbt.server.autostart=false'],
      {cwd: directory, env: environment, stdio: ['pipe', 'pipe', 'pipe']});
    const take = chunk => {
      output += chunk;
      waiting?.look();
    };
    sbt.stdout.setEncoding('utf8').on('data', take);
    sbt.stderr.setEncoding('utf8').on('data', take);
    sbt.on('exit', () => waiting?.fail(new Error('sbt ended')));
    sbt.on('error', error => waiting?.fail(error));
    sbt.stdin.on('error', () => {});
  };
  /** Ends sbt: by its own `exit`, or at once. */
  const stop = (atOnce = false) => {
    sbt.removeAllListeners('exit');
    if (atOnce) {
      sbt.kill();
    } else {
      sbt.stdin.end('exit\n');
      const old = sbt;
      setTimeout(() => old.kill(), 5000).unref();
    }
  };
  start();

  /** Gives sbt one command. Returns what it printed, without colour codes, or why no answer came. */
  async function ask(command) {
    const marker = `endOfRun${++runs}x${process.pid}`;
    const from = output.length;
    sbt.stdin.write(`${command}\n${marker}\n`);
    try {
      const printed = await new Promise((resolveRun, reject) => {
        const timer = setTimeout(() => reject(new Error(`no answer within ${answerWithinMs / 1000} s`)), answerWithinMs);
        const done = act => value => {
          clearTimeout(timer);
          waiting = null;
          act(value);
        };
        waiting = {
          look() {
            const at = output.indexOf(`Not a valid command: ${marker}`, from);
            if (at >= 0) done(resolveRun)(output.slice(from, at));
          },
          fail: done(reject),
        };
        waiting.look();
      });
      output = output.slice(from + printed.length);
      return {text: plain(printed)};
    } catch (error) {
      return {silent: error.message};
    }
  }

  /**
   * Runs the model check once and says how it ended. `answered` is false when
   * sbt ended or stayed silent: that says nothing about the sources.
   */
  async function check() {
    const {text, silent} = await ask(`core/Test/runMain spoonbill.core.formal.CheckCoreModels ${tables}`);
    if (silent) return {answered: false, silent};
    const reports = text.split('\n').filter(line => / rows, \d+ problems$/.test(line));
    const differing = reports.filter(line => !line.endsWith(' 0 problems')).map(line => line.split(':')[0]);
    const compiles = !/\[error\].*(Compilation failed|compileIncremental)/.test(text);
    const stopped = text.split('\n').find(line => /^\[error\] .*(Exception|Error)\b/.test(line));
    const passed = /The Scala code agrees with the Lean models/.test(text) && /\[success\]/.test(text);
    return {answered: true, passed, differing, compiles, stopped: stopped?.replace('[error] ', '').trim(), end: lastLines(text)};
  }

  /**
   * Runs the unit tests of the core and says whether they all pass. The output
   * starts with sbt's last complaints about the marker, so an `[error]` alone
   * says nothing: the summary of the test run does.
   */
  async function unitTests() {
    const {text, silent} = await ask('core/testFull');
    if (silent) return undefined;
    return /All tests passed/.test(text) && /Tests: succeeded \d+, failed 0,/.test(text) &&
      !/\*\*\* FAILED \*\*\*|Failed tests:|Compilation failed/.test(text);
  }

  /** A new sbt in place of one that ended or hangs. */
  const again = () => {
    stop(true);
    start();
  };

  return {check, unitTests, stop, again};
}

/** Says what is wrong with the command line and ends the program: nothing has started yet. */
function refuse(message) {
  console.error(message);
  process.exit(2);
}

/**
 * The changes that the command line chooses. A number that names no change, a
 * shard that does not exist and a choice of nothing are refused: a run of
 * nothing would pass and prove nothing.
 */
function choose(all, options, what) {
  const numbers = [];
  let shard = null;
  for (let at = 0; at < options.length; at++) {
    const option = options[at];
    if (option === '--list') continue;
    if (option === '--shard') {
      const match = /^(\d+)\/(\d+)$/.exec(options[++at] ?? '');
      if (!match || Number(match[1]) >= Number(match[2])) refuse(`--shard needs a part such as 0/3 or 2/3, not: ${options[at] ?? 'nothing'}`);
      shard = [Number(match[1]), Number(match[2])];
    } else if (/^\d+$/.test(option)) {
      if (Number(option) < 1 || Number(option) > all.length) refuse(`There is no ${what} ${option}: they are numbered 1 to ${all.length}.`);
      numbers.push(Number(option));
    } else {
      refuse(`Unknown option: ${option}. See the head of probe-kit.mjs.`);
    }
  }
  if (shard && numbers.length > 0) refuse('Give numbers or a shard, not both.');
  const chosen = numbers.length > 0 ? all.filter(one => numbers.includes(one.number))
    : shard ? all.filter(one => (one.number - 1) % shard[1] === shard[0])
    : all;
  if (chosen.length === 0) refuse(`This selects no ${what} of ${all.length}.`);
  return {chosen, copyName: shard ? `-${shard[0]}-of-${shard[1]}` : ''};
}

/**
 * Makes each change alone in a copy of the repository and runs the check
 * there. The checkout's sources are never written. The options of the command
 * line choose the changes:
 *
 *   --list        print the changes and run nothing
 *   --shard 1/3   every third change, starting with the second
 *   12 40 41      only the changes with these numbers
 *
 * What a change can come to:
 *
 *   caught              a table differs
 *   caught, stopped     the check stops before it compares a row, with an
 *                       exception that sbt reports, for example because no
 *                       digest can be built any more
 *   passes, as recorded unreachable.json says why no input can tell this
 *                       change from the code as it is
 *   SURVIVED            the tables miss it and no record explains it; the
 *                       unit tests of the core then run with the change in
 *                       place, and the output says whether they see it
 *   does not compile    which proves nothing
 *   no answer           sbt ended or stayed silent, twice: that says nothing
 *                       about the change
 *   no evidence         the check failed without a table that differs, a
 *                       compile error or an exception
 *
 * The run fails for every outcome below `passes, as recorded`, for a record
 * whose change is caught after all, and for a record that names no change.
 * Only a table that differs or an exception from the changed code is a catch.
 */
export async function run(changes, what, probe) {
  const options = process.argv.slice(2);
  const all = named(changes);
  const {chosen, copyName} = choose(all, options, what);
  const label = one => `${one.number}/${all.length} ${relative(sources, one.path)}:${one.line}: ${one.note}`;

  if (options.includes('--list')) {
    for (const one of chosen) console.log(`${label(one)}\n    ${one.source}`);
    return;
  }
  if (!existsSync(tables)) refuse(`No tables in ${tables}. Run scripts/verify-core-formal.sh in the formal shell first.`);
  const records = JSON.parse(readFileSync(join(here, 'unreachable.json'), 'utf8')).filter(record => record.probe === probe);
  const recorded = new Map(records.map(record => [nameOf(record), record]));
  const names = new Set(all.map(one => one.name));
  const lost = records.filter(record => !names.has(nameOf(record)));

  const copy = workingCopy(`copy-for-${probe}${copyName}`);
  const session = openSession(copy, Number(process.env.PROBE_ANSWER_SECONDS ?? 300) * 1000);
  // An interrupt ends sbt too. The checkout needs no repair: nothing was written to it.
  for (const [signal, status] of [['SIGINT', 130], ['SIGTERM', 143], ['SIGHUP', 129]]) {
    process.once(signal, () => {
      session.stop(true);
      process.exit(status);
    });
  }
  const baseline = await session.check();
  if (!baseline.answered || !baseline.passed) {
    session.stop(true);
    refuse(`The unchanged sources must pass before any ${what} is made: ${reason(baseline)}.\n${baseline.end ?? ''}`);
  }
  console.log(`baseline: passes; ${chosen.length} of ${all.length} ${what}s in this run, in ${relative(root, copy)}`);

  const outcomes = [];
  for (const one of chosen) {
    const record = recorded.get(one.name);
    const place = join(copy, relative(root, one.path));
    let result;
    let seenByUnitTests;
    writeFileSync(place, one.mutated);
    try {
      result = await session.check();
      if (!result.answered) {
        // No answer says nothing about the change. Ask a new session once before giving up.
        session.again();
        result = await session.check();
        if (!result.answered) session.again();
      }
      if (result.answered && result.passed && !record) seenByUnitTests = await session.unitTests();
    } finally {
      writeFileSync(place, readFileSync(one.path, 'utf8'));
    }
    const outcome = !result.answered ? 'no answer'
      : result.passed ? (record ? 'passes, as recorded' : 'SURVIVED')
      : result.differing.length > 0 ? (record ? 'caught, though recorded as unreachable' : 'caught')
      : !result.compiles ? 'does not compile'
      : result.stopped === undefined ? 'no evidence'
      : record ? 'caught, though recorded as unreachable'
      : 'caught, stopped';
    outcomes.push(outcome);
    const detail = outcome === 'no answer' ? result.silent
      : outcome === 'caught, stopped' ? result.stopped
      : outcome === 'passes, as recorded' ? record.why
      : outcome === 'SURVIVED' ? (seenByUnitTests === undefined ? 'the unit tests gave no answer'
        : seenByUnitTests ? 'the unit tests pass too' : 'the unit tests fail')
      : result.differing.join(', ');
    console.log(`${label(one)}: ${outcome} [${detail}]\n    ${one.source}`);
  }
  // The copy has the sources of the checkout again. They must still pass: else the session went wrong.
  const after = await session.check();
  session.stop();

  const count = wanted => outcomes.filter(outcome => outcome === wanted).length;
  const caught = count('caught') + count('caught, stopped');
  const stale = count('caught, though recorded as unreachable');
  const unsettled = count('no answer') + count('no evidence');
  console.log(`caught ${caught} of ${outcomes.length}; ${count('caught, stopped')} of them stopped the check; ` +
    `${count('passes, as recorded')} pass as recorded; ${count('SURVIVED')} survived; ` +
    `${count('does not compile')} do not compile; ${stale} are caught though recorded; ${unsettled} gave no answer or no evidence`);
  for (const record of lost) console.log(`A record of unreachable.json names no ${what}: ${record.file}: ${record.change}`);
  if (!after.answered || !after.passed) {
    console.log(`The unchanged sources do not pass after the run, so its outcomes cannot be trusted: ${reason(after)}.`);
  }
  const sound = count('SURVIVED') + count('does not compile') + stale + unsettled + lost.length === 0 &&
    after.answered && after.passed;
  process.exitCode = sound ? 0 : 1;
}
