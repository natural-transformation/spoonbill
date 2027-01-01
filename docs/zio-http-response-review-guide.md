# Reviewing ZIO HTTP response cleanup

A client disconnecting halfway through a streamed HTTP response could
leave the source open. This affects ordinary application routes supplied
through `SpoonbillServiceConfig.http`, including downloads with no page
to release them later.

## What to inspect on GitHub

1. In [ZioHttpSpoonbill](../interop/zio-http/src/main/scala/spoonbill/zio/http/ZioHttpSpoonbill.scala),
   follow `handleHttpResponse` into both the known-length and chunked
   response builders. Both consume the same byte stream. Its finalizer
   asks the source to cancel on failure or interruption. At natural EOF
   the source finishes its own cleanup. A declared zero length still
   cancels the unused stream before returning an empty response.
2. The original failure stays with the body. A distinct cancellation
   error goes to the configured reporter, even if constructing the
   cancellation effect throws. Reporting is best effort. A broken
   reporter cannot replace the original error or add a defect to its cause.
3. In [ZioHttpResponseReleaseSpec](../interop/zio-http/src/test/scala/spoonbill/zio/http/ZioHttpResponseReleaseSpec.scala),
   check that the client reads body bytes before closing the socket and
   that the test waits for release **before** shutting down the server.
   The pending-pull cases check that the pull unwinds first and any
   cancellation failure still reaches the reporter.

The adapter owns this response. The [general `toZStream` conversion](../interop/zio2-streams/src/main/scala/spoonbill/zio/streams/package.scala)
still lets other consumers read a prefix and resume from the source.

## Limits

The body finalizer runs when a started response stream exits. The
[response boundary follow-up](zio-response-boundaries-review-guide.md)
handles HEAD and bodyless status codes without starting the source.
With the derived Netty runtime, the end of a request also withdraws
unclaimed responses. Outside a live request the direct caller owns
unread bodies regardless of how its scope ends. The handler owns
an input until it returns a response. A blocked read can delay
discovery of a disconnect or prevent the pull from unwinding. Use a
read timeout for inputs that can wait indefinitely.

For a custom source, release resources on EOF and on a failed pull.
Consumers differ in whether they cancel after failure. ZIO HTTP does,
so make cleanup safe to repeat. In particular, [`Stream.unfoldResource`](../modules/effect/src/main/scala/spoonbill/effect/Stream.scala)
can call `close()` while handling the failed pull and again on cancellation.

Keep `cancel()` prompt. The server waits for it when a pull fails. In
the reviewer's test a four-second cancellation delayed the observed
end of the connection from about 0.9 seconds to 4.9 seconds.

## Local checks

Run from the repository root.

```sh
git diff origin/main...HEAD -- interop/zio-http modules/effect/src/main/scala/spoonbill/effect/Stream.scala
nix develop --no-write-lock-file --command sbt --batch --supershell=false \
  -Dsbt.server.autostart=false \
  'zioHttp/testOnly *ZioHttpResponseReleaseSpec *ZioHttpKeepAliveSpec *ZioHttpSpoonbillSpec' \
  'zio2Streams/testOnly *ZIOStreamsInteropTest'
```

## Experiments

The disconnect tests use a 32 MiB response with a five-millisecond delay
per chunk. The client reads a 4 KiB prefix and disconnects. The source
has five seconds to close. Both the connection and reads have timeouts.

| Check | Original adapter at `a9800015` | With the finalizer |
| --- | --- | --- |
| Disconnect during chunked or fixed-length response | Neither source closed in time | Both closed once |
| Read both complete responses | Each closed once | Each closed once |
| Interrupt a pending pull | Pull exited, no cancellation | Pull exited, then source canceled |
| Pull fails and cancellation fails or throws | No cancellation attempt | One attempt, original error preserved, only distinct cleanup errors reported |

Seven of the initial nine tests failed with the original adapter first
on the classpath. All nine passed with the change.

The review exposed four missed mutation cases. Two made a throwing
reporter add a defect. One reported a pull defect twice, and one lost
a cleanup error on interruption. Replaying all four against the original
and strengthened assertions showed that the original checks passed
each mutation and the new checks caught all four. All 11 response
tests now pass along with 34 existing ZIO HTTP tests and three stream
interop tests.

A fixed-length client can receive the final byte before the server
pulls EOF. The old test sometimes closed the server in that gap.
The revised test waits up to five seconds for the source to close and
requires a second reply on the same connection. It passed 24 runs
across four concurrent JVMs.

A separate application-route probe ran three clients that left early
and one that stayed. ZIO HTTP released zero of the three abandoned
sources on the baseline and all three in the combined trial containing
this fix. The fourth client received all 1,638,400 bytes in both runs.
