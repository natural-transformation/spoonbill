import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import test from 'node:test';

const source = readFileSync(new URL('../modules/spoonbill/src/main/es6/connection-machine.js', import.meta.url), 'utf8');
const {ConnectionType, initialConnection, connectionStep: step, connectionOpened, connectionReady,
  currentTransport, currentSchedule, authenticationPending, nextTransport, socketSenderStep,
  linkUp, noticeShown, pollDelay, headerCount, pollAnswer, reloadWait, transportNote,
  frameKind, afterFrame, reloadStarted, messageSent, repollsAfterMessage, resumes, connectStarts, socketState, outgoingMessage, pollDeadline, RELOAD_WINDOW, MAX_KEPT_REPLIES, MIN_RECONNECT_TIMEOUT, MAX_RECONNECT_TIMEOUT,
  nextHistory, navigationRecovery, historyAccepted, connectReloads, socketFrame} =
  await import('data:text/javascript;base64,' + Buffer.from(source).toString('base64'));

test('transport epochs reject stale closure while preserving the selected transport', () => {
  const first = {}, second = {};
  const initial = initialConnection();
  const opened = step(step(initial, {type: 'install', transport: ConnectionType.WEB_SOCKET, epoch: first}), {type: 'open', epoch: first});
  const replacement = step(opened, {type: 'install', transport: ConnectionType.WEB_SOCKET, epoch: second});
  assert.equal(step(replacement, {type: 'close', epoch: first}), replacement);
  assert.equal(step(replacement, {type: 'ready', epoch: first}), replacement);
  assert.equal(step(replacement, {type: 'claim-recovery', enabled: true, epoch: first}), replacement);
  assert.equal(currentTransport(replacement, first), false);
  assert.equal(currentTransport(replacement, second), true);
  assert.equal(nextTransport(step(replacement, {type: 'close', epoch: second}), false), ConnectionType.WEB_SOCKET);
  assert.equal(initial.epoch, null);
  assert.equal(initial.phase, 'dormant');
});

test('only the current socket can confirm its cursor and start sending the next frame', () => {
  const first = {}, second = {};
  const install = epoch => ({type: 'install', transport: ConnectionType.WEB_SOCKET, epoch, resuming: true});
  const waiting = step(initialConnection(), install(first));
  assert.equal(socketFrame(waiting, '1:1:[4]').action, 'reload');
  assert.equal(socketFrame(waiting, '@0').action, 'sync');
  const synced = step(waiting, {type: 'socket-synced', epoch: first});
  assert.equal(socketFrame(synced, '@0').action, 'reload');
  assert.equal(socketFrame(synced, '1:1:[4]').action, 'apply');
  const opened = step(synced, {type: 'open', epoch: first});
  const applied = afterFrame(opened, true, true).state;
  const paused = step(applied, {type: 'socket-interrupted', epoch: first, location: '/'});
  const replacement = step(paused, install(second));
  for (const type of ['socket-synced', 'socket-interrupted'])
    assert.equal(step(replacement, {type, epoch: first}), replacement);
  assert.equal(socketFrame(replacement, '2:1:[16]').action, 'reload');
  assert.equal(socketFrame(replacement, '@0').action, 'reload');
  assert.equal(socketFrame(replacement, '@1').action, 'sync');
  const resumed = step(replacement, {type: 'socket-synced', epoch: second});
  assert.equal(socketFrame(resumed, '2:1:[16]').action, 'apply');
  assert.equal(resumed.resumeCount, 1);
});

test('a closing socket holds replies before the pause and only a synced socket can send again', () => {
  const epoch = {};
  const install = {type: 'install', transport: ConnectionType.WEB_SOCKET, epoch, resuming: true};
  const synced = step(step(initialConnection(), install), {type: 'socket-synced', epoch});
  const opened = step(synced, {type: 'open', epoch});
  const paused = step(opened, {type: 'socket-interrupted', epoch, location: '/'});
  const waiting = step(paused, {...install, epoch: {}});
  for (const [state, socket, history] of [
    [opened, 'closing', 'unresolved'], [opened, 'closed', 'unresolved'],
    [paused, 'closed', 'missed'], [waiting, 'connecting', 'missed'], [waiting, 'open', 'missed']
  ]) {
    assert.equal(outgoingMessage(state, 'reply', 0, socket), 'keep');
    assert.equal(outgoingMessage(state, 'reply', MAX_KEPT_REPLIES, socket), 'drop');
    assert.equal(outgoingMessage(state, 'other', 0, socket), 'drop');
    assert.equal(outgoingMessage(state, 'history', 0, socket), history);
  }
  for (const kind of ['reply', 'other', 'history'])
    assert.equal(outgoingMessage(opened, kind, 0, 'open'), 'send');
});

