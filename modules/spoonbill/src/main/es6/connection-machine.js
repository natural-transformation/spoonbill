/** @enum {number} */
export const ConnectionType = {WEB_SOCKET: 0, LONG_POLLING: 1};
export const MIN_RECONNECT_TIMEOUT = 200;
export const MAX_RECONNECT_TIMEOUT = 5000;
const MAX_RECOVERY_ATTEMPTS = 3;
// Cancelling input can interrupt the close handshake even on a rolling restart.
const ABRUPT_HANDOFF_WINDOW = 3000;
/** The replies to requests of the server that a paused page keeps, at most. */
export const MAX_KEPT_REPLIES = 128;
/** One automatic reload per window for unguarded pages and refused managed guards. */
export const RELOAD_WINDOW = 30000;
const PAGE_PATTERN = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;
const COUNT_PATTERN = /^(0|[1-9][0-9]{0,15})$/;

/** Pure lifecycle data. Epochs are opaque identities supplied by the transport. */
export function initialConnection() {
  return {
    phase: 'dormant',
    // The document outlives each socket and its guarded view.
    wasReady: false,
    transport: ConnectionType.LONG_POLLING,
    selected: null,
    epoch: null,
    scheduleEpoch: null,
    reconnect: true,
    presence: 'active',
    authentication: null,
    deliveredEpoch: null,
    recoveryAttempts: 0,
    // A confirmed guarded document can outlive its remote host. Only a
    // fresh application readiness event replenishes the retry budget.
    guardRetry: null,
    reconnectDelay: MIN_RECONNECT_TIMEOUT,
    // The close handler of the WebSocket has started and has not ended: it
    // waits for the last frame to decode before it tears the bridge down.
    closing: false,
    // Resumable transports. The page id names this document for its whole
    // life; `seen` is the last frame that it applied, `dom` the DOM frames among
    // them, and `failures` the polls that failed in a row.
    page: null,
    seen: 0,
    dom: 0,
    failures: 0,
    // A message that the server took has replaced the poll of this
    // interruption. Only once: the poll that it started waits for its answer.
    replaced: false,
    // Long polling paused by Spoonbill.disconnect(): no transport is current,
    // and `pausedAt` is the URL of the page then. A connect() at another URL
    // reloads the page, since the server never heard of that navigation.
    paused: false,
    pausedAt: null,
    // A history message that the page could not send while it was paused: the
    // server missed a navigation, so a connect() reloads the page even at the
    // URL of the pause. An application's popstate listener can pause the page
    // after the URL has changed (the review of PR 39 at 17fd8ee0, finding 2).
    missedNavigation: false,
    // A history message of long polling is posted and has no answer yet. The
    // next one waits for that answer, so the view takes them in the order of
    // the page. The POST belongs to the page, not to its transport: its
    // answer counts also after a pause.
    historyPosted: false,
    // How many times the page resumed after a pause: a navigation that waits
    // for its confirmation gets more time once, after a resume.
    resumeCount: 0,
    // A view went away while a navigation of the document waited for its
    // confirmation: the page reloads instead of connecting again.
    navigationUnresolved: false,
    // A rate-limited framework reload has started: 'now', or 'waiting'
    // for the end of the reload window. From then on no transport is current.
    reloading: null,
    // For the note "start with long polling": this document tried a WebSocket,
    // or it started with long polling because of the note.
    triedWebSocket: false,
    socketAttempt: 0,
    // Each resumable socket waits for its own cursor echo. The bridge and
    // cursor outlive the socket, including the pause between attempts.
    socketSync: null,
    fromNote: false
  };
}

export const connectionOpened = state => state.phase === 'opened' || state.phase === 'ready';
export const connectionReady = state => state.phase === 'ready' || state.phase === 'ready-before-open';
export const currentTransport = (state, epoch) => state.epoch === epoch;
export const resumingSocket = state => state.socketSync !== null;
export const currentSchedule = (state, epoch) => state.scheduleEpoch === epoch;
export const authenticationPending = state => state.authentication !== null;
/** No poll failed since the last answer. */
export const linkUp = state => state.failures === 0;
/** The connection-lost notice shows from the second failed poll in a row, and while a reload waits. */
export const noticeShown = state => state.failures >= 2 || state.reloading === 'waiting';
/** A framework reload has started; a page reloads once. */
export const reloadStarted = state => state.reloading !== null;
/** The wait before the next poll: none after an answer, the reconnect back-off after failures. */
export const pollDelay = state => state.failures === 0 ? 0 :
  Math.min(MIN_RECONNECT_TIMEOUT * 2 ** (state.failures - 1), MAX_RECONNECT_TIMEOUT);

