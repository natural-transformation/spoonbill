// Asks a URL Standard engine about every origin that the rule accepts.
//
// The Lean model proves what the origin rule says (BrowserOrigin.lean, rows M2
// and M6 of the catalogue), and the decision tables tie the Scala code to it.
// Neither says that a browser sends an accepted text as it is written: there
// is no model of the URL Standard. This check tests that, one text at a time.
// It reads the rows of `origin` in the printed policy table, keeps the texts
// that the model accepts, and asks the `URL` class of the engine that runs it
// for the origin of each. An accepted text must be its own origin.
//
// A label that starts with `xn--` is checked as ASCII only; the rule does not
// decode Punycode. The engine refuses a label that is no valid Punycode, so
// such labels are recorded in origin-exceptions.json, each with a reason. The
// check fails for an accepted text that is not its own origin, unless the
// engine refuses it and one of its labels is recorded, and for a record that
// excuses no text.
//
//   nix develop --no-write-lock-file --command \
//     node misc/core-formal-probes/origin-soundness.mjs
//
// It reads target/core-formal/tables, which scripts/verify-core-formal.sh
// prints, and `--tables <directory>` reads another directory.
import {existsSync, readFileSync} from 'node:fs';
import {dirname, join, resolve} from 'node:path';
import {fileURLToPath} from 'node:url';
import {holdDirectory} from './probe-kit.mjs';
import {operationsOf, unitsOf} from './table-survey.mjs';

const here = dirname(fileURLToPath(import.meta.url));
const root = resolve(here, '../..');

/** The text of a cell that holds one: its code units as a string. */
export function textOf(cell) {
  const units = unitsOf(cell);
  return units === undefined ? undefined : String.fromCharCode(...units);
}

/**
 * The texts that the rows of `origin` accept, found by the operation's name:
 * after the name, the first cell is the text and the last the answer.
 */
export function acceptedOrigins(tableText) {
  const rows = operationsOf(tableText).get('origin') ?? [];
  return [...new Set(rows.filter(cells => cells[cells.length - 1].startsWith('ok:')).map(cells => textOf(cells[1])))]
    .filter(text => text !== undefined);
}

/** What the engine sends as the origin of a text, or why the text has none of its own. */
export function engineOrigin(text) {
  try {
    const url = new URL(text);
    const plain = url.pathname === '/' && url.search === '' && url.hash === '' && url.username === '' &&
      url.password === '';
    return plain ? url.origin : `not an origin: ${url.href}`;
  } catch {
    return 'refused';
  }
}

/** The labels of the host of an origin text. */
export function labelsOf(text) {
  return text.replace(/^https?:\/\//, '').replace(/:\d+$/, '').split('.');
}

/**
 * Each accepted text that the engine does not send as written and no record
 * excuses, with what the engine sends; each record that excuses none; and how
 * many texts are sent as written and how many a record excuses.
 *
 * A record excuses only a text that the engine refuses, as an engine refuses
 * a label of no valid Punycode. A text with a recorded label that the engine
 * writes otherwise, such as with another port, is unsound like any other.
 */
export function judgeOrigins(texts, exceptions) {
  const recorded = new Set(exceptions.map(record => record.label));
  const used = new Set();
  const unsound = [];
  let sent = 0;
  let excused = 0;
  for (const text of texts) {
    const engine = engineOrigin(text);
    const label = labelsOf(text).find(one => recorded.has(one));
    if (engine === text) sent += 1;
    else if (engine === 'refused' && label !== undefined) {
      excused += 1;
      used.add(label);
    } else unsound.push({text, engine});
  }
  const stale = exceptions.filter(record => !used.has(record.label)).map(record => record.label);
  return {unsound, stale, sent, excused};
}

function refuse(message) {
  console.error(message);
  process.exit(2);
}

function main() {
  const options = process.argv.slice(2);
  const elsewhere = options.indexOf('--tables');
  const given = elsewhere < 0 ? [] : options.splice(elsewhere, 2);
  if (options.length > 0 || (given.length > 0 && given[1] === undefined)) {
    refuse(`Unknown option: ${options[0] ?? '--tables without a directory'}. This check takes --tables <directory>.`);
  }
  const directory = given.length > 0 ? resolve(given[1]) : join(root, 'target/core-formal/tables');
  // The tables of the checkout are marked while they are read, as table-parts.mjs marks them, so that
  // the verification script does not clear them, and they are not read while the script prints them.
  if (given.length === 0) holdDirectory('tables');
  const file = join(directory, 'browser-policy.tsv');
  if (!existsSync(file)) refuse(`No policy table in ${directory}. Run scripts/verify-core-formal.sh in the formal shell first.`);
  const texts = acceptedOrigins(readFileSync(file, 'utf8'));
  // Without an accepted origin every check would pass, and the run would prove nothing.
  if (texts.length === 0) refuse(`The policy table in ${directory} holds no accepted origin.`);
  const exceptions = JSON.parse(readFileSync(join(here, 'origin-exceptions.json'), 'utf8'));
  const {unsound, stale, sent, excused} = judgeOrigins(texts, exceptions);
  for (const one of unsound) console.log(`NOT SENT AS WRITTEN: ${one.text} (engine: ${one.engine})`);
  for (const label of stale) console.log(`A record of origin-exceptions.json excuses no origin: ${label}`);
  console.log(`${texts.length} origins that the model accepts; ${sent} are sent as written by Node ` +
    `${process.versions.node} (ada ${process.versions.ada}); ${excused} are refused for a recorded label; ` +
    `${unsound.length} are not sent as written; ${stale.length} records excuse no origin`);
  if (unsound.length > 0 || stale.length > 0) process.exit(1);
}

if (import.meta.main) main();