test('open and readiness keep their independent notification order', () => {
  for (const order of [['open', 'ready'], ['ready', 'open']]) {
    let state = initialConnection();
    for (const type of order) state = step(state, {type, epoch: null});
    assert.equal(connectionOpened(state), true);
    assert.equal(connectionReady(state), true);
    assert.equal(step(state, {type: 'open', epoch: null}), state);
    assert.equal(step(state, {type: 'ready', epoch: null}), state);
  }
});

test('fallback, backoff and explicit stop remain separate decisions', () => {
  let state = initialConnection();
  assert.equal(nextTransport(state, false), ConnectionType.WEB_SOCKET);
  state = step(state, {type: 'install', transport: ConnectionType.WEB_SOCKET, epoch: {}});
  assert.equal(nextTransport(state, false), ConnectionType.LONG_POLLING);
  assert.equal(nextTransport(state, true), ConnectionType.WEB_SOCKET);
  for (let i = 0; i < 100; i++) state = step(state, {type: 'advance-backoff'});
  assert.equal(state.reconnectDelay, 5000);
  state = step(step(state, {type: 'disconnect', reconnect: false, scheduleEpoch: {}}), {type: 'open', epoch: state.epoch});
  assert.equal(state.reconnectDelay, 200);
  assert.equal(state.reconnect, false);
});

test('only readiness replenishes recovery and successful delivery fences its own epoch', () => {
  const epoch = {};
  const claim = {type: 'claim-recovery', enabled: true, epoch};
  let state = step(initialConnection(), {type: 'install', transport: ConnectionType.WEB_SOCKET, epoch});
  for (let i = 0; i < 10; i++) state = step(state, claim);
  assert.equal(state.recoveryAttempts, 3);
  assert.equal(step(state, claim), state);
  state = step(state, {type: 'ready', epoch});
  assert.equal(state.recoveryAttempts, 0);
  state = step(state, {type: 'authentication-delivered', epoch});
  assert.equal(step(state, claim), state);
  const next = {};
  state = step(state, {type: 'install', transport: ConnectionType.WEB_SOCKET, epoch: next});
  assert.equal(step(state, {...claim, epoch: next}).recoveryAttempts, 1);
});

test('departure and authentication cannot be reopened by unrelated lifecycle events', () => {
  let state = step(initialConnection(), {type: 'hide', scheduleEpoch: {}});
  state = step(state, {type: 'ready', epoch: null});
  assert.equal(state.presence, 'departed');
  assert.equal(step(state, {type: 'interaction', trusted: true, visible: true}), state);
  state = step(state, {type: 'show'});
  state = step(state, {type: 'begin-authentication'});
  assert.equal(authenticationPending(state), true);
  assert.equal(step(state, {type: 'claim-recovery', enabled: true, epoch: null}), state);
  state = step(state, {type: 'install', transport: ConnectionType.WEB_SOCKET, epoch: {}});
  assert.equal(authenticationPending(state), true);
  assert.equal(authenticationPending(step(state, {type: 'finish-authentication', epoch: null})), false);
});

test('a closed socket sender cannot be reopened by its old drain finishing', () => {
  const active = socketSenderStep('idle', 'start');
  assert.equal(active, 'sending');
  assert.equal(socketSenderStep(active, 'start'), active);
  assert.equal(socketSenderStep(active, 'finish'), 'idle');
  const closed = socketSenderStep(active, 'close');
  assert.equal(socketSenderStep(closed, 'finish'), 'closed');
  assert.equal(socketSenderStep(closed, 'start'), 'closed');
});

test('stop and document departure invalidate old schedules without forbidding a later explicit start', () => {
  const initial = initialConnection();
  const stopped = step(initial, {type: 'disconnect', reconnect: false, scheduleEpoch: {}});
  assert.equal(currentSchedule(stopped, initial.scheduleEpoch), false);
  assert.equal(currentSchedule(stopped, stopped.scheduleEpoch), true);
  const departed = step(stopped, {type: 'hide', scheduleEpoch: {}});
  assert.equal(currentSchedule(departed, stopped.scheduleEpoch), false);
  assert.equal(currentSchedule(step(departed, {type: 'show'}), departed.scheduleEpoch), true);
});

const page = '11111111-1111-4111-8111-111111111111';