/** A count in a response header: digits without sign or leading zeros, at most a safe integer. */
export function headerCount(value) {
  if (typeof value !== 'string' || !COUNT_PATTERN.test(value)) return null;
  const count = Number(value);
  return Number.isSafeInteger(count) ? count : null;
}

/** The body of an answer: a DOM frame ('dom'), another frame ('other'), or no frame at all (null). */
export function frameKind(body) {
  try {
    const frame = JSON.parse(body);
    return Array.isArray(frame) && frame[0] === 4 ? 'dom' : 'other';
  } catch (_) {
    return null;
  }
}

/**
 * What the long-polling transport does with an answer to its poll. A `200` is
 * applied only when its body is a frame (`kind`, from `frameKind`), it is frame
 * `seen + 1`, and it names the DOM revision that the page has after it: its own
 * count, plus one for a DOM frame. Anything else that is not a failure or `204`
 * makes the page reload.
 */
export function pollAnswer(state, status, frameHeader, domHeader, kind) {
  if (status === 204) return 'empty';
  if (requestFailed(status)) return 'failed';
  if (status !== 200 || kind === null) return 'reload';
  const frame = headerCount(frameHeader), dom = headerCount(domHeader);
  if (frame === null || dom === null) return 'reload';
  if (frame !== state.seen + 1 || dom !== state.dom + (kind === 'dom' ? 1 : 0)) return 'reload';
  return 'apply';
}

/** A resumed socket first echoes the cursor. Every following frame carries
 * the next sequence number and the DOM revision after application. Keep the
 * body as text so the bridge sees the original JSON, including number spellings.
 */
export function socketFrame(state, data) {
  if (state.socketSync === 'waiting')
    return data === '@' + state.seen ? {action: 'sync'} : {action: 'reload'};
  if (state.socketSync !== 'synced') return {action: 'reload'};
  const first = data.indexOf(':'), second = data.indexOf(':', first + 1);
  if (first < 1 || second <= first + 1) return {action: 'reload'};
  const body = data.slice(second + 1);
  const kind = frameKind(body);
  if (!body.startsWith('[') || pollAnswer(state, 200, data.slice(0, first), data.slice(first + 1, second), kind) !== 'apply')
    return {action: 'reload'};
  return {action: 'apply', body, domFrame: kind === 'dom'};
}

/**
 * A request that did not reach the server, or that it asks to repeat later:
 * no answer (status 0), a `5xx`, `408` and `429`. A poll so answered fails and
 * is sent again after the back-off; it does not reload the page.
 */
function requestFailed(status) {
  return status === 0 || status === 408 || status === 429 || (status >= 500 && status < 600);
}

/** Whether the server took a message, by the status of its request. */
export const messageSent = status => !requestFailed(status);

/**
 * Whether the view took a history message, by the status of its POST: only a
 * `200` says so. A `410` means that no view could take it, and a `400` or
 * `403` that the view refused it (the code review of 2026-11-24, finding 4).
 */
export const historyAccepted = status => status === 200;

/**
 * A message that the server took while the link is interrupted: the link is
 * back, so a poll that hangs on the broken link or waits out its back-off is
 * replaced at once. Once for each interruption: the poll that this started is
 * left alone until it is answered or fails, else every taken heartbeat would
 * abort it and a quiet poll would never reach its `204`. Added after the
 * second review of PR 42, and made once-only after the review at `82baf17a`.
 */
export const repollsAfterMessage = (state, sent) => sent && !linkUp(state) && !state.replaced;

/**
 * A connect() goes on with the transport of a page, which is not paused, or
 * that was paused at the URL that it shows now and missed no navigation.
 * Otherwise the user navigated while it was paused, the server never heard of
 * it, and the page reloads.
 */
