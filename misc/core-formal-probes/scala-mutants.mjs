// Plants one defect at a time in the Scala sources of modules/core and runs
// the model check. Every defect must make the check fail: then the decision
// tables see that kind of change.
//
// The defects are in scala-mutants.json: a file, a text that occurs exactly
// once in it, and its replacement. Every defect is planted in a copy of the
// repository under target/core-formal: the sources of the checkout are never
// written.
//
// First print the tables (scripts/verify-core-formal.sh does), then:
//
//   nix develop --no-write-lock-file --command \
//     node misc/core-formal-probes/scala-mutants.mjs
//
// probe-kit.mjs says what `--list`, `--shard 1/3` and numbers do, and what
// each outcome means: `scala-mutants.mjs 35 55 56` runs only those defects.
import {readFileSync} from 'node:fs';
import {dirname, join} from 'node:path';
import {fileURLToPath} from 'node:url';
import {run} from './probe-kit.mjs';
import {change, sources} from './scala-source.mjs';

const here = dirname(fileURLToPath(import.meta.url));
const listed = JSON.parse(readFileSync(join(here, 'scala-mutants.json'), 'utf8'));
const short = value => JSON.stringify(value.length > 60 ? `${value.slice(0, 60)}…` : value);

const defects = listed.map((defect, index) => {
  const path = join(sources, defect.file);
  const text = readFileSync(path, 'utf8');
  if (text.split(defect.from).length !== 2) {
    throw new Error(`${defect.file}: the text of defect ${index + 1} does not occur exactly once`);
  }
  const from = text.indexOf(defect.from);
  return change(path, text, from, from + defect.from.length, defect.to, `${short(defect.from)} -> ${short(defect.to)}`);
});

await run(defects, 'defect', 'scala-mutants');