test('a page keeps one well formed page id for its whole life', () => {
  const initial = initialConnection();
  assert.equal(initial.page, null);
  assert.equal(step(initial, {type: 'page', page: 'not a page'}), initial);
  const named = step(initial, {type: 'page', page: page.toUpperCase()});
  assert.equal(named.page, page);
  assert.equal(step(named, {type: 'page', page: '22222222-2222-4222-8222-222222222222'}), named);
});

test('the cursor counts applied frames, and the DOM revision counts the DOM frames among them', () => {
  let state = initialConnection();
  assert.deepEqual([state.seen, state.dom], [0, 0]);
  state = step(state, {type: 'frame-applied', domFrame: false});
  state = step(state, {type: 'frame-applied', domFrame: true});
  state = step(state, {type: 'frame-applied', domFrame: true});
  assert.deepEqual([state.seen, state.dom], [3, 2]);
});

test('a frame is applied only when both headers name what the page has after it', () => {
  const state = {...initialConnection(), seen: 3, dom: 2};
  assert.equal(pollAnswer(state, 200, '4', '3', 'dom'), 'apply');
  assert.equal(pollAnswer(state, 200, '4', '2', 'other'), 'apply');
  // The page counts itself: a header that differs makes it reload.
  for (const [frame, dom, kind] of [['4', '2', 'dom'], ['4', '3', 'other'], ['5', '3', 'dom'], ['3', '2', 'other'],
    [null, '3', 'dom'], ['4', null, 'dom'], ['04', '3', 'dom'], ['4', '-3', 'dom'], ['4', '3.0', 'dom'],
    ['9007199254740993', '3', 'dom']])
    assert.equal(pollAnswer(state, 200, frame, dom, kind), 'reload', `${frame} ${dom} ${kind}`);
  // A body that is not a frame makes the page reload, whatever the headers say.
  assert.equal(pollAnswer(state, 200, '4', '2', null), 'reload');
});

test('a poll answer is applied, empty, failed or a reason to reload', () => {
  const state = initialConnection();
  assert.equal(pollAnswer(state, 204, null, null, null), 'empty');
  for (const status of [0, 500, 502, 503, 504])
    assert.equal(pollAnswer(state, status, null, null, null), 'failed', String(status));
  for (const status of [400, 404, 410, 302])
    assert.equal(pollAnswer(state, status, '1', '0', 'other'), 'reload', String(status));
});

test('the body of an answer is a DOM frame, another frame, or not a frame', () => {
  assert.equal(frameKind('[4,1,"a"]'), 'dom');
  for (const body of ['["frame"]', '[1]', '[0,"1_2","click",1]', '[]', '{"a":1}', '7'])
    assert.equal(frameKind(body), 'other', body);
  for (const body of ['', 'not json', '[4,', '<html>'])
    assert.equal(frameKind(body), null, body);
});

test('a frame that applied is counted and the next poll goes out; a DOM frame that did not makes the page reload', () => {
  const state = {...initialConnection(), seen: 3, dom: 2};
  const dom = afterFrame(state, true, true);
  assert.equal(dom.next, 'poll');
  assert.deepEqual([dom.state.seen, dom.state.dom], [4, 3]);
  const other = afterFrame(state, true, false);
  assert.deepEqual([other.next, other.state.seen, other.state.dom], ['poll', 4, 2]);
  // Only a DOM patch must apply. Nothing is counted for one that did not.
  assert.deepEqual(afterFrame(state, false, true), {state, next: 'reload'});
  // Another frame that throws (a command, a property read) is delivered once,
  // as on a WebSocket: it is counted, and the next poll goes out.
  const thrown = afterFrame(state, false, false);
  assert.deepEqual([thrown.next, thrown.state.seen, thrown.state.dom], ['poll', 4, 2]);
});

test('failed polls interrupt the link, show the notice from the second one, and back off', () => {
  let state = initialConnection();
  assert.equal(linkUp(state), true);
  assert.equal(pollDelay(state), 0);
  state = step(state, {type: 'poll-failed'});
  assert.deepEqual([linkUp(state), noticeShown(state), pollDelay(state)], [false, false, MIN_RECONNECT_TIMEOUT]);
  state = step(state, {type: 'poll-failed'});
  assert.deepEqual([noticeShown(state), pollDelay(state)], [true, 2 * MIN_RECONNECT_TIMEOUT]);
  for (let i = 0; i < 10; i++) state = step(state, {type: 'poll-failed'});
  assert.equal(pollDelay(state), MAX_RECONNECT_TIMEOUT);
  // Any answer ends the interruption, a 204 too. The counts stay.
  const counted = {...state, seen: 4, dom: 1};
  const answered = step(counted, {type: 'poll-answered'});
  assert.deepEqual([linkUp(answered), noticeShown(answered), answered.seen, answered.dom], [true, false, 4, 1]);
  assert.equal(step(answered, {type: 'poll-answered'}), answered);
});