export const resumes = (state, location) =>
  !state.paused || (state.pausedAt === location && !state.missedNavigation);

/**
 * What becomes of a message of the bridge: 'send' it, on long polling 'post' a
 * history message or let it wait in the 'queue', or, while paused, 'keep'
 * a reply for the transport that resumes the page, note a 'missed' or
 * 'unresolved' navigation, or 'drop' it. The server
 * waits for a reply until its RPC timeout, so a short pause must not lose one
 * (the review of PR 39 at 17fd8ee0, finding 3); a user event is dropped as
 * before. `kind` is 'reply', 'history' or 'other' (messageKind of the bridge
 * machine), `kept` the number of replies already kept and `socket` the
 * observed socket state (socketState), or 'none' without a socket.
 */
export function outgoingMessage(state, kind, kept, socket) {
  // An RPC can finish after the socket starts closing but before the last
  // frame finishes decoding and the close handler pauses the bridge.
  const unavailable = resumingSocket(state) && (socket !== 'open' || state.socketSync !== 'synced');
  if (!state.paused && !unavailable) {
    // On long polling every message is a POST of its own, and two of them can
    // arrive in either order. A history message is posted only when the one
    // before it has its answer ('post'); until then it waits ('queue'). So the
    // view takes Back and Forward in the order of the page.
    if (kind === 'history' && state.transport === ConnectionType.LONG_POLLING)
      return state.historyPosted ? 'queue' : 'post';
    return 'send';
  }
  if (kind === 'reply') return kept < MAX_KEPT_REPLIES ? 'keep' : 'drop';
  if (kind !== 'history') return 'drop';
  // Before the pause, connect() must reload. Once paused, connect() may
  // already have run, so the scheduled attempt and its echo check resumes().
  return state.paused ? 'missed' : 'unresolved';
}

/**
 * What becomes of the history message that waited for the answer to the one
 * before it. After a POST that the server took it is posted ('post'), or, on
 * a page that is paused meanwhile, its navigation is missed ('missed':
 * connect() reloads). After a POST that failed the page recovers, and every
 * message that waited goes with it ('drop'); so does one of a page that
 * reloads.
 */
export function nextHistory(state, sent) {
  if (!sent || state.reloading !== null) return 'drop';
  return state.paused ? 'missed' : 'post';
}

/**
 * A navigation of the page is unresolved: its history message failed, or its
 * confirmation did not come in time. The page reloads at the URL that it
 * shows ('reload'). A paused page waits until it resumes ('defer'): it notes
 * a missed navigation, so connect() reloads it then. So does a page whose
 * user disconnected it without a reconnect, whose socket may still be
 * closing ('hold'): it notes the navigation as unresolved (connectReloads).
 * A socket that is lost, or a disconnect that connects again, reloads now
 * (the third review of 2026-11-24).
 */
export const navigationRecovery = state => state.paused ? 'defer' : !state.reconnect ? 'hold' : 'reload';

/**
 * Whether a connect() reloads the page instead of connecting: a view went
 * away while a navigation of the document waited for its confirmation. A new
 * view would render the state that the server has, under the URL that the
 * user chose, which may be the route that the user left; the page reloads
 * at its URL instead (the re-review of 2026-11-24).
 */
export const connectReloads = state => state.navigationUnresolved;

/**
 * The socket of a WebSocket transport for connectStarts, by its readyState
 * (0 to 3). A socket that reports CLOSED while its close handler runs is
 * still closing: the handler waits for the last frame to decode, and tears the
 * bridge down after that. A second socket before then kept the old bridge (the
 * review of PR 39 at 17fd8ee0, finding 1). A socket that closed without a
 * close event, as in the back/forward cache, is closed.
 */
export function socketState(state, readyState) {
  switch (readyState) {
    case 0: return 'connecting';
    case 1: return 'open';
    case 2: return 'closing';
    default: return state.closing ? 'closing' : 'closed';
  }
}

/**
 * A connect() starts an attempt only when none is pending and no socket is
 * connecting, open or closing: a second socket would get a view of its own,
 * whose listeners the bridge of the first would take as well. A socket that
 * is closing ends its close lifecycle first, and the connect() step has asked
 * for the reconnect after it. `socket` is 'none', 'connecting', 'open',
 * 'closing' or 'closed' (socketState).
 */
