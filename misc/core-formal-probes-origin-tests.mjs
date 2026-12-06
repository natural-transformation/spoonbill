import assert from 'node:assert/strict';
import test from 'node:test';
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

test('an accepted text that the engine sends as written passes', () => {
  assert.deepEqual(judgeOrigins(['https://app.example', 'http://[::1]:3000'], []), {unsound: [], stale: [], excused: 0});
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
  assert.deepEqual(judgeOrigins(['https://xn--a.example'], records), {unsound: [], stale: ['xn--zz'], excused: 1});
  // A recorded label excuses only an origin that holds it.
  assert.deepEqual(judgeOrigins(['https://app.example:443'], records).unsound,
    [{text: 'https://app.example:443', engine: 'https://app.example'}]);
});

test('the labels of an origin are those of its host, without the scheme and the port', () => {
  assert.deepEqual(labelsOf('https://xn--a.example:8443'), ['xn--a', 'example']);
  assert.deepEqual(labelsOf('http://localhost'), ['localhost']);
});
