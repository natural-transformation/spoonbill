# ZIO HTTP request-body lifetime, 2026-12-11

**Connection reuse.** With request streaming enabled in ZIO HTTP 3.11.6,
both a native handler and a Spoonbill handler answered a 256-KiB POST
early with 200. Neither answered the next GET on that socket within 500 ms.
Both served the GET when they read the POST to the end first.

**Stream cleanup.** In the partial-read test, the native handler completed
the stream produced by `take(16)` and released its scope. Spoonbill's handler
pulled one chunk, leaving the converted stream open for further reads. The
adapter did not close it when the response ended. In a separate test, a
client disconnect interrupted both readers. The native reader released its
scope as it unwound. The converted stream kept its scope until the probe
called `cancel()`.

## Real-server checks

The 2026-12-12 rerun used the runtime from `main` at `9b9c1c9a` and the
repository's Nix flake on Darwin arm64 with ZIO 2.1.27, Scala 3.3.9,
sbt 2.1.2 and JDK 21.0.8. The [packaged ZIO HTTP runtime](../project/ZioHttpRuntime.scala)
replaces the upstream WebSocket handler. Both sets of HTTP routes use
the same upstream request-body reader.

The [reproducible check](checks/zio-http-request-body-lifetime-2026-12-11/ZioHttpRequestBodyLifetimeSpec.scala)
starts real loopback servers on OS-assigned ports and uses raw HTTP/1.1 TCP
connections, without reconnection. It compares 16-byte and 256-KiB requests,
unread bodies, one nonempty pull, and reading through EOF. In the large
streaming early-response cases the client sends only 16 bytes, waits for the
response, then sends the remainder. Thus the partial-read case cannot
accidentally consume the entire upload in one pull.

For the large streaming POSTs, a native ZIO HTTP `Routes` handler bypasses
Spoonbill's adapter and stream conversion. It leaves the body unread, reads
exactly the 16-byte prefix, or reads through EOF. Both handlers use the same
client and server settings. The cases in the table run with and without a
marker that counts resource acquisition and release in the stream scope.
The probe samples it at the POST response, before sending any remaining
bytes and a GET on the same connection.

| Server configuration | Body | Handler and read | POST | GET on the same socket |
| --- | --- | --- | --- | --- |
| Default aggregation up to 100 KiB | 16 bytes | Spoonbill, unread / one pull / EOF | 200 | 200 |
| Default | 256 KiB | handler not entered | 413 | 200 |
| Streaming enabled | 16 bytes | Spoonbill, unread / one pull / EOF | 200 | 200 |
| Streaming enabled | 256 KiB | Native, unread / 16 bytes | 200 | Timed out at 500 ms |
| Streaming enabled | 256 KiB | Spoonbill, unread / 16 bytes | 200 | Timed out at 500 ms, then 200 after draining the retained body |
| Streaming enabled | 256 KiB | Native and Spoonbill, EOF | 200 | 200 |

With or without the marker, the connection results were the same. Both
partial reads consumed 16 bytes, but the handlers stopped in different ways.
The native handler ran `bytes.take(16).runCount` to completion, releasing
the marker without reading the rest of the POST. The Spoonbill handler
returned after one nonempty `pull()`, and the probe retained the stream
without cancelling it. At the POST response, the native case recorded one
acquisition and one release. Spoonbill recorded one acquisition and no release.
**Both GETs timed out**, even though the native stream's scope had closed.

## What the converted body owns

**Before the first pull**, conversion creates the bridge's scope and pull
state. The marker has zero acquisitions, even if the probe then cancels
the unread body. The default server has already copied an accepted body
into an array. With streaming enabled, ZIO HTTP's `ServerAsyncBodyHandler`
buffers bytes before a reader connects. Its default 64-KiB soft cap allows
TCP back-pressure. The probe did not measure a heap bound.

**After a pull**, the marker has one acquisition. A single pull of the
16-byte body returns all its bytes without observing EOF. Even after the
GET succeeds, the marker remains open until the probe cancels the stream.
Reading through EOF in the handler releases it before the response.

For the 256-KiB partial read, the marker remained open through the GET
timeout. The probe retained the converted body to compare two actions.