export const connectStarts = (attemptPending, socket) =>
  !attemptPending && socket !== 'connecting' && socket !== 'open' && socket !== 'closing';

/**
 * The deadline of a poll in milliseconds: the poll wait that the page
 * configuration names (`lpw`), plus a margin of at most five seconds and at
 * most half the wait. The server bounds the wait to half the idle timeout, so
 * the deadline stays below the idle timeout, and below what a timer can hold.
 */
export function pollDeadline(wait) {
  const lpw = Number.isFinite(wait) && wait > 0 ? wait : 15000;
  return Math.min(lpw + Math.min(5000, Math.floor(lpw / 2)), 2147483647);
}

/**
 * After the transport handed a frame to the bridge. Only a DOM patch must
 * apply: one that did not makes the page reload, and nothing is counted. Every
 * other frame is delivered once, also one that threw in the bridge (a command
 * whose result cannot be sent, a property of an element that is gone), as on a
 * WebSocket: it is counted and the next poll goes out. Decided by the user on
 * 2026-11-22, after the review of PR 42.
 */
export function afterFrame(state, applied, domFrame) {
  return applied || !domFrame ?
    {state: connectionStep(state, {type: 'frame-applied', domFrame}), next: 'poll'} : {state, next: 'reload'};
}

/**
 * The wait before a rate-limited framework reload: none for the first
 * one in a window, the rest of the window for a second one. `last` is the time
 * of the last such reload in this tab, or null.
 */
export function reloadWait(last, now) {
  if (typeof last !== 'number' || !Number.isFinite(last) || now < last || now - last >= RELOAD_WINDOW) return 0;
  return RELOAD_WINDOW - (now - last);
}

/**
 * What a long-polling page that is told to reload does with the note "start
 * with long polling". A document that tried a WebSocket, fell back, and applied
 * no frame may have lost its fresh-page record to a socket that a proxy broke:
 * it writes the note ('write'). A document that started with long polling
 * because of the note and applied no frame takes it away ('remove'), so that
 * the next one tries a WebSocket again: that ends the loop on a network where
 * long polling is what fails. Anything else keeps it. Decided by the user on
 * 2026-11-22, after the review of PR 42.
 */
export function transportNote(state) {
  if (state.transport !== ConnectionType.LONG_POLLING || state.seen !== 0) return 'keep';
  if (state.fromNote) return 'remove';
  return state.triedWebSocket ? 'write' : 'keep';
}

export function nextTransport(state, guarded) {
  if (state.selected !== null) return state.selected;
  if (state.transport === ConnectionType.WEB_SOCKET)
    return guarded ? ConnectionType.WEB_SOCKET : ConnectionType.LONG_POLLING;
  return ConnectionType.WEB_SOCKET;
}

/** Per-socket drain ownership; queued message/callback handles stay outside. */
export function socketSenderStep(phase, event) {
  if (event === 'close') return 'closed';
  if (phase === 'idle' && event === 'start') return 'sending';
  if (phase === 'sending' && event === 'finish') return 'idle';
  return phase;
}