test('the reload guard allows one reload in its window, and a second one waits for its end', () => {
  assert.equal(reloadWait(null, 1000), 0);
  assert.equal(reloadWait(undefined, 1000), 0);
  assert.equal(reloadWait(Number.NaN, 1000), 0);
  assert.equal(reloadWait(1000, 1000 + RELOAD_WINDOW), 0);
  assert.equal(reloadWait(1000, 1000 + RELOAD_WINDOW - 1), 1);
  assert.equal(reloadWait(1000, 11000), RELOAD_WINDOW - 10000);
  // A clock that went back is not a reason to wait.
  assert.equal(reloadWait(5000, 1000), 0);
});

test('a page that reloads is no transport\'s any more: it sends nothing, reconnects never, and reloads once', () => {
  const epoch = {}, schedule = {};
  const live = step(step(initialConnection(), {type: 'install', transport: ConnectionType.LONG_POLLING, epoch}), {type: 'open', epoch});
  assert.equal(reloadStarted(live), false);
  for (const [wait, phase, notice] of [[0, 'now', false], [12000, 'waiting', true]]) {
    const reloading = step(live, {type: 'reload', wait, scheduleEpoch: schedule});
    assert.equal(reloading.reloading, phase);
    assert.equal(reloadStarted(reloading), true);
    assert.equal(currentTransport(reloading, epoch), false, 'the transport is still current');
    assert.equal(reloading.reconnect, false);
    assert.equal(currentSchedule(reloading, schedule), true);
    // The notice shows while a reload waits for the end of its window.
    assert.equal(noticeShown(reloading), notice);
    // A second word to reload, and a transport installed meanwhile, change nothing.
    assert.equal(step(reloading, {type: 'reload', wait: 0, scheduleEpoch: {}}), reloading);
    assert.equal(step(reloading, {type: 'install', transport: ConnectionType.WEB_SOCKET, epoch: {}}), reloading);
  }
});

test('the note "start with long polling" is written only after a fallback, and ends at a reload of a noted page', () => {
  const epoch = {};
  const fellBack = step(step(initialConnection(), {type: 'install', transport: ConnectionType.WEB_SOCKET, epoch: {}}),
    {type: 'install', transport: ConnectionType.LONG_POLLING, epoch});
  // A document that tried a WebSocket, fell back, and is told to reload before its first frame.
  assert.equal(transportNote(fellBack), 'write');
  // After a frame, or on a WebSocket, nothing is noted.
  assert.equal(transportNote({...fellBack, seen: 1}), 'keep');
  assert.equal(transportNote(step(fellBack, {type: 'install', transport: ConnectionType.WEB_SOCKET, epoch: {}})), 'keep');
  // A page that never tried a WebSocket (ws: false) notes nothing.
  assert.equal(transportNote(step(initialConnection(), {type: 'install', transport: ConnectionType.LONG_POLLING, epoch})), 'keep');
  // A document that started with long polling because of the note, told to reload before its first frame: the note ends.
  const noted = step(step(initialConnection(), {type: 'prefer-long-polling'}), {type: 'install', transport: ConnectionType.LONG_POLLING, epoch});
  assert.equal(transportNote(noted), 'remove');
  assert.equal(transportNote({...noted, seen: 2}), 'keep');
  const preferred = step(initialConnection(), {type: 'prefer-long-polling'});
  assert.equal(nextTransport(preferred, false), ConnectionType.LONG_POLLING);
  assert.equal(nextTransport(initialConnection(), false), ConnectionType.WEB_SOCKET);
  // A transport that opened already stays the selected one.
  const opened = {...initialConnection(), selected: ConnectionType.WEB_SOCKET};
  assert.equal(step(opened, {type: 'prefer-long-polling'}), opened);
});

test('header counts are digits without sign or leading zeros, up to a safe integer', () => {
  assert.equal(headerCount('0'), 0);
  assert.equal(headerCount('42'), 42);
  assert.equal(headerCount('9007199254740991'), 9007199254740991);
  for (const value of [null, undefined, '', '01', '+1', '-1', '1e2', ' 1', '9007199254740992', '99999999999999999'])
    assert.equal(headerCount(value), null, String(value));
});

