# Reviewing ZIO HTTP response boundaries

This follow-up builds on [#174](https://github.com/natural-transformation/spoonbill/pull/174).
Review the changes since `c192a39d`. The three files under
`zio/http/netty/server` are replacements in Spoonbill's derived runtime.
The relevant differences from the pinned upstream files are small.

## Follow the owner

1. [`handleHttpResponse`](../interop/zio-http/src/main/scala/spoonbill/zio/http/ZioHttpSpoonbill.scala)
   restores interruption while the handler runs. After the handler
   returns, the adapter accepts responsibility for the response source.
   The handler remains responsible for resources it never handed over.
2. [`ResponseBoundary`](../interop/zio-http/src/main/scala/spoonbill/zio/http/ResponseBoundary.scala)
   resolves the typed length and explicit framing fields before headers
   leave. Invalid metadata triggers cancellation, a report and a 500.
   HEAD and zero-length bodies dispose of the source without pulling.
   A failed disposal is reported and the error reaches the handler.
3. [`ResponseSource`](../interop/zio-http/src/main/scala/spoonbill/zio/http/ResponseSource.scala)
   makes the right to withdraw an unstarted body available once. A failed
   request scope and a starting consumer take it from the same cell. The
   consumer installs its finalizer during acquisition. A second consumer
   fails before another pull. Follow the three ownership states. The
   request can withdraw an `Offered` source. The first claim moves it
   to `Reading`. Only its own EOF or a finalizer taking responsibility
   for cancellation moves it to `Detached`.
4. The fixed-length reader counts bytes across pulls. A crossing chunk
   publishes the remaining prefix and then fails without another pull.
   A later surplus or early EOF also aborts the connection. Trailing
   empty values must produce no additional writes. A short EOF already
   released its source. Its error must never discharge an unread sibling.

**Scope limit.** The standard Netty server supplies a request scope.
A route that explicitly replaces the environment can remove it. In
that case, the caller must handle abandonment before consumption.
A successful direct call may pass its response outside the scope for a
later reader. Dropping that result silently cannot be observed. A blocked
read still needs a source-specific timeout.

## Inspect the wire encoder

The [response encoder](../interop/zio-http-runtime/src/main/scala/zio/http/netty/server/NettyResponseEncoder.scala)
marks a streamed HEAD on the response object. Netty's keep-alive handler
can still determine the framing. In the [channel initializer](../interop/zio-http-runtime/src/main/scala/zio/http/netty/server/ServerChannelInitializer.scala),
the wire encoder then suppresses the body and removes chunked coding.
Check that a known representation length survives and an unknown length
stays absent. WebSocket upgrades still use the separate request decoder.

The [inbound handler](../interop/zio-http-runtime/src/main/scala/zio/http/netty/server/ServerInboundHandler.scala)
pauses request reads during a streamed response. Follow `bodyTask`
through both exits. Only a successful write can resume reads. A failing
writer must leave them paused as the server closes the channel.

Check [the build](../project/ZioHttpRuntime.scala) and
[packaging checks](../misc/check-zio-http-runtime.mjs) together. The
source hashes, binary and source exclusions, attribution, and unique
classpath providers must agree. Keep the adapter and runtime on the
same version.

## Reproduce locally

```sh
git diff c192a39d...HEAD -- interop project misc
nix develop --no-write-lock-file --command sbt --batch --supershell=false \
  -Dsbt.server.autostart=false \
  'zioHttp/testOnly *ZioHttpResponseBoundarySpec *ResponseReadAdmissionSpec' 'zioHttp/test'
```

After compilation compare the three replacements with their original
sources. The first two affect HEAD handling. The third changes when
request reads resume.

```sh
upstream=target/out/jvm/scala-3.3.9/spoonbill-zio-http-runtime/verified-upstream-sources
for file in NettyResponseEncoder.scala ServerChannelInitializer.scala ServerInboundHandler.scala; do
  src=zio/http/netty/server/$file
  diff -u "$upstream/$src" "interop/zio-http-runtime/src/main/scala/$src"
done
```

## Experiments

Seven of the first eight [regressions](../interop/zio-http/src/test/scala/spoonbill/zio/http/ZioHttpResponseBoundarySpec.scala)
failed on `c192a39d`. The original zero-length HEAD control passed.

| Trial | Observation |
| --- | --- |
| Unknown-length HEAD on the original runtime | The next response could start with a chunk terminator. The source stayed open. |
| Remove chunked coding before keep-alive | Netty closed the connection. A strict empty body also advertised a false zero length. |
| Carry HEAD through to wire encoding | The next GET succeeded on the same socket, including with response compression enabled. |
| Four bytes declared for a six-byte source | The original connection delivered a fifth byte. The revised writer delivered four and closed. |
| Validate metadata with a raw argument error | The route returned 400. Treating invalid server metadata as an I/O failure returned 500 and released the body. |
| Disconnect before a held handler returns | The synchronous and masked handlers returned an unread source. Both were canceled with the standard request scope. Removing the scope reproduced the remaining limitation. |

All 16 boundary cases passed. The full module test task also passed.
The focused checks include two responses in one scope, a second attempt
to consume the same body, and a reporter that throws.

## Second review

The client can finish successfully before its input reaches EOF. Even
reading exactly the declared length with `take` can skip the last pull.
The old finalizer inferred EOF from the consumer's exit and treated
another body's short read as its own. Only the source can supply EOF.
The byte reader now reports framing errors at their origin. The body
finalizer cancels any source still in `Reading` when the consumer leaves.

Six controls failed on `b5285ea0`. Taking one or eight bytes from
an eight-byte source skipped cleanup with either framing. Reading a
second, short response inside the first one's consumer reported the
same error twice and left the outer source open. Both paths now
cancel the outer source once. The `runHead` tests also keep the first
byte when cleanup and reporting fail.

The direct metadata test caught three planted defects. They retained a
raw length header, accepted an unsupported transfer coding or allowed
a negative typed length. The 25 boundary cases and 25 related release
and keep-alive cases passed. Four 32 MiB responses per framing mode
matched the expected checksums and permitted a second request.

One follow-up request failed in the reviewer's mixed socket probe.
Repeating that seed did not reproduce it. In a separate control, the
source delivered all 300 declared bytes and then failed on the next
pull. The earlier handler resumed reads while closing the connection.
In 400 trials, 392 connections closed before the next reply, three
served the next request and five sent its status without its body.
Resuming reads only on success closed all 400 failed connections before
the next reply. With ordinary EOF, all 400 follow-up requests succeeded
in both versions.

The [embedded-channel control](../interop/zio-http/src/test/scala/zio/http/netty/server/ResponseReadAdmissionSpec.scala)
holds the final pull until the writer has sent the declared byte.
In ten JVMs each, the old handler requested reads twice before closing
and the corrected handler closed with reads still disabled. Both versions
resumed reads on successful EOF. This checks new requests for data.
It cannot retract an already decoded request.
