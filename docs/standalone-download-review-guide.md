# Review guide for standalone downloads

A handler can call `access.uploadFile("report.csv", rows, None, "text/csv")`.
On the old standalone server a response without a length or an explicit
chunked header printed the response fields to standard output and returned
an empty stream. The client received no status line and kept waiting.
The public download API still accepts a known length or `None`.

## Follow a request

1. [PostService.downloadFile](../modules/spoonbill/src/main/scala/spoonbill/server/internal/services/PostService.scala)
   performs the existing page and descriptor checks. HEAD borrows metadata
   and gets an empty stream. GET gets the registered stream. Canceling a
   HEAD response therefore cannot retire the pending file.
2. [Http11](../modules/http/src/main/scala/spoonbill/http/protocol/Http11.scala)
   preserves the request version as private transport metadata. The
   ordinary public parser and header hooks remain in the call path for
   users of those APIs. The context-free `renderResponse` method assumes
   an HTTP/1.1 GET. The standalone server supplies the actual request.
3. [ResponseFramingMachine](../modules/http/src/main/scala/spoonbill/http/protocol/ResponseFramingMachine.scala)
   decides how the body ends. [ExactLength](../modules/effect/src/main/scala/spoonbill/effect/io/ExactLength.scala)
   holds the last piece of a positive length until EOF. Short and long
   bodies fail before the full declared count reaches the wire. Use an
   unsized response for a growing log. A canceled stream cannot emit
   a late final chunk.
4. [HttpServer](../modules/http/src/main/scala/spoonbill/http/HttpServer.scala)
   sends the response and consults the connection decision before
   dispatching another request. On failure it shuts down the connection
   before waiting for body cleanup. The single-response handler rejects
   status codes outside 200 through 599. Only an explicit protocol
   handoff permits a switch. The execution
   context reports rejected responses and wrong lengths. A source
   failure or a client disconnect does not produce a framing diagnostic.

## Behavior to check

| Request or response | Output |
| --- | --- |
| HTTP/1.1 with unknown size | Chunked. Empty source values write nothing. Only normal EOF writes the final zero chunk. |
| Known length | One Content-Length field. The last piece waits for EOF. A short, failed or surplus body cannot deliver the declared positive count. |
| HEAD or 304 | Headers only. Preserve the representation length if supplied. |
| Informational headers and 204 | No payload or transfer coding. A 101 switch transfers subsequent bytes to the upgraded protocol. |
| 205 | No payload and a zero length. |
| Successful CONNECT | Raw tunnel bytes, no HTTP body framing. |
| HTTP/1.0 | No chunk coding. Stage unsized bodies under per-response and shared listener limits. Send the measured length or 500, then close. |
| Connection close requested on HTTP/1.1 | Finish this response and stop, even if the decoder has buffered another request. |