test('the counts belong to the document: a new transport keeps them, failures too', () => {
  // A new long-polling transport does not prove the link: the notice that
  // shows stays until a poll is answered (the review of PR 39 at f55be0f2).
  const counted = {...initialConnection(), seen: 5, dom: 2, failures: 2, replaced: true};
  const polling = step(counted, {type: 'install', transport: ConnectionType.LONG_POLLING, epoch: {}});
  assert.deepEqual([polling.seen, polling.dom, polling.failures, polling.replaced], [5, 2, 2, false]);
  const socket = step(counted, {type: 'install', transport: ConnectionType.WEB_SOCKET, epoch: {}});
  assert.deepEqual([socket.seen, socket.dom, socket.failures], [5, 2, 2]);
});

test('408 and 429 are failed polls, and a message is sent unless its request failed so', () => {
  const state = initialConnection();
  for (const status of [408, 429])
    assert.equal(pollAnswer(state, status, null, null, null), 'failed', String(status));
  for (const status of [0, 408, 429, 500, 503]) assert.equal(messageSent(status), false, String(status));
  for (const status of [200, 204, 400, 410]) assert.equal(messageSent(status), true, String(status));
});

test('a message that the server took while the link is interrupted replaces the poll, once for each interruption', () => {
  // (failures, replaced, sent) -> poll again at once
  const table = [
    [0, false, true, false],  // the link is up: the poll that waits is sound
    [1, false, true, true],   // the link is back: a poll that hangs or waits out its back-off goes now
    [2, false, true, true],
    [1, true, true, false],   // replaced once already: the new poll waits for its answer
    [1, false, false, false], // the message failed too: the link is still down
    [0, false, false, false]
  ];
  for (const [failures, replaced, sent, repolls] of table)
    assert.equal(repollsAfterMessage({...initialConnection(), failures, replaced}, sent), repolls,
      String([failures, replaced, sent]));
  // The mark: set by the replacement, and gone at the next failed poll, at an answer, and with a new transport.
  const interrupted = step(initialConnection(), {type: 'poll-failed'});
  const replaced = step(interrupted, {type: 'poll-replaced'});
  assert.equal(replaced.replaced, true);
  assert.equal(step(replaced, {type: 'poll-failed'}).replaced, false);
  // A message that failed counts for the notice, and leaves the mark: the poll that waits has not failed.
  const messageFailed = step(replaced, {type: 'message-failed'});
  assert.deepEqual([messageFailed.failures, messageFailed.replaced], [replaced.failures + 1, true]);
  assert.deepEqual([step(replaced, {type: 'poll-answered'}).replaced, step(replaced, {type: 'poll-answered'}).failures], [false, 0]);
  assert.equal(step(replaced, {type: 'install', transport: ConnectionType.LONG_POLLING, epoch: {}}).replaced, false);
  // An answer on a sound link is the same state.
  const sound = initialConnection();
  assert.equal(step(sound, {type: 'poll-answered'}), sound);
});

test('a disconnect pauses long polling at its location, and only a connect() at that location resumes', () => {
  // The review of PR 39 at f55be0f2, finding 2.
  const polling = step(initialConnection(), {type: 'install', transport: ConnectionType.LONG_POLLING, epoch: {}});
  assert.equal(resumes(polling, '/orders/1'), true, 'not paused: nothing to reconcile');
  const paused = step(polling, {type: 'disconnect', reconnect: false, scheduleEpoch: {}, location: '/orders/1'});
  assert.deepEqual([paused.paused, paused.pausedAt], [true, '/orders/1']);
  assert.equal(resumes(paused, '/orders/1'), true);
  assert.equal(resumes(paused, '/orders/0'), false, 'the URL changed while paused: reload');
  const resumed = step(paused, {type: 'install', transport: ConnectionType.LONG_POLLING, epoch: {}});
  assert.deepEqual([resumed.paused, resumed.pausedAt], [false, null]);
  // A WebSocket is not paused: its close ends it.
  const socket = step(initialConnection(), {type: 'install', transport: ConnectionType.WEB_SOCKET, epoch: {}});
  assert.equal(step(socket, {type: 'disconnect', reconnect: false, scheduleEpoch: {}, location: '/x'}).paused, false);
});

