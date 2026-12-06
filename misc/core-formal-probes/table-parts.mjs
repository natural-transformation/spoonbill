// Reads the printed decision tables and checks that every part of an input
// decides a row.
//
// A table holds a few fixed records, and many rows ask about the same one. A
// change of the Scala code that reads the value of that fixture, where it
// should read a field of its record, then passes every row. So does a
// comparison that skips one value of a binding which no row changes alone.
// The sweeps do not make such changes: they drop a condition or move a bound.
//
// So this probe asks the tables themselves. Each cell of an input is split
// into its parts: the ids of a binding, the fields of a record. A part
// decides when two rows of one operation differ in that part alone, both hold
// a present value there, and the model answers them differently. No code can
// pass both rows and ignore the part.
//
// A part that is a text is asked a second question. A rule on a text is often
// a set of characters, and a sample of characters shows nothing of the
// others. So every ASCII character must decide a row in the first place of
// the text and in the last: two rows differ in that one character alone, and
// the model answers them differently.
//
//   nix develop --no-write-lock-file --command \
//     node misc/core-formal-probes/table-parts.mjs
//
// It reads target/core-formal/tables, which scripts/verify-core-formal.sh
// prints, and runs nothing else. It refuses to start while that script runs. `--list` prints every part with its state,
// and `--tables <directory>` reads the tables of another directory.
//
// What a part can come to:
//
//   decides                     two rows differ in it alone, and the model
//                               answers them differently
//   never decides, as recorded  rows differ in it alone, the answer stays,
//                               and unread-parts.json says why the model
//                               does not read it in that operation
//   one value, as recorded      no two rows differ in it alone, and a record
//                               says why the table has nothing to ask
//   decides together, as recorded
//                               a record names it with other parts: a record
//                               of the core holds one value in all of them,
//                               so none can differ alone, and two rows that
//                               differ in all of them are answered
//                               differently
//   never decides together, as recorded
//                               the same, but the answer stays, and the
//                               record says why the model reads none of them
//   NEVER DECIDES               rows differ in it alone, the answer stays,
//                               and no record explains it
//   ONE VALUE                   no two rows differ in it alone: the table
//                               never asks about a second value
//
// and the characters of a text, which are named as `<part>#characters`:
//
//   decides                     every ASCII character decides a row, in the
//                               first place and in the last
//   some characters never decide, as recorded
//                               a record says why the rule on this text is
//                               no set of characters
//   SOME CHARACTERS NEVER DECIDE
//                               the output names them
//
// The probe fails for every outcome in capitals, for a record whose part has
// another state than the record says, and for a record that names no part.
import {existsSync, readFileSync, readdirSync} from 'node:fs';
import {dirname, join, resolve} from 'node:path';
import {fileURLToPath} from 'node:url';
import {charactersText, operationsOf, survey} from './table-survey.mjs';
import {holdDirectory} from './probe-kit.mjs';

const here = dirname(fileURLToPath(import.meta.url));
const root = resolve(here, '../..');

/** The states that a record can name. */
export const recordedStates = ['never decides', 'one value', 'decides together', 'never decides together',
  'some characters never decide'];

/** The outcomes of a sound run. */
export const soundOutcomes = new Set(['decides', ...recordedStates.map(state => `${state}, as recorded`)]);

/**
 * Every part of every table with its outcome. `tables` maps the name of a
 * table to its text. A record names a table, an operation, parts of it, the
 * state that they have, and why.
 */
export function judge(tables, records) {
  const recorded = new Map();
  for (const record of records) {
    for (const part of record.parts) recorded.set(`${record.table} ${record.operation} ${part}`, record);
  }
  const all = [];
  for (const [table, text] of [...tables].sort(([left], [right]) => left.localeCompare(right))) {
    for (const [operation, rows] of [...operationsOf(text)].sort(([left], [right]) => left.localeCompare(right))) {
      const groups = records
        .filter(record => record.table === table && record.operation === operation && record.state.endsWith(' together'))
        .map(record => record.parts);
      const surveyed = survey(rows, groups);
      const one = (part, state, more) => {
        const name = `${table} ${operation} ${part}`;
        const record = recorded.get(name);
        const outcome = state === 'decides' ? (record ? 'decides, though recorded' : 'decides')
          : !record ? state.toUpperCase()
          : record.state === state ? `${state}, as recorded`
          // Parts that hold one value of a record: none differs alone, and all of them together are judged.
          : state === 'one value' && record.state === `${surveyed.together.get(record.parts.join('+'))} together`
            ? `${record.state}, as recorded`
          : `${state}, though recorded as: ${record.state}`;
        all.push({name, table, operation, part, state, outcome, record, ...more});
      };
      for (const [part, {state, values, example, characters}] of surveyed.parts) {
        one(part, state, {values, example});
        if (characters === undefined) continue;
        const whole = characters.first.length + characters.last.length === 0;
        const never = whole ? [] : [`first: ${charactersText(characters.first) || 'all decide'}`,
          `last: ${charactersText(characters.last) || 'all decide'}`];
        one(`${part}#characters`, whole ? 'decides' : 'some characters never decide', {values: never, example: null});
      }
    }
  }
  const names = new Set(all.map(one => one.name));
  return {all, lost: [...recorded.keys()].filter(name => !names.has(name))};
}

