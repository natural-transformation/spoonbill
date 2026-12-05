import assert from 'node:assert/strict';
import test from 'node:test';
import {spawnSync} from 'node:child_process';
import {mkdtempSync, readFileSync, rmSync, writeFileSync} from 'node:fs';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
import {fileURLToPath} from 'node:url';
import {judge, recordedStates, soundOutcomes} from './core-formal-probes/table-parts.mjs';
import {charactersText, parts, survey, unitsOf} from './core-formal-probes/table-survey.mjs';

// The probe of the tables: which parts of an input the rows ask about alone.

const places = cell => parts(cell, '1').map(one => `${one.place}=${one.value}`);
const rowsOf = lines => lines.map(line => line.split(' '));
const stateOf = (lines, groups) => {
  const surveyed = survey(rowsOf(lines), groups);
  return Object.fromEntries([...surveyed.parts].map(([place, part]) => [place, part.state]));
};

test('a cell is split into the values of its records, each with its place', () => {
  assert.deepEqual(places('u9|u1,u2,0|t10|Release'), ['1/1=u9', '1/2/1=u1', '1/2/2=u2', '1/2/3=0', '1/3=t10', '1/4=Release']);
  // A slot, and a predecessor with a scope, an authority and a host inside.
  assert.deepEqual(places('0/-/+cu11'), ['1/1=0', '1/2=-', '1/3=+cu11']);
  assert.deepEqual(places('ok1~ok2!d1;3;+u3!true'), ['1/1/1=ok1', '1/1/2=ok2', '1/2/1=d1', '1/2/2=3', '1/2/3=+u3', '1/3=true']);
  assert.deepEqual(places('t10'), ['1=t10']);
});

test('a word in front of a record names its kind and is a step of the place', () => {
  assert.deepEqual(places('u9|R:u7:-'), ['1/1=u9', '1/2/R/1=u7', '1/2/R/2=-']);
  assert.deepEqual(places('cu1|+ch:s1x7:11'), ['1/1=cu1', '1/2/+ch/1=s1x7', '1/2/+ch/2=11']);
  assert.deepEqual(places('u1|Closed:Requested:NotSent'), ['1/1=u1', '1/2/Closed/1=Requested', '1/2/Closed/2=NotSent']);
  // A number in front is a value: only a word names a kind.
  assert.deepEqual(places('3:4'), ['1/1=3', '1/2=4']);
});

test('a text is one part, whatever separators it holds', () => {
  assert.deepEqual(places("'https://a.example:443/x,y;z!"), ["1='https://a.example:443/x,y;z!"]);
  assert.deepEqual(places("'realm~'browser"), ["1/1='realm", "1/2='browser"]);
  assert.deepEqual(places("['https://a|'http://b"), ["1/1=['https://a", "1/2='http://b"]);
  assert.deepEqual(unitsOf("'a%0009b"), [97, 9, 98]);
  assert.deepEqual(unitsOf("+'/"), [47]);
  assert.deepEqual(unitsOf("['x"), [120]);
  assert.equal(unitsOf('u7'), undefined);
  // A text behind a word is no text of a rule: the tables write a broken key so.
  assert.equal(unitsOf("bad'6:deviceview"), undefined);
});

test('a part decides when two rows differ in it alone and are answered differently', () => {
  const state = stateOf([
    'check u1 t10 d1 ok',
    'check u2 t10 d1 refused',
    'check u1 t11 d1 ok',
    'check u2 t11 d2 refused',
  ]);
  // The first argument decides. The second differs alone, and the answer stays.
  assert.deepEqual(state, {1: 'decides', 2: 'never decides', 3: 'one value'});
});

test('a missing value beside a present one is no second value', () => {
  assert.deepEqual(stateOf(['check u1 ok', 'check null refused', 'check - refused', 'check +null refused']), {1: 'one value'});
  assert.deepEqual(stateOf(['check +u1 ok', 'check +u2 refused', 'check - refused']), {1: 'decides'});
});

test('a part of a record is judged over every form that holds it', () => {
  const state = stateOf([
    'commit u9|t10|A - refused',
    'commit u9|t10|R:u7:- u7 ok:u9',
    'commit u8|t10|R:u7:- u7 ok:u8',
    'commit u9|t10|R:u7:+Revoked u7 ok:u9',
    'commit u9|t11|A - refused',
  ]);
  // The id decides for a reserved grant. The expiry differs alone only for one that is
  // available, where the answer stays. `A` alone is the kind of the state, and no part.
  assert.deepEqual(state, {'1/1': 'decides', '1/2': 'never decides', '1/3/R/1': 'one value', '1/3/R/2': 'one value', 2: 'one value'});
});