test('a second disconnect keeps the URL of the pause, and a disconnect before any transport pauses nothing', () => {
  // The review of PR 39 at 628bbd99, findings 1.1 and 1.4.
  const polling = step(initialConnection(), {type: 'install', transport: ConnectionType.LONG_POLLING, epoch: {}});
  const paused = step(polling, {type: 'disconnect', reconnect: false, scheduleEpoch: {}, location: '/orders/1'});
  const again = step(paused, {type: 'disconnect', reconnect: true, scheduleEpoch: {}, location: '/orders/0'});
  assert.deepEqual([again.paused, again.pausedAt, again.reconnect], [true, '/orders/1', true]);
  assert.equal(resumes(again, '/orders/0'), false);
  // Before the first transport is installed the machine names long polling, but nothing is paused.
  const dormant = step(initialConnection(), {type: 'disconnect', reconnect: false, scheduleEpoch: {}, location: '/orders/1'});
  assert.deepEqual([dormant.paused, dormant.pausedAt], [false, null]);
  assert.equal(resumes(dormant, '/orders/0'), true);
});

test('a connect() asks to be connected, also when it starts nothing, and long polling grows no back-off', () => {
  // The review of PR 39 at 628bbd99, findings 1.3 and 1.5.
  const off = step(initialConnection(), {type: 'disconnect', reconnect: false, scheduleEpoch: {}});
  assert.equal(step(off, {type: 'connect'}).reconnect, true);
  assert.equal(connectStarts(false, 'closing'), false, 'a socket that is closing ends its close lifecycle first');
  const polling = {...initialConnection(), selected: ConnectionType.LONG_POLLING};
  assert.equal(step(polling, {type: 'advance-backoff'}), polling);
  const socket = {...initialConnection(), selected: ConnectionType.WEB_SOCKET};
  assert.equal(step(socket, {type: 'advance-backoff'}).reconnectDelay, 2 * MIN_RECONNECT_TIMEOUT);
});

test('an answered poll resets the reconnect back-off', () => {
  // The review of PR 39 at f55be0f2: a page that keeps its bridge has no open
  // event, which resets it on a WebSocket.
  const grown = {...initialConnection(), reconnectDelay: 3200, failures: 1};
  assert.equal(step(grown, {type: 'poll-answered'}).reconnectDelay, MIN_RECONNECT_TIMEOUT);
  const sound = initialConnection();
  assert.equal(step(sound, {type: 'poll-answered'}), sound);
});

test('a connect() starts nothing while an attempt is pending or a socket is connecting or open', () => {
  // (attempt pending, socket) -> connect() starts an attempt. The review of PR 39 at f55be0f2, finding 3.
  const table = [
    [false, 'none', true], [false, 'closed', true],
    [true, 'none', false], [false, 'connecting', false], [false, 'open', false], [true, 'open', false]
  ];
  for (const [pending, socket, starts] of table)
    assert.equal(connectStarts(pending, socket), starts, String([pending, socket]));
});

test('a socket that reports CLOSED is closing while its close handler runs', () => {
  // The review of PR 39 at 17fd8ee0, finding 1: the close handler waits for
  // the last frame to decode, and a connect() then installed a second socket.
  // (the close handler runs, readyState) -> the socket for connectStarts.
  const table = [
    [false, 0, 'connecting'], [false, 1, 'open'], [false, 2, 'closing'], [true, 2, 'closing'],
    [true, 3, 'closing'], [false, 3, 'closed']
  ];
  for (const [closing, readyState, expected] of table)
    assert.equal(socketState({...initialConnection(), closing}, readyState), expected, String([closing, readyState]));
  // The close handler of the current socket starts the mark, and its close ends it.
  const epoch = {};
  const socket = step({...initialConnection(), phase: 'ready'}, {type: 'install', transport: ConnectionType.WEB_SOCKET, epoch});
  const closing = step(socket, {type: 'close-started', epoch});
  assert.equal(closing.closing, true);
  assert.equal(step(socket, {type: 'close-started', epoch: {}}), socket, 'a stale socket marks nothing');
  assert.deepEqual([step(closing, {type: 'close', epoch}).closing, step(closing, {type: 'close', epoch}).phase], [false, 'dormant']);
  // A new transport or a restored page (pageshow) ends it too.
  assert.equal(step(closing, {type: 'install', transport: ConnectionType.WEB_SOCKET, epoch: {}}).closing, false);
  assert.equal(step(closing, {type: 'reset-lifecycle'}).closing, false);
});

