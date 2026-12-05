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
// lean-kit.mjs says what `--list`, `--shard 1/3` and numbers do, and what
// each outcome means: `lean-mutants.mjs 3 27` runs only those defects.
// model-sweep.mjs makes the changes that can be read off the models; this
// list holds the ones that cannot, such as an answer that is exchanged.
import {readFileSync} from 'node:fs';
import {dirname, join} from 'node:path';
import {fileURLToPath} from 'node:url';
import {run} from './lean-kit.mjs';
import {library} from './lean-source.mjs';
import {change} from './scala-source.mjs';

const here = dirname(fileURLToPath(import.meta.url));
const listed = JSON.parse(readFileSync(join(here, 'lean-mutants.json'), 'utf8'));
const short = value => JSON.stringify(value.length > 60 ? `${value.slice(0, 60)}…` : value);

const defects = listed.map((defect, index) => {
  const path = join(library, defect.file);
  const text = readFileSync(path, 'utf8');
  if (text.split(defect.from).length !== 2) {
    throw new Error(`${defect.file}: the text of defect ${index + 1} does not occur exactly once`);
  }
  const from = text.indexOf(defect.from);
  return change(path, text, from, from + defect.from.length, defect.to, `${short(defect.from)} -> ${short(defect.to)}`);
});

run(defects, 'defect', 'lean-mutants');
