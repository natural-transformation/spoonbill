# Reviewing ZIO HTTP response boundaries

This follow-up builds on [#174](https://github.com/natural-transformation/spoonbill/pull/174).
Review the changes since `c192a39d`. The two files under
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
   fails before another pull. Normal EOF leaves release to the source.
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

Check [the build](../project/ZioHttpRuntime.scala) and
[packaging checks](../misc/check-zio-http-runtime.mjs) together. The
source hashes, binary and source exclusions, attribution, and unique
classpath providers must agree. Keep the adapter and runtime on the
same version.

## Reproduce locally

```sh
git diff c192a39d...HEAD -- interop project misc
nix develop --no-write-lock-file --command sbt --batch --supershell=false \
  -Dsbt.server.autostart=false 'zioHttp/testOnly *ZioHttpResponseBoundarySpec' 'zioHttp/test'
```

After compilation compare the two replacements with their original
sources. Each diff should show only HEAD handling.

```sh
upstream=target/out/jvm/scala-3.3.9/spoonbill-zio-http-runtime/verified-upstream-sources
for file in NettyResponseEncoder.scala ServerChannelInitializer.scala; do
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