test('a paused page keeps a reply, misses a navigation and drops a user event', () => {
  // The review of PR 39 at 17fd8ee0, findings 2 and 3.
  const polling = step(initialConnection(), {type: 'install', transport: ConnectionType.LONG_POLLING, epoch: {}});
  for (const kind of ['reply', 'other'])
    assert.equal(outgoingMessage(polling, kind, 0), 'send', kind);
  // A history message is posted alone (the history-ordering fix).
  assert.equal(outgoingMessage(polling, 'history', 0), 'post');
  const paused = step(polling, {type: 'disconnect', reconnect: false, scheduleEpoch: {}, location: '/orders/0'});
  assert.equal(outgoingMessage(paused, 'reply', 0), 'keep');
  assert.equal(outgoingMessage(paused, 'reply', MAX_KEPT_REPLIES), 'drop', 'the kept replies are bounded');
  assert.equal(outgoingMessage(paused, 'history', 0), 'missed');
  assert.equal(outgoingMessage(paused, 'other', 0), 'drop');
  // An application's popstate listener paused the page at the destination of
  // Back: the URL fits, but the server missed the navigation.
  assert.equal(resumes(paused, '/orders/0'), true);
  const missed = step(paused, {type: 'navigation-missed'});
  assert.equal(resumes(missed, '/orders/0'), false);
  // A second disconnect keeps the mark; a new transport ends the pause and the mark.
  assert.equal(resumes(step(missed, {type: 'disconnect', reconnect: true, scheduleEpoch: {}, location: '/orders/0'}), '/orders/0'), false);
  const resumed = step(missed, {type: 'install', transport: ConnectionType.LONG_POLLING, epoch: {}});
  assert.deepEqual([resumed.paused, resumed.missedNavigation], [false, false]);
  // Not paused: nothing is missed.
  assert.equal(step(polling, {type: 'navigation-missed'}), polling);
});

test('a disconnect ends a long-polling transport, and a WebSocket waits for its close', () => {
  const epoch = {};
  const polling = step({...initialConnection(), seen: 3, dom: 1}, {type: 'install', transport: ConnectionType.LONG_POLLING, epoch});
  const off = step(polling, {type: 'disconnect', reconnect: false, scheduleEpoch: {}});
  assert.equal(currentTransport(off, epoch), false, 'nothing of it is current any more');
  assert.deepEqual([off.seen, off.dom, off.page], [polling.seen, polling.dom, polling.page], 'the page keeps its counts');
  const socket = step(initialConnection(), {type: 'install', transport: ConnectionType.WEB_SOCKET, epoch});
  assert.equal(currentTransport(step(socket, {type: 'disconnect', reconnect: false, scheduleEpoch: {}}), epoch), true);
});

test('the deadline of a poll is its wait and a margin, below twice the wait, and a sound timer', () => {
  assert.equal(pollDeadline(15000), 20000);
  // A short idle timeout: the wait is half of it, and the deadline stays below the idle timeout.
  assert.equal(pollDeadline(3000), 4500);
  assert.equal(pollDeadline(undefined), pollDeadline(15000));
  assert.equal(pollDeadline(Number.NaN), pollDeadline(15000));
  assert.ok(pollDeadline(1e12) <= 2147483647);
});

test('a history message of long polling is posted alone, and the next one waits for its answer', () => {
  // The history-ordering fix: two POSTs can arrive in either order, so Back
  // then Forward would reach the view in the wrong order.
  const polling = step(initialConnection(), {type: 'install', transport: ConnectionType.LONG_POLLING, epoch: {}});
  assert.equal(outgoingMessage(polling, 'history', 0), 'post');
  const posted = step(polling, {type: 'history-posted'});
  assert.equal(outgoingMessage(posted, 'history', 0), 'queue');
  // Replies, heartbeats and user events do not wait for it.
  for (const kind of ['reply', 'other']) assert.equal(outgoingMessage(posted, kind, 0), 'send', kind);
  assert.equal(outgoingMessage(step(posted, {type: 'history-answered'}), 'history', 0), 'post');
  // The POST belongs to the page: a pause and the transport that resumes it keep it.
  const paused = step(posted, {type: 'disconnect', reconnect: false, scheduleEpoch: {}, location: '/orders/0'});
  assert.equal(paused.historyPosted, true);
  const resumed = step(paused, {type: 'install', transport: ConnectionType.LONG_POLLING, epoch: {}});
  assert.equal(outgoingMessage(resumed, 'history', 0), 'queue');
  // On a WebSocket the messages arrive in order: nothing waits.
  const socket = step(initialConnection(), {type: 'install', transport: ConnectionType.WEB_SOCKET, epoch: {}});
  assert.equal(outgoingMessage(step(socket, {type: 'history-posted'}), 'history', 0), 'send');
});

