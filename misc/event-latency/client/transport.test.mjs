import assert from 'node:assert/strict';
import test from 'node:test';
import { transport, socketQuery, pollQuery, readSocket } from './transport.mjs';

const render = '34b15d4d-a152-44b2-a0db-be6b4b1f0042.9223372036854775807';

test('one rendered page keeps its reference and cursor across socket attempts and polls', () => {
  const page = transport(`{sid:'view',wsr:true,lpw:1000,render:'${render}'}`);
  const sent = [];
  const ws = { send: message => sent.push(message) };
  const first = new URLSearchParams(socketQuery(page));
  assert.equal(first.get('resume'), '1');
  assert.equal(first.get('seen'), '0');
  assert.deepEqual(first.getAll('__spoonbill_render'), [render]);
  assert.equal(readSocket(page, ws, '@0'), null);
  assert.equal(readSocket(page, ws, '1:1:[4,"counter:1"]'), '[4,"counter:1"]');
  assert.equal(page.revision, 1);
  assert.deepEqual(sent, ['@1']);
  const second = new URLSearchParams(socketQuery(page, true));
  assert.equal(second.get('resume'), '2');
  assert.equal(second.get('page'), first.get('page'));
  assert.equal(second.get('seen'), '1');
  assert.deepEqual(second.getAll('__spoonbill_render'), [render]);
  assert.throws(() => readSocket(page, ws, '@0'), /cursor/);
  assert.equal(readSocket(page, ws, '@1'), null);
  assert.throws(() => readSocket(page, ws, '3:1:[9]'), /frame/);
  assert.equal(pollQuery(page, page.id, 1), `?page=${page.id}&seen=1&__spoonbill_render=${render}`);
});

test('historical and BrowserAuth documents keep their existing transport', () => {
  const legacy = transport("{sid:'view'}");
  assert.equal(socketQuery(legacy), '');
  assert.equal(readSocket(legacy, null, '[9]'), '[9]');
  assert.equal(pollQuery(legacy, null, 0), '');
  assert.equal(pollQuery(transport("{sid:'view',lpw:500}"), 'p', 2), '?page=p&seen=2');
  const browser = transport("{sid:'view',auth:true,lpw:500}");
  assert.equal(socketQuery(browser), '');
  assert.equal(socketQuery(browser, true), '?__spoonbill_location=%2F');
  assert.equal(readSocket(browser, null, '[21]'), '[21]');
});
