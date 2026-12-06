// How the probes run: a copy of the repository to make changes in, and the
// loop that makes one change at a time and says whether the check saw it.
// sbt-session.mjs holds the sbt that runs the check.
import {cpSync, existsSync, mkdirSync, readdirSync, readFileSync, rmSync, writeFileSync} from 'node:fs';
import {dirname, join, relative} from 'node:path';
import {fileURLToPath} from 'node:url';
import {named, nameOf, root, sources} from './scala-source.mjs';
import {openSession} from './sbt-session.mjs';

const here = dirname(fileURLToPath(import.meta.url));
const tables = join(root, 'target/core-formal/tables');

/**
 * What sbt does not need of the repository: version control, build output, and
 * the folders of editors and of other tools. One of them can hold whole
 * checkouts of the repository.
 */
const leftOut = new Set(
  ['.git', 'target', '.lake', 'node_modules', '.bloop', '.metals', '.bsp', '.idea', '.vscode', '.claude']);

/**
 * A copy of the repository for one run of a probe, under target/core-formal.
 * Every change is made there. So the checkout keeps its sources whatever
 * happens to the run: an interrupt, a crash, a power cut. A change to an
 * authorization check must never stay behind in a working tree. The caller
 * holds the copy's directory first: see `holdDirectory`.
 */
function workingCopy(copy) {
  rmSync(copy, {recursive: true, force: true});
  mkdirSync(copy, {recursive: true});
  const wanted = source => !leftOut.has(source.split(/[\\/]/).pop());
  // Entry by entry: the copy is inside the repository, and a directory cannot be copied into itself.
  for (const entry of readdirSync(root)) {
    if (wanted(entry)) cpSync(join(root, entry), join(copy, entry), {recursive: true, filter: wanted});
  }
  return copy;
}

/** What scripts/verify-core-formal.sh clears. */
const cleared = join(root, 'target/core-formal');

/** The mark of scripts/verify-core-formal.sh while it runs: a file beside target/core-formal. */
const verifying = join(root, 'target/core-formal.lock');

/**
 * Where the probes keep their marks: outside target/core-formal, so that the
 * script, as it clears that directory, never meets a mark that a probe writes
 * at that moment.
 */
const marks = join(root, 'target/core-formal-locks');

/**
 * The process id that the first line of a mark holds, if that process still
 * runs; else undefined. A process id of 0 would ask after the whole process
 * group, which always runs.
 */
export function runningHolder(lock) {
  let pid;
  try {
    pid = readFileSync(lock, 'utf8').split('\n')[0].trim();
  } catch {
    return undefined;
  }
  if (!/^[1-9]\d*$/.test(pid)) return undefined;
  try {
    process.kill(Number(pid), 0);
    return Number(pid);
  } catch {
    return undefined;
  }
}

/**
 * Marks the directory target/core-formal/<name> as in use by this process,
 * before the directory is made or read, and returns the directory. The mark
 * is target/core-formal-locks/<name>.lock, and it holds the process id.
 * scripts/verify-core-formal.sh clears target/core-formal, so it refuses to
 * start while the process of a mark still runs. The mark goes when the
 * process ends: at the end of a run, by `refuse`, by an interrupt that a
 * probe handles, or by a crash. A process that is killed outright leaves its
 * mark behind, and the script reports that mark as stale and removes it.
 *
 * While the script runs, it holds a mark of its own, and the probe is refused:
 * it would read tables that are not printed yet, or lose its directory.
 */
export function holdDirectory(name) {
  // The script reads the name of a mark as a directory of target/core-formal, so a name has no folders.
  if (name === '' || /[\\/]/.test(name)) throw new Error(`A mark names a directory of target/core-formal, not: ${name}`);
  const lock = join(marks, `${name}.lock`);
  mkdirSync(marks, {recursive: true});
  writeFileSync(lock, `${process.pid}\n`);
  process.on('exit', () => {
    // Another run of the same probe may have taken the mark since: its mark stays.
    try {
      if (readFileSync(lock, 'utf8').trim() === String(process.pid)) rmSync(lock, {force: true});
    } catch {
      // The mark is gone already.
    }
  });
  // The mark of this probe is written first and the script's mark read second. The script does the
  // same the other way round. So of a probe and the script that start at the same moment, at least
  // one sees the other and refuses.
  const script = runningHolder(verifying);
  if (script !== undefined) {
    refuse(`scripts/verify-core-formal.sh runs, as process ${script}, and clears target/core-formal. ` +
      'Start the probe again when it has ended.');
  }
  return join(cleared, name);
}

