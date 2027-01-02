# Response lifetimes in the next major release

These changes are on the development branch. Upgrade matching Spoonbill
modules together and recompile. No database or browser protocol migration is needed
for these changes.

## Prepare a file in the effect

`FileIO.readBytes` and `readLines` validate the path when their returned
effect runs. For Future this starts immediately. Replace a synchronous
`try/catch` around `readBytes` with effect recovery. A missing file, a
directory or an access refusal yields `FileNotFoundException` with a
diagnostic. A path without a `java.io.File` representation fails preparation.

```scala
import java.io.FileNotFoundException
import java.nio.file.Path
import scala.concurrent.{ExecutionContext, Future}
import spoonbill.effect.io.FileIO
import spoonbill.server.HttpResponse
import spoonbill.web.Response

def report(path: Path)(using ExecutionContext): Future[HttpResponse[Future]] =
  FileIO.download[Future](path)
    .map(file => HttpResponse.file[Future](file, "text/csv"))
    .recoverWith { case _: FileNotFoundException =>
      HttpResponse[Future](Response.Status(404, "Not Found"), "Report unavailable")
    }
```

Preparation samples up to 256 bytes at the end of a regular file and
closes the sampling handle immediately. First demand opens the streaming
handle and checks the key, sizes, modification time and old end. A log
can grow if its key is available and unchanged, the sizes have not
decreased, and the sampled bytes still match. Use an unsized response.
A missing file, truncation or detected replacement fails the pull with
`StreamOpeningException`. A device such as a named pipe has no sample.
The line reader batches available lines from regular files only.

A filesystem may omit or reuse keys. A matching sample cannot establish
that earlier bytes stayed unchanged. Never share a mutable path between
users whose exports must remain distinct. Use application-controlled
paths and a snapshot when you need stable content.

For exact bytes across requests, capture a bounded snapshot before
returning the response or announcing a page download.

```scala
FileIO.snapshot[Future](path, maxBytes = 8 * 1024 * 1024).flatMap { file =>
  access.uploadFile("report.csv", file, "text/csv")
}
```

This reads the file into memory, closes it and derives the length from
the retained bytes. Exceeding the limit fails the effect. Each call to
`stream[F]()` gets a new reader. Publish a completed file by rename if the
application requires a consistent version during capture. For large files,
prefer an unsized response on HTTP/1.1. Never attach a separate
`Files.size(path)` to a stream of a replaceable file.

### Temporary files and backups

Deleting a temporary file immediately after preparing `readBytes` or
`download` now breaks the first pull. For a small generated export,
delete the file only after a successful capture.

```scala
def temporary(path: Path)(using ExecutionContext): Future[HttpResponse[Future]] =
  FileIO.snapshot[Future](path, 8 * 1024 * 1024).map { file =>
    java.nio.file.Files.delete(path)
    HttpResponse.file[Future](file)
  }
```

For large exports, keep the path available until the transfer is over.
Arrange deletion for both failed preparation and offers nobody takes.
An option like `DELETE_ON_CLOSE` can only work if somebody opens the file.

`FileIO.write` still checks the destination before consuming a stream.
It delays truncating an existing regular file until the first nonempty
piece or a successful empty EOF. A failed opening leaves the previous
backup intact. A failure after writing starts can leave a partial file.
For all-or-nothing publication, write a separate file and rename it on
success. Direct self-copies and appends are refused, including hard links.
After transformations, the stream may no longer expose the original
file identity. Always choose a distinct output path.

## Source and writer contracts

- Put resource acquisition inside `Stream.onFirstPull[F, A] { ... }`,
  including construction of a Future. `Stream.unfoldResource` alone
  acquires when its effect runs. `JavaIO.fromInputStream` takes an
  already open handle. A failed factory must release anything it cannot
  hand off. A custom worker must deliver failures through its effect.
- A factory failure, including its own `CancellationException`, is an
  opening failure. Stopping the stream fails pending or later reads
  with cancellation when the stop wins. Cancel after interrupting a
  consumer. One waiting fiber leaving does not stop a shared source.
  Bound opening and finalization. Neither can wait for its own release.
- Close an inner resource on EOF or a failed pull. Make cancellation
  safe after that. The wrapper shares the result of its one explicit
  cancellation. It does not serialize concurrent reads for you.
- A declared positive byte count now requires the source to signal EOF.
  The writer holds the final piece until that signal. A source that
  waits for the client to acknowledge the final bytes before returning
  EOF must change. Declaring too few bytes now fails the download.
  For example, count UTF-8 bytes instead of characters. Standalone and
  ZIO HTTP previously could deliver a successful prefix.
  A declared zero suppresses the body. Responses to HEAD
  and bodyless statuses never need a payload to calculate their size.
  For an unsized HEAD, Akka and Pekko can include
  `Transfer-Encoding: chunked` to describe the corresponding GET.
  The HEAD response ends with the headers on all four servers.
- Ordinary final status codes are 200 through 599. The native host can
  reject additional unregistered codes. Use the upgrade API for a WebSocket.