- **Drain after the timeout.** Reading the rest through EOF brought the
  total to 256 KiB, released the marker once and let the pending GET finish
  with 200. For an initially unread body, the drain itself acquired and
  released the marker.
- **Cancel before the GET.** Cancellation released the acquired marker
  once. The GET still timed out at 500 ms for both partial and unread bodies.

The adapter's
[`routeHttpRequest` and `toSpoonbillBody`](../interop/zio-http/src/main/scala/spoonbill/zio/http/ZioHttpSpoonbill.scala)
install no cleanup when the response ends. Under the
[`toSpoonbill` contract](../interop/zio2-streams/src/main/scala/spoonbill/zio/streams/package.scala),
EOF, stream failure or explicit cancellation closes the scope. Interrupting
the consumer can leave the stream open.

One possible explanation for the stall comes from the pinned 3.11.6
sources. In `zio/http/netty/NettyBody.scala`, `asyncUnboundedStream`
ties queue shutdown to the stream scope. In `AsyncBodyReader.scala`,
the reader disables automatic reads and removes itself on the last HTTP
content. Closing the queue does not consume that content. The probe did
not trace the Netty pipeline or establish the exact cause of the timeout.

## Client disconnect

The client declares 256 KiB, sends 16 bytes, waits until the reading handler
has consumed those bytes, then closes the socket. With both unchanged and
instrumented bodies, the handler's observed exit is interruption, with no
typed failure and no successful EOF. It consumes exactly 16 bytes. The
instrumented converted stream has one acquisition and zero releases when
the handler finishes. Explicit cancellation changes the release count to
one. The native ZIO HTTP reader releases the same marker as it unwinds.

Upstream's reader has an `IOException` path for premature channel closure,
but the real server also interrupts the request fiber. A handler cannot
count on seeing a typed `IOException`. This check covers a normal client
socket close. TCP reset, TLS, HTTP/2 and other timings remain untested.

## Adapter option for the open scope

The adapter could cancel an unfinished converted body when the response
finishes, fails or is interrupted. It would also need to handle failure or
interruption before a handler returns a response. Cancelling at response
construction would break streaming responses that still read the request.
This change would release resources on Spoonbill routes. The cancellation
cases show why it cannot by itself guarantee reuse.

## Server options for connection reuse

- Close the connection after an early response if the request body has
  not reached EOF. A server-wide policy would cover native and Spoonbill
  routes and give up keep-alive for those requests.
- Use aggregation where early responses are common and the size limit is
  acceptable. The default configuration rejected the 256-KiB POST with 413.
- Report the native reproduction to ZIO HTTP so the behavior can be
  addressed across routes.

A bounded drain in the adapter could preserve reuse on Spoonbill routes
at a cost in bandwidth and time. It would need byte and time limits and a
way to close the connection if draining fails or exceeds either limit.
Native routes would still need a server policy.

## Reproduce

This probe asserts the observed behavior, including the stalls. It lives
outside the normal test suite so a production fix can change that behavior.
Run it from the repository root with the following command.

```sh
env -u JAVA_HOME SBT_NATIVE_CLIENT=false nix develop . --no-write-lock-file --command bash -c '
  export TMPDIR="${TMPDIR%/}"
  sbt --batch --supershell=false -Dsbt.server.autostart=false \
    "set zioHttp / Test / unmanagedSources += file(\"$PWD/docs/checks/zio-http-request-body-lifetime-2026-12-11/ZioHttpRequestBodyLifetimeSpec.scala\")" \
    "zioHttp/testOnly spoonbill.zio.http.ZioHttpRequestBodyLifetimeSpec spoonbill.zio.http.ZioHttpKeepAliveSpec"
'
```

The probe binds only to loopback, caps bodies at 256 KiB and bounds each
scenario at 15 seconds. No idle timeout is configured. A 500-ms read
timeout establishes only the observation window. The probe did not measure
how long a stall lasts, retention after dropping all references, heap or
RSS growth, or native-buffer usage.

**All 51 tests passed** across 37 investigation cases and 14 existing
`ZioHttpKeepAliveSpec` cases. No test suites were cached.
The [observations](checks/zio-http-request-body-lifetime-2026-12-11/observations.txt)
contain every per-case output line and the run summary.