/** Why a check did not pass, in a line. */
const reason = result => !result.answered ? result.silent
  : result.differing.length > 0 ? `tables differ: ${result.differing.join(', ')}`
  : !result.compiles ? 'the sources do not compile'
  : result.stopped ?? 'sbt gave no reason';

/** Says what is wrong with the command line and ends the program: nothing has started yet. */
export function refuse(message) {
  console.error(message);
  process.exit(2);
}

/** How long sbt has for one answer, from PROBE_ANSWER_SECONDS: five minutes unless it says otherwise. */
function answerSeconds() {
  const given = process.env.PROBE_ANSWER_SECONDS ?? '300';
  const seconds = Number(given);
  // A text that is no number would give a wait of no time at all, and every change would get no answer.
  if (!/^\d+(\.\d+)?$/.test(given.trim()) || !(seconds > 0) || seconds > 86400) {
    refuse(`PROBE_ANSWER_SECONDS must be a number of seconds from above 0 to 86400, not: ${given}`);
  }
  return seconds;
}

/**
 * The changes that the command line chooses. A number that names no change, a
 * shard that does not exist and a choice of nothing are refused: a run of
 * nothing would pass and prove nothing.
 */
export function choose(all, options, what) {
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
 *   caught, stopped     the check says that it stopped before it compared
 *                       every row, because the changed code refused a fixed
 *                       value of a table: no digest can be built any more,
 *                       for example
 *   passes, as recorded unreachable.json says why no input can tell this
 *                       change from the code as it is
 *   SURVIVED            the tables miss it and no record explains it; the
 *                       unit tests of the core then run with the change in
 *                       place, and the output says whether they see it
 *   does not compile    which proves nothing
 *   no answer           sbt ended or stayed silent, twice: that says nothing
 *                       about the change
 *   no evidence         the check failed without a table that differs, a
 *                       compile error or that line of the check: an error
 *                       that sbt reports alone may be the machine's, such
 *                       as memory that has run out
 *
 * The run fails for every outcome below `passes, as recorded`, for a record
 * whose change is caught after all, and for a record that names no change.
 * Only a table that differs, or a stop that the check reports itself, is a
 * catch. A run that ends sound removes its copy; any other run leaves it.
 * While the run lasts, its copy is marked as in use: see `holdDirectory`.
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
  // The copy is held before anything is read: while the script runs, that is what the probe says.
  const copy = holdDirectory(`copy-for-${probe}${copyName}`);
  if (!existsSync(tables)) refuse(`No tables in ${tables}. Run scripts/verify-core-formal.sh in the formal shell first.`);
  const seconds = answerSeconds();
  const records = JSON.parse(readFileSync(join(here, 'unreachable.json'), 'utf8')).filter(record => record.probe === probe);
  const recorded = new Map(records.map(record => [nameOf(record), record]));
  const names = new Set(all.map(one => one.name));
  const lost = records.filter(record => !names.has(nameOf(record)));

  workingCopy(copy);
  const session = openSession(copy, relative(copy, tables), seconds * 1000);
  // An interrupt ends sbt too, with whatever it started. The checkout needs no repair: nothing was written to it.
  for (const [signal, status] of [['SIGINT', 130], ['SIGTERM', 143], ['SIGHUP', 129]]) {
    process.once(signal, () => {
      session.killNow();
      process.exit(status);
    });
  }
  const baseline = await session.check();
  if (!baseline.answered || !baseline.passed) {
    await session.stop(true);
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
        await session.again();
        result = await session.check();
        if (!result.answered) await session.again();
      }
      if (result.answered && result.passed && !record) {
        seenByUnitTests = await session.unitTests();
        // Without an answer the session is lost: the next change gets a new one, and does not wait for this one.
        if (seenByUnitTests === undefined) await session.again();
      }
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
    // What sbt printed last, where the outcome says nothing about the change.
    if (['does not compile', 'no evidence', 'no answer'].includes(outcome) && result.end) console.log(result.end);
  }
  // The copy has the sources of the checkout again. They must still pass: else the session went wrong.
  const after = await session.check();
  await session.stop();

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
    if (after.end) console.log(after.end);
  }
  const sound = count('SURVIVED') + count('does not compile') + stale + unsettled + lost.length === 0 &&
    after.answered && after.passed;
  // A sound run has nothing left to show. Another one keeps its copy, for whoever looks into it.
  if (sound) rmSync(copy, {recursive: true, force: true});
  process.exitCode = sound ? 0 : 1;
}