test('a history message that waited is posted after a taken one, missed while paused, and dropped after a failure', () => {
  const polling = step(initialConnection(), {type: 'install', transport: ConnectionType.LONG_POLLING, epoch: {}});
  assert.equal(nextHistory(polling, true), 'post');
  // After a failure the page recovers, and the messages after it go with it.
  assert.equal(nextHistory(polling, false), 'drop');
  const paused = step(polling, {type: 'disconnect', reconnect: false, scheduleEpoch: {}, location: '/orders/0'});
  assert.equal(nextHistory(paused, true), 'missed');
  assert.equal(nextHistory(paused, false), 'drop');
  assert.equal(nextHistory(step(polling, {type: 'reload', wait: 0, scheduleEpoch: {}}), true), 'drop');
});

test('an unresolved navigation reloads the page, or waits until a paused page resumes', () => {
  const polling = step(initialConnection(), {type: 'install', transport: ConnectionType.LONG_POLLING, epoch: {}});
  assert.equal(navigationRecovery(polling), 'reload');
  const paused = step(polling, {type: 'disconnect', reconnect: false, scheduleEpoch: {}, location: '/orders/0'});
  assert.equal(navigationRecovery(paused), 'defer');
  // The paused page notes a missed navigation, so connect() reloads it, also at the URL of the pause.
  assert.equal(resumes(step(paused, {type: 'navigation-missed'}), '/orders/0'), false);
  const socket = step(initialConnection(), {type: 'install', transport: ConnectionType.WEB_SOCKET, epoch: {}});
  assert.equal(navigationRecovery(socket), 'reload');
});

test('a view that went away while a navigation waited makes the next connect() reload the page', () => {
  // The re-review of 2026-11-24: a socket closed while Back waited, and the
  // fresh view of the reconnect took a click on the display that the user left.
  const socket = step(initialConnection(), {type: 'install', transport: ConnectionType.WEB_SOCKET, epoch: {}});
  assert.equal(connectReloads(socket), false);
  const unresolved = step(socket, {type: 'navigation-unresolved'});
  assert.equal(connectReloads(unresolved), true);
  // It stays so: a later transport does not resolve the navigation.
  assert.equal(connectReloads(step(unresolved, {type: 'install', transport: ConnectionType.LONG_POLLING, epoch: {}})), true);
});

test('a navigation that a page cannot resolve after its user disconnected it waits for connect()', () => {
  // The third review of 2026-11-24: Spoonbill.disconnect() on a WebSocket
  // whose close took longer than the deadline of a navigation, and the
  // deadline reloaded the page although the user had disconnected it.
  const socket = step(initialConnection(), {type: 'install', transport: ConnectionType.WEB_SOCKET, epoch: {}});
  const disconnected = step(socket, {type: 'disconnect', reconnect: false, scheduleEpoch: {}, location: '/orders/0'});
  assert.equal(navigationRecovery(disconnected), 'hold');
  // connect() reloads it.
  assert.equal(connectReloads(step(disconnected, {type: 'navigation-unresolved'})), true);
  // A disconnect that connects again at once, and a socket that is lost, still reload now.
  assert.equal(navigationRecovery(step(socket, {type: 'disconnect', reconnect: true, scheduleEpoch: {}, location: '/orders/0'})), 'reload');
  assert.equal(navigationRecovery(socket), 'reload');
});

test('only a 200 accepts a history POST', () => {
  // The review of 2026-11-24, finding 4: 410 means that no view could take it,
  // and 400 or 403 that the view refused it.
  assert.equal(historyAccepted(200), true);
  for (const status of [0, 204, 400, 403, 408, 410, 429, 500, 503])
    assert.equal(historyAccepted(status), false, String(status));
});

test('a paused long-polling page that resumes counts a resume; a transport that connect() replaces does not', () => {
  // The review of 2026-11-24, finding 5: only a pause gives a navigation more time.
  const polling = step(initialConnection(), {type: 'install', transport: ConnectionType.LONG_POLLING, epoch: {}});
  assert.equal(polling.resumeCount, 0);
  const replaced = step(polling, {type: 'install', transport: ConnectionType.LONG_POLLING, epoch: {}});
  assert.equal(replaced.resumeCount, 0);
  const paused = step(replaced, {type: 'disconnect', reconnect: false, scheduleEpoch: {}, location: '/orders/0'});
  assert.equal(step(paused, {type: 'install', transport: ConnectionType.LONG_POLLING, epoch: {}}).resumeCount, 1);
});
