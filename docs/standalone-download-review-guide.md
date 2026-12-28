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
   decides how the body ends. One state cell owns the output phase,
   remaining fixed bytes and the release decision. A short body fails at
   EOF. A chunk that would exceed the declared length fails before its
   bytes are written. A canceled stream cannot emit a late final chunk.
4. [HttpServer](../modules/http/src/main/scala/spoonbill/http/HttpServer.scala)
   sends the response and consults the connection decision before
   dispatching another request. On failure it shuts down the connection
   before waiting for body cleanup. The single-response handler rejects
   a lone interim response other than a protocol switch.

## Behavior to check

| Request or response | Output |
| --- | --- |
| HTTP/1.1 with unknown size | Chunked. Empty source values write nothing. Only normal EOF writes the final zero chunk. |
| Known length | One Content-Length field, with the body checked against it. |
| HEAD or 304 | Headers only. Preserve the representation length if supplied. |
| Informational headers and 204 | No payload or transfer coding. A 101 switch transfers subsequent bytes to the upgraded protocol. |
| 205 | No payload and a zero length. |
| Successful CONNECT | Raw tunnel bytes, no HTTP body framing. |
| HTTP/1.0 | No chunk coding. Use a known length when available and close after the response. |
| Connection close requested on HTTP/1.1 | Finish this response and stop, even if the decoder has buffered another request. |

Explicit length and transfer-coding fields must be consistent. The
writer rejects duplicate lengths, conflicts with the declared length,
unsupported transfer codings and a length combined with chunked coding.
These are intentional compatibility changes. The implementation does
not negotiate HTTP/1.0 persistence. See
[RFC 9112, message length](https://www.rfc-editor.org/rfc/rfc9112.html#section-6.3),
[connection persistence](https://www.rfc-editor.org/rfc/rfc9112.html#section-9.3)
and [RFC 9110, Content-Length](https://www.rfc-editor.org/rfc/rfc9110.html#section-8.6).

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

## Run locally

```sh
nix develop --no-write-lock-file --command sbt --batch --supershell=false \
  -Dsbt.server.autostart=false \
  'http/testOnly *Http11Spec *Http11RenderResponseSpec *ResponseFramingMachineSpec *HttpServerBodyFramingSpec' \
  'spoonbill/testOnly *PageStoreServiceSpec *FrontendDownloadOwnershipSpec *ClusteredOutputAdmissionSpec' \
  'standalone/testOnly *StandaloneDownloadSpec'
nix develop --no-write-lock-file --command bash scripts/test-renderer-acceptance.sh
```

[Model tests](../modules/http/src/test/scala/spoonbill/http/protocol/ResponseFramingMachineSpec.scala)
cover byte counts and terminal decisions. [Output tests](../modules/http/src/test/scala/spoonbill/http/protocol/Http11RenderResponseSpec.scala)
cover encoding, failures, overrides and cancellation. [Page-store tests](../modules/spoonbill/src/test/scala/spoonbill/server/internal/services/PageStoreServiceSpec.scala)
cancel a real HEAD response and drain the next GET. The [browser fixture](renderer-acceptance.md#downloads)
checks the suggested filename and actual contents in both Chromium and WebKit.
