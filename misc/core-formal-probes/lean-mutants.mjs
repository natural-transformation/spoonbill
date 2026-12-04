// Plants one defect at a time in a copy of the Lean models and builds the
// library. Every defect must break a proof: then the theorems pin the models
// down, and a wrong model would not pass unseen.
//
// The defects are in lean-mutants.json: a model file, a text that occurs
// exactly once in it, and its replacement. The copy is in
// target/core-formal/lean-mutants; the models in modules/core/formal are
// never changed.
//
//   nix develop --no-write-lock-file --command \
//     node misc/core-formal-probes/lean-mutants.mjs
//
// Numbers as arguments run only those defects: `lean-mutants.mjs 3 27`.
import {cpSync, readFileSync, rmSync, writeFileSync} from 'node:fs';
import {spawnSync} from 'node:child_process';
import {dirname, join, resolve} from 'node:path';
import {fileURLToPath} from 'node:url';

const here = dirname(fileURLToPath(import.meta.url));
const root = resolve(here, '../..');
const work = join(root, 'target/core-formal/lean-mutants');
const mutants = JSON.parse(readFileSync(join(here, 'lean-mutants.json'), 'utf8'));
// A number that names no defect is refused: a run of nothing would pass and prove nothing.
for (const option of process.argv.slice(2)) {
  if (!/^\d+$/.test(option) || Number(option) < 1 || Number(option) > mutants.length) {
    console.error(`There is no defect ${option}: they are numbered 1 to ${mutants.length}.`);
    process.exit(2);
  }
}
const only = new Set(process.argv.slice(2).map(Number));

rmSync(work, {recursive: true, force: true});
cpSync(join(root, 'modules/core/formal'), work, {
  recursive: true,
  filter: source => !source.includes('/.lake'),
});
// A planted defect may leave a variable unused. Only a failing proof counts
// here, so a warning does not fail the build of this copy.
const lakefile = join(work, 'lakefile.toml');
writeFileSync(lakefile, readFileSync(lakefile, 'utf8').replace('warningAsError = true', 'warningAsError = false'));

/** Builds the copy in the formal shell, which has Lean. */
function build() {
  const run = spawnSync(
    'nix', ['develop', `${root}#formal`, '--no-write-lock-file', '--command', 'lake', 'build'],
    {cwd: work, encoding: 'utf8', maxBuffer: 1 << 28},
  );
  return {passed: run.status === 0, output: `${run.stdout}${run.stderr}`};
}

/** The theorems that hold a failing line: each error belongs to the declaration above it. */
function brokenTheorems(output, mutatedFile, mutatedText) {
  const names = [];
  for (const [, file, line] of output.matchAll(/error: (SpoonbillCore\/[A-Za-z0-9/]+\.lean):(\d+):\d+/g)) {
    const path = join(work, file);
    const lines = (path === mutatedFile ? mutatedText : readFileSync(path, 'utf8')).split('\n');
    for (let at = Number(line) - 1; at >= 0; at--) {
      const declaration = /^(?:private )?(theorem|def|instance) ([A-Za-z_.']+)/.exec(lines[at]);
      if (declaration) {
        if (declaration[1] === 'theorem' && !names.includes(declaration[2])) names.push(declaration[2]);
        break;
      }
    }
  }
  return names;
}

if (!build().passed) {
  console.error('The unchanged models must build before any defect is planted.');
  process.exit(2);
}
console.log('baseline: builds');

const outcomes = [];
mutants.forEach((mutant, index) => {
  const number = index + 1;
  if (only.size > 0 && !only.has(number)) return;
  const path = join(work, 'SpoonbillCore', mutant.file);
  const original = readFileSync(path, 'utf8');
  if (original.split(mutant.from).length !== 2) {
    throw new Error(`${mutant.file}: the text of defect ${number} does not occur exactly once`);
  }
  const mutated = original.replace(mutant.from, () => mutant.to);
  let result;
  writeFileSync(path, mutated);
  try {
    result = build();
  } finally {
    writeFileSync(path, original);
  }
  const broken = result.passed ? [] : brokenTheorems(result.output, path, mutated);
  const outcome = broken.length > 0 ? 'breaks a proof'
    : result.passed ? 'SURVIVED'
    : 'fails without a broken proof';
  outcomes.push(outcome);
  const text = JSON.stringify(mutant.from.length > 50 ? `${mutant.from.slice(0, 50)}…` : mutant.from);
  console.log(`${number}/${mutants.length} ${outcome}: ${mutant.file}: ${text} -> [${broken.slice(0, 4).join(', ')}]`);
});

const broke = outcomes.filter(outcome => outcome === 'breaks a proof').length;
console.log(`broke a proof: ${broke} of ${outcomes.length}`);
process.exit(broke === outcomes.length ? 0 : 1);