test('a state without values stays a part when it is one of several words', () => {
  const state = stateOf(['next u1|Prepared ok', 'next u1|Emitted refused', 'next u1|Closed:Requested refused']);
  assert.equal(state['1/2'], 'decides');
  assert.equal(state['1/2/Closed/1'], 'one value');
});

test('rows that differ in two parts say nothing about either', () => {
  assert.deepEqual(stateOf(['check u1 t10 ok', 'check u2 t11 refused']), {1: 'one value', 2: 'one value'});
});

test('parts that hold one value of a record are judged together', () => {
  const lines = ['recover d1|u5!d1 ok', 'recover d9|u5!d9 refused', 'recover d1|u6!d1 ok'];
  const surveyed = survey(rowsOf(lines), [['1/1', '1/2/2'], ['1/1', '1/2/1']]);
  assert.equal(surveyed.parts.get('1/1').state, 'one value');
  assert.equal(surveyed.together.get('1/1+1/2/2'), 'decides');
  // No two rows differ in exactly these two places.
  assert.equal(surveyed.together.get('1/1+1/2/1'), 'one value');
  const unread = survey(rowsOf(['recover d1|u5!d1 ok', 'recover d9|u5!d9 ok']), [['1/1', '1/2/2']]);
  assert.equal(unread.together.get('1/1+1/2/2'), 'never decides');
});

const letters = unit => unit >= 97 && unit <= 122;
const textOf = units => `'${units.map(unit => (unit > 32 && unit < 127 && !'%|~'.includes(String.fromCharCode(unit))
  ? String.fromCharCode(unit) : `%${unit.toString(16).padStart(4, '0')}`)).join('')}`;
const nameRows = forms => Array.from({length: 128}, (_, unit) => forms(unit)).flat()
  .map(units => ['name', textOf(units), units.every(letters) ? 'ok' : 'refused']);

test('every ASCII character must decide in the first and in the last place of a text', () => {
  const first = survey(nameRows(unit => [[unit, 120]])).parts.get('1');
  assert.deepEqual(first.characters.first, []);
  assert.equal(first.characters.last.length, 128);
  const both = survey(nameRows(unit => [[unit, 120], [120, unit]])).parts.get('1');
  assert.deepEqual(both.characters, {first: [], last: []});
  // A text of one character shows neither place: its first place is its last.
  const single = survey(nameRows(unit => [[unit]])).parts.get('1');
  assert.equal(single.characters.first.length + single.characters.last.length, 256);
  // A sample of characters leaves the others out, and the output names them.
  const sample = survey(nameRows(unit => (unit === 59 ? [] : [[unit, 120], [120, unit]]))).parts.get('1');
  assert.deepEqual(sample.characters, {first: [59], last: [59]});
  assert.equal(charactersText([0, 1, 2, 59, 97, 98, 99, 127]), '%00..%02 ; a..c %7f');
});

test('a rule that answers every character alike shows no character', () => {
  const rows = Array.from({length: 128}, (_, unit) => ['origin', textOf([unit, 120]), 'refused']);
  assert.equal(survey(rows).parts.get('1').characters.first.length, 128);
});

const table = lines => new Map([['sample', lines.join('\n').replaceAll(' ', '\t')]]);
const outcomes = (lines, records) => {
  const {all, lost} = judge(table(lines), records);
  return {...Object.fromEntries(all.map(one => [`${one.operation} ${one.part}`, one.outcome])), lost};
};

test('a part that never decides needs a record, and a record that is out of date fails', () => {
  const lines = ['check u1 t10 ok', 'check u2 t10 refused', 'check u1 t11 ok', 'show d1 text', 'show d2 text'];
  const record = (operation, part, state) => ({table: 'sample', operation, parts: [part], state, why: 'A reason of more than twenty characters.'});
  assert.deepEqual(outcomes(lines, []), {'check 1': 'decides', 'check 2': 'NEVER DECIDES', 'show 1': 'NEVER DECIDES', lost: []});
  const recorded = outcomes(lines, [record('check', '2', 'never decides'), record('show', '1', 'never decides')]);
  assert.deepEqual(recorded, {'check 1': 'decides', 'check 2': 'never decides, as recorded', 'show 1': 'never decides, as recorded', lost: []});
  assert.ok(Object.values(recorded).slice(0, 3).every(outcome => soundOutcomes.has(outcome)));
  // A record of a part that decides, one with another state, and one that names no part.
  const stale = outcomes(lines, [record('check', '1', 'never decides'), record('check', '2', 'one value'), record('check', '7', 'one value')]);
  assert.equal(stale['check 1'], 'decides, though recorded');
  assert.equal(stale['check 2'], 'never decides, though recorded as: one value');
  assert.deepEqual(stale.lost, ['sample check 7']);
  assert.ok(!soundOutcomes.has(stale['check 1']) && !soundOutcomes.has(stale['check 2']));
});

