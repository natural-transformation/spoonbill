# Resuming an unguarded WebSocket view

## What survives a disconnect

An unguarded page used to rebuild its bridge and ask for another view over
the stored state. If the socket lost a patch, that state could already be
ahead of the document. A click on the previous screen could run the new
handler. Reading the state again cannot establish which patch arrived.

The page now keeps its bridge, listeners, document id and applied cursor.
The server keeps the same view until it retires. A reconnect replays the
missing suffix in order. A lost acknowledgement is harmless because the
new handshake carries the page's applied cursor. A click or application
command from the browser is never replayed.

## Protocol

The server advertises `wsr:true` on unguarded pages with WebSockets enabled.
The existing WebSocket URL gains three query parameters.

| Parameter | Meaning |
| --- | --- |
| `page` | Random document UUID, in the same canonical spelling as long polling |
| `resume` | Physical socket attempt, starting at 1 and increasing for this document |
| `seen` | Last applied frame, starting at 0 |

Only attempt 1 with cursor 0 can claim a fresh server render. Like a
first poll, that claim requires the original service's fresh-page record.
Missing or unreadable state still reloads. A newer attempt needs the
existing delivery entry and the same page id. Its cursor must be between
the highest acknowledged number and the last frame handed to a transport.
An invalid claim gets the finite reload frame `[1]`. It cannot displace
the current socket. An accepted replacement fences the older socket's
acknowledgements, new input, output pulls and release.

The server first sends `@seen` to confirm the cursor. It then sends
`number:dom:message`, where `message` is the original procedure array.
Numbers use unsigned decimal notation within JavaScript's safe integer
range. The existing compression negotiation applies to the whole message.
The page requires exactly the next number and the revision it will have
after applying the frame. Only a DOM change increments that revision.
After delivery the page sends `@number` as a cumulative acknowledgement.
A gap, invalid frame, failed DOM patch or incompatible peer reloads the
document. A non-DOM command is counted once even if its handler fails,
as on long polling. An expired browser request takes a keep-alive frame
under its original number.

For example, the server sends frames 10, 11 and 12. It has received the
acknowledgement of 10. The page applied 11, but lost 12 when the socket
closed. It finishes decoding the old socket before reconnecting with
`seen=11`. The server discards 11, replies `@11`, and sends 12 again.
If the page had applied 12 as well, it would reconnect with `seen=12`.

## Ownership and bounds

[ADR 0006](adr/0006-legacy-attach-needs-stored-state.md#resumable-websockets)
records when the browser must reload.
[PollAdmissionMachine](../modules/spoonbill/src/main/scala/spoonbill/server/internal/services/PollAdmissionMachine.scala)
checks whether a handshake can claim a render or join a matching entry.
[WebSocketSessions](../modules/spoonbill/src/main/scala/spoonbill/server/internal/services/WebSocketSessions.scala)
lets only the request that installed the entry start the view. Concurrent
reconnects for that page wait for the outcome of that one attempt.
The two transports have separate delivery entries. An old client
without the query keeps the previous socket protocol and its limitations.
A guarded connection keeps its own authorization, baseline and teardown.
The initial fallback to long polling still requires a fresh render.

[WebSocketDeliveryMachine](../modules/spoonbill/src/main/scala/spoonbill/server/internal/services/WebSocketDeliveryMachine.scala)
shares the cursor interval, DOM revision and command expiry rules with long
polling. A poll can share one retained frame with other waiting polls.
A socket needs its own send cursor and an ordered window of several frames.
Selecting a frame reserves the socket's demand. Only the handoff after the
command liveness check advances the send cursor. A replacement can still
fence the selected action while that check runs.

[WebSocketDelivery](../modules/spoonbill/src/main/scala/spoonbill/server/internal/services/WebSocketDelivery.scala)
keeps the payloads and callbacks alongside the machine state. The window
retains up to 32 unconfirmed frames. It stops asking the view for another
frame once retained messages reach 1,048,576 UTF-16 code units. The last
frame can take the total over that threshold. This bounds pull-ahead
without imposing one round trip per frame or splitting a large patch.
One upstream pull may finish after detachment. It belongs to the view and
its result stays available for the next socket. Pending output demand is
specific to one socket. Acknowledgements free window space, and the input
queue holds at most 128 messages. Exhausting it detaches the socket.

The ordinary idle timer watches accepted input and acknowledgements.
Closing a socket releases its transport only. Retirement cancels the
logical input, removes the exact entry, drops replay state and releases
the view. Reconnecting after retirement, a restart or a move to a server
without the view reloads the page. A stored row alone cannot resume a
document. Route traffic to the same service for continuity.

The browser stamps events with the document id and displayed revision.
The existing handler selection drops obsolete input. A socket break during
an unconfirmed navigation still reloads at the browser URL, as does a
navigation missed while paused. The browser cannot infer whether a history
message reached the server. Each replacement waits for its own cursor echo
before resuming. A navigation missed while the attempt is scheduled or
connecting still requires a reload, even at the same URL.
See [ADR 0007](adr/0007-navigation-confirmation.md).

## Verification

The delivery tests exercise cursor limits, bounded replay, old and new
socket races, expired requests and cleanup. The service tests use a manual
idle clock. [Browser checks](browser-tests.md) lose a real frame, break
the socket, and verify replay, input identity, handlers and storage calls
in Chromium and WebKit. These checks cover correctness. The extra cursor
traffic and retained state are costs to measure for a deployment.