/** No transport handles, timers, callbacks, clock reads or asynchronous work. */
export function connectionStep(state, event) {
  switch (event.type) {
    case 'clear-delivery':
      return {...state, deliveredEpoch: null};
    case 'socket-attempt':
      return {...state, socketAttempt: state.socketAttempt + 1};
    case 'socket-interrupted':
      // Only a bridge that already opened can survive a socket break.
      if (!currentTransport(state, event.epoch) || !resumingSocket(state) || !connectionOpened(state)) return state;
      return {...state, epoch: null, socketSync: 'interrupted', closing: false, paused: true,
        pausedAt: state.paused ? state.pausedAt : event.location};
    case 'socket-synced':
      if (!currentTransport(state, event.epoch) || state.socketSync !== 'waiting') return state;
      return {...state, socketSync: 'synced', paused: false, pausedAt: null, reconnectDelay: MIN_RECONNECT_TIMEOUT,
        resumeCount: state.paused ? state.resumeCount + 1 : state.resumeCount};
    case 'install':
      // A page that reloads takes no new transport.
      if (state.reloading !== null) return state;
      // The page id and the counts belong to the document: a second transport
      // of it, after a connect(), goes on from the frame that it has applied.
      // A new long-polling transport keeps the failures as well: it does not
      // prove the link, so the notice that shows stays until an answer (the
      // review of PR 39 at f55be0f2).
      return event.transport === ConnectionType.LONG_POLLING ?
        {...state, transport: event.transport, epoch: event.epoch, replaced: false, paused: false, pausedAt: null,
          socketSync: null, missedNavigation: false, closing: false, resumeCount: state.paused ? state.resumeCount + 1 : state.resumeCount} :
        {...state, transport: event.transport, epoch: event.epoch, deliveredEpoch: null, triedWebSocket: true,
          paused: Boolean(event.resuming && state.paused), pausedAt: event.resuming ? state.pausedAt : null,
          socketSync: event.resuming ? 'waiting' : null, missedNavigation: false, closing: false};
    case 'open':
      if (!currentTransport(state, event.epoch) || connectionOpened(state)) return state;
      return {...state, phase: connectionReady(state) ? 'ready' : 'opened',
        reconnectDelay: MIN_RECONNECT_TIMEOUT, selected: state.transport};
    case 'ready':
      if (!currentTransport(state, event.epoch) || connectionReady(state)) return state;
      return {...state, wasReady: true, phase: connectionOpened(state) ? 'ready' : 'ready-before-open',
        guardRetry: event.guardRetry > 0 ? {remaining: event.guardRetry, until: null, delay: MIN_RECONNECT_TIMEOUT, epoch: null} : null,
        recoveryAttempts: 0, presence: state.presence === 'departed' ? 'departed' : 'active'};
    case 'guard-refused': {
      const retry = state.guardRetry;
      if (!retry || retry.until === null || state.phase !== 'opened' || !state.reconnect ||
          state.transport !== ConnectionType.WEB_SOCKET || state.presence !== 'active' ||
          authenticationPending(state) || state.reloading !== null || retry.epoch === state.epoch) return state;
      // The physical socket opens successfully even while the old owner
      // is retiring. Keep this backoff across opens, separate from outages.
      // An outage or a slow handshake already spent part of this window.
      // Bound scheduled waits as well, even if the clock goes backwards.
      const remaining = Math.min(retry.remaining, retry.until - event.now);
      if (!(remaining > 0)) return state;
      const delay = Math.min(retry.delay, remaining);
      return {...state, reconnectDelay: delay, guardRetry: {remaining: remaining - delay, until: retry.until,
        delay: Math.min(MAX_RECONNECT_TIMEOUT, retry.delay * 2), epoch: state.epoch}};
    }
    case 'close-started':
      return currentTransport(state, event.epoch) ? {...state, closing: true} : state;
    case 'close': {
      if (!currentTransport(state, event.epoch)) return state;
      // Only the loss of a ready socket starts the window. A refusal
      // or a failed connection attempt must never extend it.
      const closed = {...state, phase: 'dormant', socketSync: null, closing: false};
      const retry = state.guardRetry;
      if (!retry || !connectionReady(state)) return closed;
      const remaining = event.clean ? retry.remaining : Math.min(retry.remaining, ABRUPT_HANDOFF_WINDOW);
      return {...closed, guardRetry: {...retry, remaining, until: event.now + remaining}};
    }
    case 'disconnect':
      // Long polling has no socket whose close ends it: the disconnect ends
      // its transport here, so nothing of it is current any more, and it
      // sends and polls nothing. The page keeps its counts, and a later
      // connect() goes on with them. A WebSocket waits for its close event.
      // Only an installed long-polling transport is paused; before the first
      // transport the machine names long polling, but there is nothing to
      // pause. A page that is paused already keeps the URL of its pause: a
      // second disconnect must not take the URL of a navigation since (the
      // review of PR 39 at 628bbd99).
      return state.transport === ConnectionType.LONG_POLLING && (state.epoch !== null || state.paused) ?
        {...state, reconnect: event.reconnect,
          scheduleEpoch: event.reconnect ? state.scheduleEpoch : event.scheduleEpoch,
          epoch: null, paused: true, pausedAt: state.paused ? state.pausedAt : (event.location ?? null)} :
        {...state, reconnect: event.reconnect,
          scheduleEpoch: event.reconnect ? state.scheduleEpoch : event.scheduleEpoch};
    case 'navigation-missed':
      // Only a paused page misses a navigation; the next transport ends the mark.
      return state.paused && !state.missedNavigation ? {...state, missedNavigation: true} : state;
    case 'history-posted':
      return {...state, historyPosted: true};
    case 'navigation-unresolved':
      return {...state, navigationUnresolved: true};
    case 'history-answered':
      return {...state, historyPosted: false};
    case 'connect':
      // An explicit connect() asks to be connected: a socket that is still
      // closing reconnects when its close ends, and so does a later drop.
      return state.reconnect ? state : {...state, reconnect: true};
    case 'advance-backoff':
      // Long polling backs off its failed polls by `failures` (pollDelay); a
      // connect() does not grow the delay, also while a quiet poll waits.
      if (state.selected === ConnectionType.LONG_POLLING) return state;
      return {...state, reconnectDelay: Math.min(state.reconnectDelay * 2, MAX_RECONNECT_TIMEOUT)};
    case 'before-unload':
      return state.presence === 'departed' ? state : {...state, presence: 'navigating'};
    case 'interaction':
      return event.trusted && event.visible && state.presence !== 'departed' ? {...state, presence: 'active'} : state;
    case 'hide':
      return {...state, presence: 'departed', scheduleEpoch: event.scheduleEpoch};
    case 'show':
      return {...state, presence: 'active'};
    case 'reset-lifecycle':
      return {...state, phase: 'dormant', closing: false};
    case 'claim-recovery':
      if (!currentTransport(state, event.epoch) || !event.enabled || !state.reconnect || state.presence !== 'active' || authenticationPending(state) ||
          (state.deliveredEpoch !== null && state.deliveredEpoch === event.epoch) ||
          state.recoveryAttempts >= MAX_RECOVERY_ATTEMPTS) return state;
      return {...state, recoveryAttempts: state.recoveryAttempts + 1};
    case 'begin-authentication':
      return authenticationPending(state) ? state : {...state, authentication: {epoch: state.epoch}};
    case 'authentication-delivered':
      // This reconnect is for new credentials, even when the socket closes cleanly.
      return currentTransport(state, event.epoch) ? {...state, deliveredEpoch: event.epoch, guardRetry: null} : state;
    case 'finish-authentication':
      return state.authentication && state.authentication.epoch === event.epoch ? {...state, authentication: null} : state;
    case 'page':
      return state.page === null && typeof event.page === 'string' && PAGE_PATTERN.test(event.page) ?
        {...state, page: event.page.toLowerCase()} : state;
    case 'prefer-long-polling':
      return state.selected === null ? {...state, selected: ConnectionType.LONG_POLLING, fromNote: true} : state;
    case 'poll-answered':
      // An answer proves the link: the failures and the reconnect back-off
      // start over. A page that keeps its bridge has no open event, which
      // resets the back-off on a WebSocket (the review of PR 39 at f55be0f2).
      return state.failures === 0 && state.reconnectDelay === MIN_RECONNECT_TIMEOUT ? state :
        {...state, failures: 0, replaced: false, reconnectDelay: MIN_RECONNECT_TIMEOUT};
    case 'frame-applied':
      return {...state, seen: state.seen + 1, dom: state.dom + (event.domFrame ? 1 : 0)};
    case 'poll-failed':
      // A poll that fails ends the mark: the next taken message may replace it again.
      return {...state, failures: state.failures + 1, replaced: false};
    case 'poll-replaced':
      return {...state, replaced: true};
    case 'message-failed':
      // A message that failed counts for the notice, as a failed poll does.
      // The poll that waits has not failed, so the mark stays (the review at
      // fe313e1a).
      return {...state, failures: state.failures + 1};
    case 'reload':
      // Once only. The transport is no one's any more, and nothing reconnects.
      if (state.reloading !== null) return state;
      return {...state, reloading: event.wait > 0 ? 'waiting' : 'now', epoch: null, reconnect: false,
        scheduleEpoch: event.scheduleEpoch};
    default:
      return state;
  }
}