test('a record of parts that decide together is checked against the rows', () => {
  const lines = ['recover d1|u5!d1 ok', 'recover d9|u5!d9 refused'];
  const record = state => [{table: 'sample', operation: 'recover', parts: ['1/1', '1/2/2'], state, why: 'One binding key in two places.'}];
  assert.equal(outcomes(lines, record('decides together'))['recover 1/1'], 'decides together, as recorded');
  assert.equal(outcomes(lines, record('never decides together'))['recover 1/1'], 'one value, though recorded as: never decides together');
  assert.equal(outcomes(lines, [])['recover 1/1'], 'ONE VALUE');
});

test('the characters of a text have an outcome of their own', () => {
  const lines = nameRows(unit => [[unit, 120]]).map(cells => cells.join(' '));
  const found = outcomes(lines, []);
  assert.equal(found['name 1'], 'decides');
  assert.equal(found['name 1#characters'], 'SOME CHARACTERS NEVER DECIDE');
  const recorded = outcomes(lines, [{table: 'sample', operation: 'name', parts: ['1#characters'], state: 'some characters never decide', why: 'No set of characters.'}]);
  assert.equal(recorded['name 1#characters'], 'some characters never decide, as recorded');
});

test('every record of unread-parts.json names a state and gives its reason', () => {
  const records = JSON.parse(readFileSync(new URL('./core-formal-probes/unread-parts.json', import.meta.url), 'utf8'));
  const seen = new Set();
  for (const record of records) {
    const name = `${record.table} ${record.operation}`;
    assert.ok(recordedStates.includes(record.state), `${name}: ${record.state}`);
    assert.ok(record.why.length > 20, `${name} needs its reason`);
    assert.ok(record.parts.length > 0, `${name} names no part`);
    assert.equal(record.parts.length > 1 || !record.state.endsWith(' together'), true, `${name}: one part is not together`);
    for (const part of record.parts) {
      assert.ok(!seen.has(`${name} ${part}`), `${name} ${part} has two records`);
      seen.add(`${name} ${part}`);
      assert.equal(part.endsWith('#characters'), record.state === 'some characters never decide', `${name} ${part}`);
    }
  }
});

test('the probe refuses to run without tables, and fails for a part without a record', () => {
  const probe = fileURLToPath(new URL('./core-formal-probes/table-parts.mjs', import.meta.url));
  const directory = mkdtempSync(join(tmpdir(), 'spoonbill-tables-'));
  try {
    const run = (...options) => spawnSync(process.execPath, [probe, ...options], {encoding: 'utf8'});
    const empty = run('--tables', directory);
    assert.equal(empty.status, 2);
    assert.match(empty.stderr, /No tables in /);
    assert.equal(run('--everything').status, 2);
    writeFileSync(join(directory, 'sample.tsv'), 'check\tu1\tok\ncheck\tu2\trefused\ncheck\tu1\tok\n');
    const other = run('--tables', directory);
    assert.match(other.stdout, /1 parts of the inputs in 1 tables, and the characters of 0 texts: 1 decide a row;.* 0 are open/);
    // The records are those of the real tables. Here they name no part, which fails the run.
    assert.match(other.stdout, /A record of unread-parts\.json names no part: browser-ceremony bind /);
    assert.equal(other.status, 1);
    writeFileSync(join(directory, 'sample.tsv'), 'check\tu1\tok\ncheck\tnull\trefused\n');
    const open = run('--tables', directory);
    assert.match(open.stdout, /sample check 1: ONE VALUE \[u1\]/);
    assert.equal(open.status, 1);
    assert.match(run('--tables', directory, '--list').stdout, /sample check 1: ONE VALUE/);
  } finally {
    rmSync(directory, {recursive: true, force: true});
  }
});
