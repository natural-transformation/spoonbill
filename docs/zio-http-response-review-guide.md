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
   reporter cannot replace the original error.
3. In [ZioHttpResponseReleaseSpec](../interop/zio-http/src/test/scala/spoonbill/zio/http/ZioHttpResponseReleaseSpec.scala),
   check that the client reads body bytes before closing the socket and
   that the test waits for release **before** shutting down the server.
   The pending-pull case also checks that the pull unwinds first.

The adapter owns this response. The [general `toZStream` conversion](../interop/zio2-streams/src/main/scala/spoonbill/zio/streams/package.scala)
still lets other consumers read a prefix and resume from the source.
The finalizer covers a running body. It cannot cover a body that was
never started or force a blocked source to honor cancellation. A source
that closes itself on a failed pull must tolerate a subsequent cancel.

## Local checks

Run from the repository root.

```sh
git diff origin/main...HEAD -- interop/zio-http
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

Seven of the nine new tests failed with the original adapter first on
the classpath. All nine passed with the change, along with 34 existing
ZIO HTTP tests and three stream interop tests.

A separate application-route probe ran three clients that left early
and one that stayed. ZIO HTTP released zero of the three abandoned
sources on the baseline and all three in the combined trial containing
this fix. The fourth client received all 1,638,400 bytes in both runs.
