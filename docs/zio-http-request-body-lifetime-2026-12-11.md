# ZIO HTTP request-body lifetime, 2026-12-11

Tested commit `8d715f97` using the repository's Nix flake on Darwin arm64
with ZIO HTTP 3.11.6, ZIO 2.1.27, Scala 3.3.9, sbt 2.1.2 and JDK 21.0.8.

**An early response leaves the converted request body open.** A large
streamed upload can leave the connection unable to
serve the next request. A client disconnect interrupts a handler reading
through the adapter. The reader sees no successful EOF. The converted
stream's acquired scope still needs cleanup after that interruption.

## Real-server checks

The [reproducible check](checks/zio-http-request-body-lifetime-2026-12-11/ZioHttpRequestBodyLifetimeSpec.scala)
starts real loopback servers on OS-assigned ports and uses raw HTTP/1.1 TCP
connections, without reconnection. It compares 16-byte and 256-KiB requests,
unread bodies, one nonempty pull, and reading through EOF. In the large
streaming early-response cases the client sends only 16 bytes, waits for the
response, then sends the remainder. Thus the partial-read case cannot
accidentally consume the entire upload in one pull.

Every case runs both with the network body unchanged and with a scoped
acquisition/release marker around that same network stream. The marker
measures scope lifetime, **not Netty buffer bytes or a permanent heap leak**.
The test retains the converted body so it can observe subsequent cleanup.
A native ZIO HTTP reader supplies an independent cleanup control.

| Server configuration | Body | Handler | First response | Next request, same socket |
| --- | --- | --- | --- | --- |
| Default: aggregate up to 100 KiB | 16 bytes | unread / one pull / EOF | 200 | 200 |
| Default | 256 KiB | handler not entered | 413 | 200 |
| Streaming enabled | 16 bytes | unread / one pull / EOF | 200 | 200 |
| Streaming enabled | 256 KiB | unread / one 16-byte pull | 200 | no response within 500 ms; 200 after draining the retained body |
| Streaming enabled | 256 KiB | EOF | 200 | 200 |

The unchanged and instrumented bodies give the same connection results.
Cancelling a large unread or partially read body instead of draining it
does **not** make the next response arrive within the same 500-ms window.
The acquired marker is nevertheless released once by cancellation.

## What the body owns

**Before the first pull:** converting the body creates the bridge's own
scope and pull state, but the marker is not acquired. The default server has
already copied the full body into an array before entering the adapter.
With streaming enabled, ZIO HTTP's `ServerAsyncBodyHandler` instead buffers
arriving bytes before a reader connects. Its default pre-connect soft cap is
64 KiB; the server can apply TCP back-pressure. This cap is not a measured
heap bound in this investigation.

**After a pull:** the marker is acquired. ZIO HTTP's streamed body creates
an async queue whose shutdown belongs to the stream scope. A single pull of
the 16-byte body returns all its bytes, but does not observe EOF: the marker
is still unreleased after the response and successor request. A subsequent
EOF pull, or `cancel()`, releases it once. Reading through EOF in the handler
releases it before the response. No marker is acquired if the body is never
pulled, including when that unstarted body is cancelled.

For the large early-response cases, the scope is still unreleased after the
500-ms successor-request timeout. Draining the same retained stream consumes
all 256 KiB and makes that already-sent request complete. No idle timeout is
configured. The observed hold lasts until the experiment drains, cancels or
closes; the source has no response-completion cleanup that would end it on
its own. This is not a measurement of retention after all references become
unreachable.

These observations agree with
[`routeHttpRequest` and `toSpoonbillBody`](../interop/zio-http/src/main/scala/spoonbill/zio/http/ZioHttpSpoonbill.scala)
and the [`toSpoonbill` scope contract](../interop/zio2-streams/src/main/scala/spoonbill/zio/streams/package.scala).
The upstream mechanism was also read in the pinned 3.11.6 sources JAR:
`zio/http/netty/NettyBody.scala` (`asyncUnboundedStream`) and
`zio/http/netty/AsyncBodyReader.scala` (`connect`, `channelRead0`,
`channelInactive`). Async queue shutdown does not itself drain the remaining
HTTP message or remove its reader from the connection pipeline.

## Client disconnect

The client declares 256 KiB, sends 16 bytes, waits until the reading handler
has consumed those bytes, then closes the socket. With both unchanged and
instrumented bodies, the handler's observed exit is interruption, with no
typed failure and no successful EOF. It consumes exactly 16 bytes. The
instrumented converted stream has one acquisition and zero releases when
the handler finishes; explicit cancellation changes the release count to
one. The native ZIO HTTP reader releases the same marker as it unwinds.

Upstream's reader has an `IOException` path for premature channel closure,
but the real server also interrupts the request fiber. The actual handler
observation above must not be described as a guaranteed typed
`IOException`. This check covers a normal client socket close, not TCP reset,
TLS, HTTP/2 or every timing of a disconnect.

## Options for the adapter

The adapter could cancel an unfinished request and close its connection
when the response ends, fails or is interrupted. That would give up reuse
for early responses. Cleanup at response construction would be too early
for a streaming response that still reads the request.

Alternatively, the adapter could drain within explicit time and byte limits,
then cancel and close if either limit is reached. This preserves reuse for
some uploads at the cost of more bandwidth and time. Leaving cleanup to
custom handlers would still require an audit of framework responses.
Cancellation alone did not restore reuse in these tests.

## Reproduce

This probe asserts the observed behavior, including the stalls. It lives
outside the normal test suite so a production fix can change that behavior.
Run it from the repository root with the following command.

```sh
nix develop . --no-write-lock-file --command bash -c '
  export TMPDIR="${TMPDIR%/}"
  sbt --server \
    "set zioHttp / Test / unmanagedSources += file(\"$PWD/docs/checks/zio-http-request-body-lifetime-2026-12-11/ZioHttpRequestBodyLifetimeSpec.scala\")" \
    "zioHttp/testOnly spoonbill.zio.http.ZioHttpRequestBodyLifetimeSpec spoonbill.zio.http.ZioHttpKeepAliveSpec"
'
```

The probe binds only to loopback, caps bodies at 256 KiB and bounds each
scenario at 15 seconds. The 500-ms absence checks are paired with successful
full-read controls and recovery of the same socket after draining.

**All 45 tests passed** across 31 investigation cases and 14 existing
`ZioHttpKeepAliveSpec` cases. No test suites were cached.
The [observations](checks/zio-http-request-body-lifetime-2026-12-11/observations.txt)
contain every per-case output line and the run summary. These checks do not
claim throughput, RSS, native-buffer leak measurements, or an
unlimited-duration timeout observation.
