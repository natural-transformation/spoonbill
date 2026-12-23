# ADR 0006 — A legacy attach needs its stored state

Status: accepted on 2026-11-22 as an interim rule with a known cost. Extended
on 2026-12-09 to a stored state that reads as no state, and on 2026-12-10 to a
state that a repository still deletes. Updated on 2026-12-12 for
[resumable WebSockets](#resumable-websockets). The
[design of long polling that resumes](../long-polling-resume-design.md), which
came with this decision, has the full reasoning.

Spoonbill 15 retains the requirement for stored state and adds a render
generation and owner check. The key-only storage and file lifecycle below
describe older releases. See [page ownership](../state-storage-ownership-design.md)
and the [15.0 migration guide](../migration-v15.md).

## Context

A legacy session, one without session access control, stores its state when
its page is rendered. A view is attached later, over a WebSocket or long
polling, and starts from that stored state. The first render of a legacy view
sends nothing to the browser: it assumes that the page shows the stored state.

Until this decision an attach that found no stored state built one from its
own request. That request is the bridge request,
`/bridge/web-socket/<session>` or `/bridge/long-polling/<session>/subscribe`.
No route of an application matches a bridge path, so the new state was what
the state loader gives, whatever address the page was rendered at. The attach
succeeded and nothing was sent. A page rendered at `/orders/42` got the view
of the default route, and a click ran a handler of a page that the browser did
not show. Two attaches could also build at the same time, and the slower one
replaced the stored state under the view of the faster one.

Before resumable WebSockets, how often state went missing depended on the storage.

| Storage | The state is missing |
| --- | --- |
| The built-in default storage | After a restart of the server. And for a state that was removed, once 5,000 later removals have pushed it out of the for-deletion cache |
| `StateStorage.fromRepository` | Retirement removes the row. The original socket protocol retired the view on close, so every reconnect after a closed WebSocket found no state |
| Any | When an attach reaches a server that has neither the state nor a shared repository |

Run on `main` at `82aa5dbd` on 2026-11-22, one run each. A router maps
`/orders/<id>` to its own state. A page is rendered at `/orders/42`, connects
with a WebSocket, loses its socket and connects again. With a repository the
row was gone after the socket closed, the reconnect succeeded, and its view
started from the default state. With the default storage the view started
from the state of the order.

One more thing is known about a repository and was not changed by this decision
on 2026-11-22. Its removal returns when the deletion has only started. A
reconnect that is faster than the deletion finds the row, and loses it under
its view. Since 2026-12-10 such a reconnect waits for the deletion; see below.

A guarded attach never takes a bridge path for the address of a page. When it
has to build a state, it uses the address that the page reports, or the one
that the render recorded. When it has neither, it answers with a reload. A
guarded view that recovers its view also starts by sending the whole
document.

## Decision

A legacy attach never builds a state. When the stored state is missing, the
server answers with the reload frame, on both transports and for every
storage. The page loads again, is rendered from its own address and gets a new
session. For a legacy session a page render is the only place that stores its
first state.

Since 2026-12-09 a top-level state that is there and reads as no state gets
the same answer. The Java codec (`javaSerialization`) answers no state where
the read throws `InvalidClassException`, as for a class whose serial version
changed in a release, and `ClassCastException`, as for a field that cannot
hold the value in the stream. Such an attach failed before, with `500` (`400`
to a WebSocket on Pekko and Akka). A WebSocket page that had worked and
reconnected, as after a restart, kept trying again and did not reload. A
page that met the state at its first connection was told to reload after the
failed request, and a WebSocket page then stayed on long polling until its
tab closed. For a state that reads as no state, the attach drops the copy
that a storage over a repository (`StateStorage.fromRepository`) holds in
memory, and deletes nothing beyond what a failed attach does (`abandon` in
[`LegacySessionLifecycle`](../../modules/spoonbill/src/main/scala/spoonbill/server/internal/services/LegacySessionLifecycle.scala)).
It gives its answer to the attaches that wait for it as a value, not as an
error: an effect may wrap an error, and a runtime may print one.

A read that throws stays an error: from a storage that is down, for a class
that is gone (`ClassNotFoundException`), or for a stream that its class
refuses (`InvalidObjectException`). With the original WebSocket protocol a
page that had connected before attaches again once the read works. If
the first WebSocket handshake fails, the page tries long polling. When
the failed attach consumed its fresh-page record, the next poll tells the
page to reload.

The server counts the reloads for a missing state in
[`Metrics.MissingStateReloads`](../../modules/spoonbill/src/main/scala/spoonbill/Metrics.scala)
(`missing-state-reloads`), so that the cost of this rule can be seen in a
deployment. A reload for a state that reads as no state is not counted there;
the server writes a warning for it, without the ids of the session. A state
type that never reads back, for example one that a serial filter refuses,
reloads every page, and the warning shows it. A state that is removed between
the look into the storage and the read gives the same reload and warning only
where the storage then answers no state, as over a repository that loads an
empty snapshot for a missing row. Where the load fails instead, the attach
gets that error, without this warning.

Guarded sessions are not changed. The rule gives a legacy attach the answer
that a guarded attach already gives when it cannot know what the page shows.

Since 2026-12-10 a call of a storage over a repository (`exists`, `get` or
`create`) waits while a deletion of its state runs that the storage has started.
A reconnect that is faster than the deletion, which used to get a view and lose
the row under it, then finds no row and gets the reload, as a slower one does. A
guarded attach to such a storage waits too. A deletion does not wait for a call
that already runs; the storage then keeps nothing of that call in memory. The
wait has no time limit: a limit would let the late deletion take the row again.
Instead at most 16 calls wait for one state, and a further one makes the oldest
of them fail: a page whose connection times out while it waits connects again,
and the call of the old connection goes on waiting. The wait does not hold
across servers, nor across two storages over one repository; that needs the
fence of the last section.

See the [attach of a legacy session](../../modules/spoonbill/src/main/scala/spoonbill/server/internal/services/SessionsService.scala)
(`createLegacy`), the [storage](../../modules/spoonbill/src/main/scala/spoonbill/state/StateStorage.scala)
and the tests that pin the rule:

- [`MissingStateReloadSpec`](../../modules/spoonbill/src/test/scala/spoonbill/server/internal/services/MissingStateReloadSpec.scala):
  a page rendered at a route whose stored state is gone, the reconnect of a
  WebSocket page with a repository and with the default storage, its reconnect
  while the repository still deletes its state, two attaches without a state,
  and an attach that finds its state.
- [`RepositoryDeletionSpec`](../../modules/spoonbill/src/test/scala/spoonbill/state/RepositoryDeletionSpec.scala):
  the calls that wait for a deletion in a repository, and what they get when it
  has ended, with or without an error. On Cats Effect 3 and on ZIO 2 the shared
  checks named below attach during a deletion too.
- [`UnreadableStateReloadSpec`](../../modules/spoonbill/src/test/scala/spoonbill/server/internal/services/UnreadableStateReloadSpec.scala):
  a state that reads as no state, written by a class whose serial version
  changed, at a WebSocket attach after a restart and at an attach that waited
  for that one, and one that a storage of the application answers so at a
  first poll; a repository storage keeps no copy in memory, and neither a
  report that throws nor an input whose cancel fails or throws stops the
  reload; a storage that is down and a stream that its class refuses stay
  errors. On Cats Effect 3 and on ZIO 2 with an error type that wraps errors,
  the shared checks of
  [`LongPollingSessionChecks`](../../misc/extension-runtime-tests/LongPollingSessionChecks.scala)
  attach to such a state too.
- The missing-view specs of the three adapters:
  [Akka](../../interop/akka/src/test/scala/AkkaMissingLocalViewReloadSpec.scala),
  [Pekko](../../interop/pekko/src/test/scala/PekkoMissingLocalViewReloadSpec.scala)
  and [standalone](../../modules/standalone/src/test/scala/spoonbill/standalone/StandaloneMissingViewReloadSpec.scala).
- In Chromium and WebKit, a page at a route whose state is gone, or reads as
  no state, before it connects, by WebSocket and by long polling: it reloads
  once and shows its route, and a WebSocket page keeps its WebSocket. Also a
  WebSocket page that has worked and reconnects to a state that reads as no
  state ([`misc/long-polling-native-tests.cjs`](../../misc/long-polling-native-tests.cjs)).

### Resumable WebSockets

Since 2026-12-12 a newly rendered unguarded page with `wsr:true` follows
the same rule as long polling. Its first connection needs both the fresh
render record on this service and the stored state. Only attempt 1 with
cursor 0 can claim that record. A socket closing leaves the view alive
until its idle timeout or teardown.

A reconnect needs the same live view, the same page id and a valid cursor.
The view can replay the frames the browser missed. A stored row alone
cannot tell the server which patches the document applied. Rebuilding the
view from that row could run a new handler against an old document.

After idle retirement, a restart or a move to a different service instance,
the page reloads even if the row survives in a shared repository. Route the
render and reconnects to the same instance where possible. A rolling
restart can still force a reload and lose edits held only in the browser.
The decision to reload for a missing view precedes any storage lookup, so
it does not increment `missing-state-reloads`.

Older clients without a resume request retain the stored-state reconnect
described above. Guarded connections keep their own recovery protocol.
See the [protocol and limits](../websocket-resume-design.md) and
[`WebSocketResumeSpec`](../../modules/spoonbill/src/test/scala/spoonbill/server/internal/services/WebSocketResumeSpec.scala).

## Alternatives and consequences

**What is gained.** After an attach the page and its view agree, or the page
reloads. No view starts from a state that was built for a bridge request, and
no attach writes a first state under a running view.

**What it costs.** A reload that the user of a page sees, where the server
used to go on in silence with a view that might not match:

- With the default storage: after a restart of the server, and for a state
  that has left the for-deletion cache.
- With a repository, after idle retirement. A WebSocket without resume
  support also loses its view on every closed connection.
- With several servers that share no repository and have no sticky routing:
  until the render of a page and its attach meet on one server. Such a
  deployment worked before only because every server built a state of its
  own.

A reload loses what only the session held, and what the user had typed. The
client limits how often a legacy page reloads on the word of the server: once
in 30 seconds for a tab. A second reload waits for the end of that time, with
the connection-lost notice (`reloadPage` in
[`connection.js`](../../modules/spoonbill/src/main/es6/connection.js), and
`reloadWait` in [`connection-machine.js`](../../modules/spoonbill/src/main/es6/connection-machine.js)).

The user accepted this cost on 2026-11-22. The wrong view gave no sign, and
with what the code can do today the reload is the only variant after which
the page and its view agree.

**Alternatives that were not taken.**

- **Keep building a state at the attach.** It is the defect.
- **Build the state from the address that the page reports,** as a guarded
  attach does. It gives the right route. What the session held is still lost,
  now without any sign, and the page is still trusted to match.
- **Apply the rule only to long polling, and to a WebSocket only with the
  default storage.** It leaves the wrong view where it is most common: on a
  repository, at every reconnect.
- **Keep the row when a view retires,** so that a reconnect finds it.
  `fromRepository.remove` returns when the deletion has only started, and one
  server cannot know whether another one holds a view of that row. A deletion
  at some later time would be a timer that races a reconnect. And a state
  that is found does not make the page right; see point 2 below.

## When to revisit, and what a redesign has to keep

Revisit this rule when one of these holds:

- A deployment with a repository, or one that restarts often, finds the
  reloads too costly. The counter `missing-state-reloads` counts missing
  state when the server consults storage. This happens on an original
  WebSocket attach or on the first attach of a resumable page that this
  server rendered. A missing fresh-page record or live view triggers a
  reload before that lookup. A state that reads as no state produces only
  a warning.
- A legacy view can send a whole document.
- The storage contract can say who owns a state.

A redesign may remove the reload. It has to keep three things:

1. No view starts from a state that was built for a bridge request.
2. When a view starts, the page shows the state that the view starts from, or
   the view sends the whole document. A state that is merely found does not
   prove it, because a page can have missed frames. Older WebSocket clients
   that reconnect from stored state still have this gap.
3. A state is deleted from a storage that other servers may share only under
   a fence at that storage: an owner or a generation that the deletion
   checks. Not by a timer, and not because one server knows of no view.

Directions, the one that the user of a page notices least first:

1. **Keep the view across a socket break.** Adopted for
   [resumable WebSockets](#resumable-websockets). As with long polling, a
   short break can be repaired from the live view without reading storage.
2. **A whole document for a legacy view.** For a break longer than the idle
   timeout, and after a restart: the page reports its address, the server
   builds a state for it and sends the whole document, as a guarded view
   that recovers does. The browser does not reload. What only the session
   held is still lost.
3. **A storage that knows its owner.** Only this lets a state outlive its
   view safely, for a long break or across servers. It changes the contract
   of `StateStorage`, and every storage that an application wrote.