Explicit length and transfer-coding fields must be consistent. The
writer rejects duplicate lengths, conflicts with the declared length,
unsupported transfer codings and a length combined with chunked coding.
These are intentional compatibility changes. The implementation does
not negotiate HTTP/1.0 persistence. See
[RFC 9112, message length](https://www.rfc-editor.org/rfc/rfc9112.html#section-6.3),
[connection persistence](https://www.rfc-editor.org/rfc/rfc9112.html#section-9.3)
and [RFC 9110, Content-Length](https://www.rfc-editor.org/rfc/rfc9110.html#section-8.6).

Use [a snapshot](migration-v17.md) for a stable length. On a positive
length the writer withholds the final piece until source EOF. The
experiments below describe the previous behavior. For the changes in
the next major version see the [new tests](response-lifetime-review-guide.md).

## Experiments

- On the combined reviewed builds (`556ddec0` and `10923875`), a real
  Chromium page received an 11-byte sized file. No unsized file arrived
  in six seconds. The updated server delivered both copies of `hello.txt`.
- The first trial that chunked every unsized response fixed that download.
  It also emitted a zero chunk for HEAD and sent chunked bytes to HTTP/1.0.
  The request-aware implementation sent just headers for HEAD and raw
  bytes followed by a close for an unsized HTTP/1.0 GET.
- An early version suppressed the HEAD body by canceling the registered
  file. A browser probe using the generated download link got HTTP 200
  for HEAD and then 404 for GET in both engines. Returning metadata
  separately restored 200 followed by 200. Both browsers received
  `[0, 1, 2, 13, 10, 255]` with and without a declared length.
- The [socket cases](../modules/standalone/src/test/scala/spoonbill/standalone/StandaloneDownloadSpec.scala)
  require a second request to work after a chunked file and after HEAD.
  The old server delivered an explicitly chunked file but closed the
  connection when it read that file past EOF. The new response writer
  owns its terminator directly, independent of the stream concatenation fix.

### Growing files and cleanup after review

The earlier writer (`ab1fc811`) rejected an entire chunk if any bytes
exceeded the declared length. Chromium canceled five out of five sized
downloads of an actively growing 2.7 MB log. The earlier prefix-writing trial delivered
the declared prefix in all five attempts and completed all five unsized
downloads. A separate socket test checks the exact prefix, cancellation
and that no second pipelined request runs. Three further browser rounds
passed in both engines and both ID modes.

On the reviewed build, ZIO 1 treated a throw in `map` as a defect.
24 of 4,156 bodies in one run reached neither EOF nor cancellation.
Length errors now use `F.fail`, and slicing and encoding use `F.delay`.
The [ZIO 1 regression](../interop/zio/src/test/scala/spoonbill/zio/HttpResponseFramingSpec.scala)
uses a typed error and checks release on both sides of the boundary.
Random pipelined traffic on the revised HTTP JAR exercised Future, ZIO 1
and 2, Cats Effect 2 and 3, and Monix. Of 63,270 handler calls, 29,261
bodies reached EOF and 34,009 were canceled once. None was pulled after
termination. Of these calls 6,459 used ZIO 1.

The Chromium probe also reached the target of `HttpResponse.seeOther`.
With the earlier main, a HEAD probe consumed a download on Akka HTTP
and Pekko HTTP too. The new route preserved it for GET on all four tested
servers. With conflicting response headers, Chromium sometimes repeated
the request, including POST, after the server closed a reused connection
before sending a response. The writer still refuses invalid headers
before sending any bytes.

### Interruptions and CPU cost

The reviewer's loopback probe interrupted 600 transfers, alternating
fixed and chunked responses. The process had 54 open file descriptors
before and 54 after. A subsequent request succeeded with the server
limited to 32 simultaneous connections.

The CPU probe ran four JVMs on a shared host with JDK 21, a 1 GiB
maximum heap and four active processors. Each entry is the median of
five samples after one warmup, in microseconds of process CPU time.
The first pair ran the reviewed build first, the second pair ran the
revised build first. Each sample used 20,000 small responses or a
download of 2,000 values. The client ran in the same process.

| Workload and unit | Pair 1, reviewed → revised | Pair 2, reviewed → revised |
| --- | ---: | ---: |
| 200-byte response | 71.2 → 69.7 | 70.4 → 69.8 |
| Fixed length, per 400 KiB value | 113.1 → 117.0 | 114.4 → 115.3 |
| Chunked, per 400 KiB value | 176.0 → 181.8 | 179.4 → 178.7 |

Fixed-length streaming cost a little more in both pairs. These short
runs do not establish an application-wide performance change.

## Run locally

```sh
nix develop --no-write-lock-file --command sbt --batch --supershell=false \
  -Dsbt.server.autostart=false \
  'http/testOnly *Http11Spec *Http11RenderResponseSpec *ResponseFramingMachineSpec *HttpServerBodyFramingSpec' \
  'zio/testOnly *HttpResponseFramingSpec' \
  'spoonbill/testOnly *PageStoreServiceSpec *FrontendDownloadOwnershipSpec *ClusteredOutputAdmissionSpec' \
  'standalone/testOnly *StandaloneDownloadSpec'
nix develop --no-write-lock-file --command bash scripts/test-renderer-acceptance.sh
```

[Model tests](../modules/http/src/test/scala/spoonbill/http/protocol/ResponseFramingMachineSpec.scala)
cover byte counts and terminal decisions. [Output tests](../modules/http/src/test/scala/spoonbill/http/protocol/Http11RenderResponseSpec.scala)
cover encoding, failures, overrides and cancellation. [Page-store tests](../modules/spoonbill/src/test/scala/spoonbill/server/internal/services/PageStoreServiceSpec.scala)
cancel a real HEAD response and drain the next GET. The [browser fixture](renderer-acceptance.md#downloads)
checks the suggested filename and actual contents in both Chromium and WebKit.
