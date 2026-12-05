// How the probes of the Lean models run: a copy of the Lean project to make
// changes in, and the loop that makes one change at a time, builds the
// library, and says whether a proof broke.
import {cpSync, readFileSync, rmSync, writeFileSync} from 'node:fs';
import {spawnSync} from 'node:child_process';
import {dirname, join, relative} from 'node:path';
import {fileURLToPath} from 'node:url';
import {choose, refuse} from './probe-kit.mjs';
import {named, nameOf} from './scala-source.mjs';
import {brokenTheorems, formal, library, root} from './lean-source.mjs';
import {lastLines, plain} from './sbt-session.mjs';

const here = dirname(fileURLToPath(import.meta.url));

/**
 * Where the formal shell finds its programs. Nix is asked once, and every
 * build of the run then uses the same Lean.
 */
function formalPath() {
  const run = spawnSync('nix',
    ['develop', `${root}#formal`, '--no-write-lock-file', '--command', 'bash', '-c', 'printf %s "$PATH"'],
    {encoding: 'utf8', maxBuffer: 1 << 24});
  if (run.status !== 0 || !run.stdout) refuse(`The formal shell did not start.\n${lastLines(`${run.stdout}${run.stderr}`)}`);
  return run.stdout;
}

/**
 * Makes each change alone in a copy of the Lean project and builds the
 * library there. The models of the checkout are never written. The options of
 * the command line choose the changes, as for the probes of the Scala sources:
 *
 *   --list        print the changes and run nothing
 *   --shard 1/3   every third change, starting with the second
 *   12 40 41      only the changes with these numbers
 *
 * What a change can come to:
 *
 *   breaks a proof                 an error of the build is inside a theorem
 *   passes, as recorded            the library builds, and unreachable.json
 *                                  says why no theorem can depend on what
 *                                  the change took away
 *   does not build, as recorded    the errors are outside every theorem, and
 *                                  unreachable.json says why this change
 *                                  cannot be made alone
 *   SURVIVED                       the library builds and no record explains
 *                                  it: no theorem depends on what changed
 *   fails without a broken proof   every error is inside a definition, a
 *                                  structure or an instance: the change does
 *                                  not build and proves nothing
 *   no answer                      the build did not end in time
 *
 * The run fails for every outcome below the third, for a record whose change
 * breaks a proof after all, and for a record that names no change. A run that
 * ends sound removes its copy; any other run leaves it.
 */
export function run(changes, what, probe) {
  const options = process.argv.slice(2);
  const all = named(changes, library);
  const {chosen, copyName} = choose(all, options, what);
  const label = one => `${one.number}/${all.length} ${relative(library, one.path)}:${one.line}: ${one.note}`;

  if (options.includes('--list')) {
    for (const one of chosen) console.log(`${label(one)}\n    ${one.source}`);
    return;
  }
  const records = JSON.parse(readFileSync(join(here, 'unreachable.json'), 'utf8')).filter(record => record.probe === probe);
  const recorded = new Map(records.map(record => [nameOf(record), record]));
  const names = new Set(all.map(one => one.name));
  const lost = records.filter(record => !names.has(nameOf(record)));

  const path = formalPath();
  const work = join(root, 'target/core-formal', `${probe}${copyName}`);
  rmSync(work, {recursive: true, force: true});
  cpSync(formal, work, {recursive: true, filter: source => !source.includes('/.lake')});
  // A change may leave a variable unused. Only a failing proof counts here, so
  // a warning does not fail the build of this copy.
  const lakefile = join(work, 'lakefile.toml');
  writeFileSync(lakefile, readFileSync(lakefile, 'utf8').replace('warningAsError = true', 'warningAsError = false'));

  /** Builds the copy with the Lean of the formal shell. A build of the whole library takes under a minute. */
  const build = () => {
    const built = spawnSync('lake', ['build'], {
      cwd: work, encoding: 'utf8', maxBuffer: 1 << 28, env: {...process.env, PATH: path},
      timeout: 600000, killSignal: 'SIGKILL',
    });
    return {
      passed: built.status === 0,
      answered: built.error === undefined,
      output: plain(`${built.stdout ?? ''}${built.stderr ?? ''}`),
    };
  };

  const baseline = build();
  if (!baseline.passed) refuse(`The unchanged models must build before any ${what} is made.\n${lastLines(baseline.output)}`);
  console.log(`baseline: builds; ${chosen.length} of ${all.length} ${what}s in this run, in ${relative(root, work)}`);

  const outcomes = [];
  for (const one of chosen) {
    const record = recorded.get(one.name);
    const place = join(work, relative(formal, one.path));
    let result;
    writeFileSync(place, one.mutated);
    try {
      result = build();
    } finally {
      writeFileSync(place, readFileSync(one.path, 'utf8'));
    }
    const sourceOf = file => (join(work, file) === place ? one.mutated : readFileSync(join(work, file), 'utf8'));
    const broken = result.passed || !result.answered ? [] : brokenTheorems(result.output, sourceOf);
    const outcome = !result.answered ? 'no answer'
      : broken.length > 0 ? (record ? 'breaks a proof, though recorded' : 'breaks a proof')
      : result.passed ? (record ? 'passes, as recorded' : 'SURVIVED')
      : record ? 'does not build, as recorded'
      : 'fails without a broken proof';
    outcomes.push(outcome);
    const detail = broken.length > 0 ? broken.slice(0, 4).join(', ') : record ? record.why : '';
    console.log(`${label(one)}: ${outcome} [${detail}]\n    ${one.source}`);
    if (outcome === 'fails without a broken proof') console.log(lastLines(result.output));
  }

  const count = wanted => outcomes.filter(outcome => outcome === wanted).length;
  const asRecorded = count('passes, as recorded') + count('does not build, as recorded');
  const stale = count('breaks a proof, though recorded');
  console.log(`broke a proof: ${count('breaks a proof')} of ${outcomes.length}; ${asRecorded} are as recorded; ` +
    `${count('SURVIVED')} survived; ${count('fails without a broken proof')} fail without a broken proof; ` +
    `${stale} break a proof though recorded; ${count('no answer')} gave no answer`);
  for (const record of lost) console.log(`A record of unreachable.json names no ${what}: ${record.file}: ${record.change}`);
  const sound = count('breaks a proof') + asRecorded === outcomes.length && lost.length === 0;
  // A sound run has nothing left to show. Another one keeps its copy, for whoever looks into it.
  if (sound) rmSync(work, {recursive: true, force: true});
  process.exitCode = sound ? 0 : 1;
}