const short = (text, length = 150) => (text.length > length ? `${text.slice(0, length)}…` : text);
const ofText = one => one.part.endsWith('#characters');

/** Says what is wrong with the command line or the files and ends the program: nothing was judged. */
function refuse(message) {
  console.error(message);
  process.exit(2);
}

function main() {
  const options = process.argv.slice(2);
  const elsewhere = options.indexOf('--tables');
  const given = elsewhere < 0 ? [] : options.splice(elsewhere, 2);
  const unknown = options.find(option => option !== '--list');
  if (unknown !== undefined || (given.length > 0 && given[1] === undefined)) {
    refuse(`Unknown option: ${unknown ?? '--tables without a directory'}. This probe takes --list and --tables <directory>.`);
  }
  const directory = given.length > 0 ? resolve(given[1]) : join(root, 'target/core-formal/tables');
  // The tables of the checkout are marked while they are read, so that the verification script does
  // not clear them, and they are not read while the script prints them.
  if (given.length === 0) holdDirectory(directory);
  const files = existsSync(directory) ? readdirSync(directory).filter(name => name.endsWith('.tsv')) : [];
  // Without a table every part would pass, and the run would prove nothing.
  if (files.length === 0) refuse(`No tables in ${directory}. Run scripts/verify-core-formal.sh in the formal shell first.`);
  const tables = new Map(files.map(name => [name.replace(/\.tsv$/, ''), readFileSync(join(directory, name), 'utf8')]));
  const records = JSON.parse(readFileSync(join(here, 'unread-parts.json'), 'utf8'));
  for (const record of records) {
    if (!recordedStates.includes(record.state)) {
      refuse(`A record of unread-parts.json names no state: ${record.table} ${record.operation}. Its "state" is one of: ${recordedStates.join(', ')}.`);
    }
  }
  const {all, lost} = judge(tables, records);

  const show = one => {
    const values = ofText(one) ? one.values.join('; ')
      : `${short(one.values.slice(0, 6).join(' '), 60)}${one.values.length > 6 ? ' …' : ''}`;
    console.log(`${one.name}: ${one.outcome} [${values}]`);
    if (one.example) for (const cells of one.example) console.log(`    ${short(cells.join('  '))}`);
  };
  if (options.includes('--list')) {
    for (const one of all) show(one);
    return;
  }
  const open = all.filter(one => !soundOutcomes.has(one.outcome));
  for (const one of open) show(one);
  for (const name of lost) console.log(`A record of unread-parts.json names no part: ${name}`);
  for (const table of tables.keys()) {
    const mine = all.filter(one => one.table === table);
    console.log(`${table}: ${mine.filter(one => !ofText(one)).length} parts and ${mine.filter(ofText).length} texts; ` +
      `${mine.filter(one => one.outcome === 'decides').length} decide; ` +
      `${mine.filter(one => soundOutcomes.has(one.outcome) && one.outcome !== 'decides').length} are as recorded; ` +
      `${mine.filter(one => !soundOutcomes.has(one.outcome)).length} are open`);
  }
  const count = (...wanted) => all.filter(one => wanted.includes(one.outcome)).length;
  console.log(`${all.filter(one => !ofText(one)).length} parts of the inputs in ${tables.size} tables, ` +
    `and the characters of ${all.filter(ofText).length} texts: ${count('decides')} decide a row; ` +
    `${count('decides together, as recorded')} decide together with another part, as recorded; ` +
    `${count('never decides, as recorded', 'never decides together, as recorded')} never decide, as recorded; ` +
    `${count('one value, as recorded')} take one value, as recorded; ` +
    `${count('some characters never decide, as recorded')} texts are not asked by character, as recorded; ` +
    `${open.length} are open; ${lost.length} records name no part`);
  process.exitCode = open.length === 0 && lost.length === 0 ? 0 : 1;
}

// import.meta.main holds when node was started with this file, also through a link (such as /tmp on macOS),
// where process.argv[1] and the URL of this module name different paths.
if (import.meta.main) main();
