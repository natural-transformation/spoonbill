# Reviewing ZIO HTTP response boundaries

This follow-up builds on [#174](https://github.com/natural-transformation/spoonbill/pull/174).
While stacked, review the changes since `c192a39d`. After replay on
main, use the merge base with main. The derived runtime replaces three
server files alongside the existing WebSocket handler. The new
[`ServerResponseScope`](../interop/zio-http-runtime/src/main/scala/zio/http/netty/server/ServerResponseScope.scala)
exposes only the end of one Netty write.

## Follow the owner

1. [`handleHttpResponse`](../interop/zio-http/src/main/scala/spoonbill/zio/http/ZioHttpSpoonbill.scala)
   restores interruption while the handler runs. After the handler
   returns, the adapter accepts responsibility for the response source.
   The handler remains responsible for resources it never handed over.
2. [`ResponseBoundary`](../interop/zio-http/src/main/scala/spoonbill/zio/http/ResponseBoundary.scala)
   resolves the typed length and explicit framing fields before headers
   leave. Invalid metadata triggers cancellation, a report and a 500.
   The delivery plan distinguishes a stream from an empty response
   and from representation metadata. Only the stream may pull.
   The other two paths wait for cleanup. A cleanup error is reported
   with its original cause and the client gets 500.
3. [`ResponseSource`](../interop/zio-http/src/main/scala/spoonbill/zio/http/ResponseSource.scala)
   makes the right to withdraw an unstarted body available once. The
   end of the request and a starting consumer use the same cell. The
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

## Limits

The standard Netty server exposes the lifetime of the actual write.
On either exit, the server can withdraw an unclaimed body. This includes
a successful replacement by an aspect or a `Routes.timeout` response.
A nested handler scope can end earlier, while the writer still needs
the body. The server lifetime survives this nesting.

Replacing the whole environment can remove the server lifetime. A
direct handler call also lacks it. In these cases only a failed scope
that is still visible can withdraw an unclaimed body. A successful direct
call can return a response to a later reader. The caller owns any body
that it drops. A long-lived scope retains one finalizer per response
until it closes. Keep the scope short.

An uninterruptible cleanup can delay HEAD or another empty response
indefinitely, even after disconnect. A blocked read still needs a
source-specific timeout. A source's own failed pull ends the connection
without a separate adapter report. The adapter reports framing errors,
invalid metadata and distinct cleanup failures.

The application still owns any source that its effect has yet to
return. Interruption can strike inside `ZIO.attempt` or `Effect.delay`
after allocation, before the adapter receives a response. Prefer lazy
acquisition on first pull or arrange scoped release. If the last
operation is short and bounded, masking just the final construction
can protect the handoff. Keep long waits interruptible.

The adapter rejects a status outside 100–599, a field name that is
not an HTTP token, forbidden controls in values, negative, malformed
or duplicate lengths and an explicit length that differs from the
typed size. Only a single `chunked` transfer coding without a length
is accepted. Check the underlying cause for the rule. Field names
and values can be absent from the message.

## Inspect the wire encoder

The [response encoder](../interop/zio-http-runtime/src/main/scala/zio/http/netty/server/NettyResponseEncoder.scala)
marks a streamed HEAD or 304 on the response object. Netty's keep-alive handler
can still determine the framing. In the [channel initializer](../interop/zio-http-runtime/src/main/scala/zio/http/netty/server/ServerChannelInitializer.scala),
the wire encoder then suppresses the body and removes chunked coding.
Check that a known representation length survives and an unknown length
stays absent. The driver skips the body writer for those responses on
all routes, including native application routes. Defer native resource
acquisition to first use or release resources in the request scope.
WebSocket upgrades still use the separate request decoder.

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

Use the first comparison while #179 targets #174. After #174 is
squashed and the #179 commits replayed, run
`git diff origin/main...HEAD -- interop project misc` instead.

```sh
git diff c192a39d...HEAD -- interop project misc
nix develop --no-write-lock-file --command sbt --batch --supershell=false \
  -Dsbt.server.autostart=false \
  'zioHttp/testOnly *ZioHttpResponseBoundarySpec *ResponseReadAdmissionSpec' 'zioHttp/test'
```

After compilation compare the three replacements with their original
sources. The first two mark and encode header-only responses. The third
skips the writer, exposes request completion and resumes reads only
after a successful streamed write.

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

## Bodyless responses and middleware

Seven new checks failed at `8c67ac53`. An unused 304 source could
trigger a false short read, an invalid status leaked the stream and
cleanup errors could become 400, 403, 404 or 504. The revised adapter
preserves a known representation length on HEAD and 304, leaves an
unknown length absent, drops the size for 1xx and 204 and sends zero
for 205. A 103 was checked at handler return only. This does not add
support for a sequence of informational and final responses.

* The earlier server closed after sized 304 and 204 replies. All 19
  selected wire cases allowed the next GET on the same connection
  after the change. All 21 failing cleanup cases across HEAD and
  zero-length GET produced 500, one cancellation, one report of the
  original failure and then 200 for a second request.
* Three middleware controls still left a source open after the
  bodyless fix. Replacing the response, changing the status to a custom
  304 or failing the aspect now cancels the unread source once while
  the client is still connected.
* With a 20 ms route timeout, 12 clients and 2,000 requests per run,
  27 returned sources remained unread and uncanceled on the earlier
  server after 300 ms. The revised server withdrew all 36 unread
  sources. In 247 further timeouts the handler had yet to return any
  source. Timing changes the number of races.
* Starting the new adapter with the runtime from #174 or the previous
  #179 head failed during service acquisition. Keep the runtime and
  adapter versions together.
* The 37 boundary and two embedded checks passed, as did the remaining
  115 module tests. The package check first rejected the order of the
  new source in the expected manifest. Keep that list sorted.

## Checks after adding server withdrawal

Changing the adapter to treat HEAD as GET still passed the socket
tests at `cb402ae8`. The Netty encoder suppressed the body and the
request scope canceled it afterward. A direct caller would have seen
the file. The two direct HEAD cases check cancellation before return,
the known or absent size, an empty body and zero source pulls.

The revised suites initially detected 72 of 73 mutations. The direct
HEAD tests caught the remaining one. Two surplus variants were caught
only when the next socket read timed out. Direct body checks now
require `SurplusBody` for both a crossing chunk and a later extra
byte. They also check two pulls, one report and one cancellation.
Removing the server's withdrawal callback separately failed four
middleware tests.

### Interrupt before receipt

One of 4,800 mixed requests left a source untouched after an immediate
disconnect. That run had no trace markers. In a separate control,
interrupting the application during response construction lost the
value in 25 of 25 trials with each of `Effect.delay` and `ZIO.attempt`.
The same happened with no HTTP server. Marking construction, adapter
receipt and first read on real sockets let us distinguish the stages.

| Delay before disconnect | Unmodified handler | Marked handler | Only construction masked |
| --- | --- | --- | --- |
| 0, 1 or 5 ms | 4 of 1,811 | 3 of 1,894 | 0 of 1,837 |
| 0–120 μs | 36 of 363 | 26 of 577 | 0 of 178 |

Cells count untouched sources among those constructed. Each column
used a fresh run of 3,000 and 5,000 local requests respectively.
All 29 marked losses preceded adapter receipt. All 2,442 streams that
reached the adapter ended or were canceled. These trials show a way
to reproduce the symptom. They cannot establish where the unmarked
request stopped.

### Large responses

We compared the prior and revised server using the same 32 MiB fixture
and JDK 21. Every one of 1,024 transfers had the expected length,
checksum, framing, pull count and subsequent GET. Fresh JVM batches
on a busy host suggested a 19% fixed and 35% chunked slowdown. The
direction changed between batches. Alternating individual fetches
between warm servers produced these median paired changes.

| 40 measured pairs per framing in each run | Fixed | Chunked |
| --- | ---: | ---: |
| Timed fetches | +10.9% | +1.8% |
| Repeat with GC and compilation logging | +0.2% | −0.9% |

The timer included both checksums and the subsequent GET. Host load
varied. The results establish neither a consistent speedup nor a
consistent slowdown.