- Standalone HTTP/1.0 buffers an unsized body until EOF. By default the
  limits per response are 8 MiB, 30 seconds and 65,536 empty pieces.
  Set `maxHttp10ResponseBytes` and `http10ResponseTimeout` on
  `buildServer` or `SpoonbillApp`. The shared `maxHttp10StagingBytes`
  limit per listener defaults to a quarter of the JVM maximum heap.
  It charges allocated payload pages and the final trim copy through
  transmission. Budget separately for application chunks, object overhead,
  sockets and additional listeners. Exhaustion, timeout or source failure
  sends an empty 500 and closes before awaiting cleanup. For live or large
  downloads through nginx, set `proxy_http_version 1.1;` in the download
  location. [Versions before 1.29.7](https://nginx.org/en/docs/http/ngx_http_proxy_module.html#proxy_http_version)
  defaulted to HTTP/1.0 upstream. HTTP/1.1 still streams.
- On `SessionMode.CustomGuard` and `SessionMode.BrowserAuth`, the file
  and multipart APIs fail with `FileBridgeUnavailable` before announcing a
  descriptor or taking a supplied stream. The caller still owns it.
  The HTTP bridge remains unavailable. An unguarded page may still revoke
  an active download. Use a fresh offer to retry.

## ZIO HTTP

Use matching adapter and `spoonbill-zio-http-runtime` versions. A failed
writer now defers owed cleanup until the driver ends the write. This
allows a source to wait for the connection to close without blocking that
same close. A failed read *within* a handler starts cleanup immediately,
so a retry in the same request can reacquire the resource. The request
joins that cleanup after its write. A GET interrupted after a built-in page download claim and
before delivery withdraws the offer.

A direct handler call outside a live Netty request has no driver to
release its returned response. Use a bracket around the call and body
consumption if interruption can leave an unread body. A custom service
that delegates only `http` owns its own handoff to the writer. Create
long-lived shared workers outside requests.

## Akka HTTP and Pekko HTTP

The simple applications use a Spoonbill-owned HTTP/1.x listener. Use JDK 21
or later for this listener. `AkkaHttpService` and `PekkoHttpService` are now
single-method traits. A lambda with the appropriate expected type still
works. Explicitly type function values that used to rely on the type alias.
The simple app's protected `bind` method is final. If you store its
result or the result of `handle.routes.bind`, use
`Future[ActorHttpBinding]`. See [the binding API](../modules/spoonbill/src/main/scala/spoonbill/server/ActorHttpBinding.scala).

An embedding app can own the listener too. After the managed handle is
ready, call `handle.routes.bind(host, port, httpConfig)` with its actor
system in scope. This borrows the page service. Close the handle once
when retiring the application. Observe lease loss independently. An application calling
`handle.routes(httpConfig)` still gets a native route for an external
host. Such a host can discard an unmaterialized answer without any
notification. Open on first pull or arrange your own cleanup there.
A custom route that constructs native entities owns those resources.

To add a native route `own`, use
`handle.routes.mapRoute { base => own ~ base }` with the host's route
directives in scope. Bind the resulting service or lend it to a simple
app. Delegate to `base` at most once within that request. The older
`config => own ~ handle.routes(config)` creates a raw route and loses
connection ownership. The new method passes it explicitly, even when
middleware copies or replaces request attributes.

- `unbind()` stops new sockets. Existing sessions can continue to serve.
  `terminate(deadline)` also stops request admission and drains work.
  After timeout it forces sockets closed and fails the wait. Late route
  and cleanup callbacks can still be running. `whenTerminated` observes
  actual settlement. Keep the effect runtime alive for cleanup.
- For a normal restart, retire pages first so active WebSockets can end.
  That can revoke a page-owned download. When preserving those downloads
  is essential, drain the listener first and retire pages in a finalizer.
  An open WebSocket or a route that never answers can then consume the
  full deadline and make termination fail. Increasing `shutdownTimeout`
  alone cannot finish such work. Simple applications default to three
  seconds. Allow more time in the actor system's coordinated shutdown phase.
- `maxOutstandingRequestsPerConnection` defaults to 64 and includes
  unfinished uploads and cleanups. The listener refuses excess work with
  503 and closes the connection. Only open sockets use `max-connections`.
  Disconnected peers with unfinished routes or cleanup still count toward
  drain. The listener warns when their count reaches the socket limit.
  Bound application work independently. Unfinished actions can accumulate.
- The socket idle timeout covers the final write. Progress in either
  direction renews it. A stopped handshake is abandoned immediately.
  Temporary accept failures are logged and retried, with 100 ms between
  repeated failures. TLS startup failures are also logged. Unclaimed
  response cleanup runs on separate platform threads, up to 64 at once.
- Supply `tlsEngine = Some(() => ...)` for a fresh server-mode SSLEngine
  per connection, configured for HTTP/1.x. The engine may advertise
  only `http/1.1` via ALPN. Use a native listener for
  HTTP/2. TCP write completion means the local kernel accepted the bytes.
  Only an application acknowledgement establishes receipt by the peer.

See the [review guide and evidence](response-lifetime-review-guide.md).
