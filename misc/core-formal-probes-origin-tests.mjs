import assert from 'node:assert/strict';
import test from 'node:test';
import {spawnSync} from 'node:child_process';
import {mkdtempSync, readFileSync, rmSync, writeFileSync} from 'node:fs';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
import {fileURLToPath} from 'node:url';
import {acceptedOrigins, engineOrigin, judgeOrigins, labelsOf, textOf} from './core-formal-probes/origin-soundness.mjs';

// The check of what a browser sends: it reads the accepted origins of the printed
// policy table and asks the URL engine about each.

const table = [
  "origin\t'https://app.example\tok:Https~'app.example~null",
  "origin\t'https://app.example:443\terr:Port",
  "constructOrigin\t'https://other.example\tok:Https~'other.example~null",
  "origin\tnull\terr:Missing",
  "token\t'https://not.an.origin.row\ttrue",
  "origin\t'https://app.example\tok:Https~'app.example~null",
].join('\n');

test('the accepted origins are the texts of the origin rows that answer ok, each once', () => {
  assert.deepEqual(acceptedOrigins(table), ['https://app.example']);
  assert.equal(textOf("'https://a%003a.example"), 'https://a:.example');
  assert.equal(textOf('null'), undefined);
});

test('an accepted text that the engine sends as written passes, and is counted as sent', () => {
  assert.deepEqual(judgeOrigins(['https://app.example', 'http://[::1]:3000'], []),
    {unsound: [], stale: [], sent: 2, excused: 0});
});

test('an accepted text that the engine writes otherwise fails, with what the engine sends', () => {
  const {unsound} = judgeOrigins(['https://app.example:443', 'https://APP.example', 'https://user@app.example'], []);
  assert.deepEqual(unsound, [
    {text: 'https://app.example:443', engine: 'https://app.example'},
    {text: 'https://APP.example', engine: 'https://app.example'},
    {text: 'https://user@app.example', engine: 'not an origin: https://user@app.example/'},
  ]);
});

test('a recorded label excuses an origin that the engine refuses, and a record that excuses none is stale', () => {
  const records = [{label: 'xn--a', why: 'no Punycode'}, {label: 'xn--zz', why: 'no Punycode'}];
  assert.equal(engineOrigin('https://xn--a.example'), 'refused');
  assert.deepEqual(judgeOrigins(['https://xn--a.example', 'https://app.example'], records),
    {unsound: [], stale: ['xn--zz'], sent: 1, excused: 1});
  // A recorded label excuses only an origin that holds it.
  assert.deepEqual(judgeOrigins(['https://app.example:443'], records).unsound,
    [{text: 'https://app.example:443', engine: 'https://app.example'}]);
});

test('a recorded label does not excuse an origin that the engine writes otherwise', () => {
  // The engine sends this text without its default port: a record excuses a refusal only.
  const records = [{label: 'example', why: 'a record of a label that the engine reads'}];
  const judged = judgeOrigins(['https://app.example:443'], records);
  assert.deepEqual(judged.unsound, [{text: 'https://app.example:443', engine: 'https://app.example'}]);
  assert.deepEqual(judged.stale, ['example']);
  assert.equal(judged.excused, 0);
});

test('the labels of an origin are those of its host, without the scheme and the port', () => {
  assert.deepEqual(labelsOf('https://xn--a.example:8443'), ['xn--a', 'example']);
  assert.deepEqual(labelsOf('http://localhost'), ['localhost']);
});

test('every record of origin-exceptions.json names one Punycode label and gives its reason', () => {
  const records = JSON.parse(readFileSync(new URL('./core-formal-probes/origin-exceptions.json', import.meta.url), 'utf8'));
  const seen = new Set();
  for (const record of records) {
    assert.deepEqual(Object.keys(record).sort(), ['label', 'why'], `${record.label}: a label and a reason, nothing else`);
    // The rule reads only an `xn--` label otherwise than an engine: as ASCII, without decoding it.
    assert.match(record.label, /^xn--[a-z0-9-]*$/, `${record.label} is no Punycode label`);
    assert.ok(record.why.length > 20, `${record.label} needs its reason`);
    assert.ok(!seen.has(record.label), `${record.label} has two records`);
    seen.add(record.label);
  }
});

test('the check refuses a run that would prove nothing, and fails for an unsound origin or a stale record', () => {
  const check = fileURLToPath(new URL('./core-formal-probes/origin-soundness.mjs', import.meta.url));
  const directory = mkdtempSync(join(tmpdir(), 'spoonbill-origins-'));
  const run = (...options) => spawnSync(process.execPath, [check, ...options], {encoding: 'utf8'});
  const tableOf = (...texts) => texts.map(text => `origin\t'${text}\tok:Https~'host~null`).join('\n') + '\n';
  const policy = join(directory, 'browser-policy.tsv');
  try {
    assert.equal(run('--everything').status, 2);
    const bare = run('--tables');
    assert.equal(bare.status, 2);
    assert.match(bare.stderr, /--tables without a directory/);
    const missing = run('--tables', directory);
    assert.equal(missing.status, 2);
    assert.match(missing.stderr, /No policy table in /);
    writeFileSync(policy, "origin\t'https://app.example:443\terr:Port\n");
    const empty = run('--tables', directory);
    assert.equal(empty.status, 2);
    assert.match(empty.stderr, /holds no accepted origin/);
    // The records are those of the real file: today `xn--a` alone.
    writeFileSync(policy, tableOf('https://app.example', 'https://xn--a.example'));
    const sound = run('--tables', directory);
    assert.equal(sound.status, 0, sound.stdout + sound.stderr);
    assert.match(sound.stdout, /2 origins that the model accepts; 1 are sent as written by Node .*; 1 are refused for a recorded label; 0 are not sent as written; 0 records excuse no origin/);
    writeFileSync(policy, tableOf('https://app.example', 'https://xn--a.example', 'https://app.example:443'));
    const unsound = run('--tables', directory);
    assert.equal(unsound.status, 1);
    assert.match(unsound.stdout, /NOT SENT AS WRITTEN: https:\/\/app\.example:443 \(engine: https:\/\/app\.example\)/);
    writeFileSync(policy, tableOf('https://app.example'));
    const stale = run('--tables', directory);
    assert.equal(stale.status, 1);
    assert.match(stale.stdout, /A record of origin-exceptions\.json excuses no origin: xn--a/);
  } finally {
    rmSync(directory, {recursive: true, force: true});
  }
});
